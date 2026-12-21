package com.vertx.worker.availability;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class EventLoopLabTest {
    private final Vertx vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1));
    private final HttpClient client = HttpClient.newHttpClient();
    private final List<HttpServerRequest> held = new ArrayList<>();
    private final CompletableFuture<Void> full = new CompletableFuture<>();
    private final CompletableFuture<Void> probeRoundTrip = new CompletableFuture<>();
    private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
    private int probesWhileFull;
    private volatile EventLoopLab lab;
    private URI base;
    private volatile int limit = 12;
    private volatile int received;
    private volatile int maxWaiting;
    private boolean released;

    @BeforeEach
    void start() throws Exception {
        Router router = Router.router(vertx);
        router.post("/demo/compare").handler(ctx -> {
            ctx.response().closeHandler(ignored -> disconnected.complete(null));
            lab.compare(ctx);
        });
        router.get("/demo/inventory/:provider/books/:id").handler(ctx -> {
            received++;
            if (received <= 12 || released) {
                reply(ctx.request());
                return;
            }
            held.add(ctx.request());
            maxWaiting = Math.max(maxWaiting, held.size());
            if (held.size() == limit) {
                full.complete(null);
            }
        });
        router.get("/").handler(ctx -> {
            // The client sends only one probe at a time. A second means the first returned.
            if (held.size() == limit && ++probesWhileFull == 2) {
                probeRoundTrip.complete(null);
            }
            ctx.json(new JsonObject().put("servedByThread", Thread.currentThread().getName()));
        });
        var server = await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
        base = URI.create("http://127.0.0.1:" + server.actualPort());
        lab = new EventLoopLab(vertx, server.actualPort());
    }

    @AfterEach
    void stop() throws Exception {
        if (lab != null) lab.close();
        await(vertx.close());
    }

    @Test
    void servesAnIndependentRequestWithAllTwelveProviderResponsesStillPending() throws Exception {
        var comparison = compare("", "application/json");
        full.get(5, TimeUnit.SECONDS);
        probeRoundTrip.get(5, TimeUnit.SECONDS);
        var busy = compare("", "application/json").get(5, TimeUnit.SECONDS);
        assertEquals(503, busy.statusCode());
        assertEquals("1", busy.headers().firstValue("Retry-After").orElseThrow());
        release();
        var response = comparison.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        JsonObject result = new JsonObject(response.body());
        assertEquals(12, maxWaiting);
        assertEquals(24, received);
        assertEquals(1, result.getJsonObject("sequential").getInteger("peakInFlight"));
        JsonObject concurrent = result.getJsonObject("concurrent");
        assertEquals(12, concurrent.getInteger("peakInFlight"));
        assertEquals(0, concurrent.getInteger("providerErrors"));
        assertTrue(concurrent.getInteger("probeReplies") > 0);
        assertTrue(result.getString("thread").startsWith("vert.x-eventloop-thread-"));
        for (String phase : List.of("sequential", "concurrent")) {
            var calls = result.getJsonObject(phase).getJsonArray("requests");
            assertEquals(12, calls.size());
            for (int i = 0; i < calls.size(); i++) {
                JsonObject call = calls.getJsonObject(i);
                assertEquals(i, call.getInteger("index"));
                assertEquals(i / 3 + 1, call.getInteger("bookId"));
                assertEquals(List.of("seoul", "busan", "incheon").get(i % 3), call.getString("provider"));
                assertEquals(result.getString("thread"), call.getString("callbackThread"));
                assertTrue(call.getLong("endMs") >= call.getLong("startMs"));
                if (i > 0 && phase.equals("sequential")) {
                    assertTrue(call.getLong("startMs") >= calls.getJsonObject(i - 1).getLong("endMs"));
                }
            }
        }
    }

    @Test
    void streamsBoundedRequestsAndKeepsSuccessfulResultsWhenBusanFails() throws Exception {
        limit = 3;
        var comparison = compare("?concurrency=3&fail=busan", "application/x-ndjson");
        full.get(5, TimeUnit.SECONDS);
        probeRoundTrip.get(5, TimeUnit.SECONDS);
        release();
        var response = comparison.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("application/x-ndjson", response.headers().firstValue("Content-Type").orElseThrow());
        List<JsonObject> frames = response.body().lines().map(JsonObject::new).toList();
        JsonObject result = frames.get(frames.size() - 1);
        assertEquals("result", result.getString("event"));
        assertEquals(3, maxWaiting);
        for (String phase : List.of("sequential", "concurrent")) {
            var summary = result.getJsonObject(phase);
            assertEquals(4, summary.getInteger("providerErrors"));
            assertEquals(8, summary.getJsonArray("requests").stream().map(JsonObject.class::cast)
                    .filter(call -> "AVAILABLE".equals(call.getString("status"))).count());
            int pending = 0;
            int peak = 0;
            int completed = 0;
            for (JsonObject frame : frames) {
                if (!phase.equals(frame.getString("phase"))) continue;
                switch (frame.getString("event")) {
                    case "start" -> peak = Math.max(peak, ++pending);
                    case "finish" -> {
                        pending--;
                        completed++;
                    }
                    case "probe" -> assertTrue(pending > 0);
                    case "summary" -> assertEquals(0, pending);
                    default -> fail("unexpected event");
                }
            }
            assertEquals(12, completed);
            assertEquals(phase.equals("sequential") ? 1 : 3, peak);
        }
        assertEquals(200, compare("", "application/json").get(5, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void disconnectStopsNewCallsAndReleasesTheComparisonSlot() throws Exception {
        limit = 2;
        var request = request("?concurrency=2", "application/x-ndjson");
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            assertEquals(200, response.statusCode());
            assertEquals('{', stream.read());
            full.get(5, TimeUnit.SECONDS);
        }
        disconnected.get(5, TimeUnit.SECONDS);
        release();

        // The two outstanding calls must drain before the next comparison can start.
        for (int retry = 0; retry < 50; retry++) {
            int status = compare("", "application/json").get(5, TimeUnit.SECONDS).statusCode();
            if (status == 200) {
                assertEquals(12 + limit + 24, received);
                return;
            }
            assertEquals(503, status);
            Thread.sleep(50);
        }
        fail("The disconnected comparison never released its slot");
    }

    @Test
    void invalidParametersStartNoProviderCalls() throws Exception {
        for (String query : List.of("?concurrency=0", "?concurrency=13", "?concurrency=bad", "?fail=unknown")) {
            assertEquals(400, compare(query, "application/json").get(5, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(0, received);
    }

    private void release() {
        vertx.runOnContext(ignored -> {
            released = true;
            held.forEach(this::reply);
            held.clear();
        });
    }

    private void reply(HttpServerRequest request) {
        boolean fail = "true".equals(request.getParam("fail"));
        request.response().putHeader("Content-Type", "application/json").setStatusCode(fail ? 503 : 200)
                .end(new JsonObject().put("status", fail ? "UNAVAILABLE" : "AVAILABLE").encode());
    }

    private CompletableFuture<HttpResponse<String>> compare(String query, String accept) {
        return client.sendAsync(request(query, accept), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String query, String accept) {
        return HttpRequest.newBuilder(base.resolve("/demo/compare" + query))
                .header("Accept", accept).timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    private <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
