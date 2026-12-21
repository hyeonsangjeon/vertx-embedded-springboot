package com.vertx.worker.availability;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientConfig;
import io.vertx.ext.web.codec.BodyCodec;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Compare two schedules for the same local HTTP calls, on the requesting Vert.x context. */
public final class EventLoopLab implements AutoCloseable {
    private static final List<DemoInventoryProvider> PROVIDERS = DemoInventoryProvider.all();
    private static final int CALLS = 4 * PROVIDERS.size();
    private static final Set<String> LIMITS = Set.of("2", "3", "6", "12");
    private static final String STREAM = "application/x-ndjson";

    private final Vertx vertx;
    private final int port;
    private final WebClient client;
    private final BookAvailabilityAggregator inventory;
    private final AtomicBoolean busy = new AtomicBoolean();

    public EventLoopLab(Vertx vertx, int port) {
        this.vertx = vertx;
        this.port = port;
        // Leave a connection for the independent probe even with all inventory calls in flight.
        client = WebClient.create(vertx, new WebClientConfig()
                        .setVersions(HttpVersion.HTTP_1_1).setFollowRedirects(false),
                new PoolOptions().setHttp1MaxSize(CALLS + 1));
        inventory = new BookAvailabilityAggregator(client, port);
    }

    public void compare(RoutingContext context) {
        String limit = context.request().getParam("concurrency", "12");
        String failure = context.request().getParam("fail");
        var response = context.response().putHeader("Cache-Control", "no-store");
        if (!LIMITS.contains(limit) || (failure != null && !"busan".equals(failure))) {
            response.setStatusCode(400);
            context.json(new JsonObject().put("message", "Use concurrency 2, 3, 6 or 12 and optionally fail=busan."));
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            response.setStatusCode(503).putHeader("Retry-After", "1");
            context.json(new JsonObject().put("message", "Another comparison is running. Try again in a few seconds."));
            return;
        }

        boolean stream = STREAM.equals(context.request().getHeader("Accept"));
        if (stream) {
            response.setChunked(true).putHeader("Content-Type", STREAM);
        }
        Consumer<JsonObject> trace = frame -> {
            if (stream && !response.closed()) {
                response.write(frame.encode() + "\n");
            }
        };
        String thread = Thread.currentThread().getName();
        int concurrency = Integer.parseInt(limit);
        Phase serial = new Phase("sequential", thread, failure, trace, response::closed);
        serial.run(1).compose(first -> {
            Phase parallel = new Phase("concurrent", thread, failure, trace, response::closed);
            return parallel.run(concurrency).map(second -> new JsonObject()
                    .put("event", "result").put("thread", thread).put("concurrency", concurrency)
                    .put("sequential", first).put("concurrent", second)
                    .put("timeSavedMs", first.getLong("elapsedMs") - second.getLong("elapsedMs")));
        }).onComplete(result -> {
            busy.set(false);
            if (response.closed()) {
                return;
            }
            if (result.failed()) {
                if (stream) {
                    response.end(new JsonObject().put("event", "error").encode() + "\n");
                } else {
                    context.fail(result.cause());
                }
            } else if (stream) {
                response.end(result.result().encode() + "\n");
            } else {
                context.json(result.result());
            }
        });
    }

    // Only this phase's event loop touches the queue, counters and trace.
    private final class Phase {
        private final String name;
        private final String thread;
        private final String failure;
        private final Consumer<JsonObject> trace;
        private final BooleanSupplier disconnected;
        private final JsonArray calls = new JsonArray();
        private final JsonArray probes = new JsonArray();
        private final long start = System.nanoTime();
        private int pending;
        private int peak;
        private int errors;
        private boolean probing;
        private boolean finished;

        Phase(String name, String thread, String failure, Consumer<JsonObject> trace, BooleanSupplier disconnected) {
            this.name = name;
            this.thread = thread;
            this.failure = failure;
            this.trace = trace;
            this.disconnected = disconnected;
        }

        Future<JsonObject> run(int limit) {
            long timer = vertx.setPeriodic(100, ignored -> probe());
            List<Future<Void>> lanes = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                lanes.add(next());
            }
            return Future.join(lanes).onComplete(ignored -> {
                finished = true;
                vertx.cancelTimer(timer);
            }).map(ignored -> {
                JsonObject summary = new JsonObject().put("elapsedMs", elapsed())
                        .put("peakInFlight", peak).put("providerErrors", errors)
                        .put("probeReplies", probes.size());
                trace.accept(frame("summary").mergeIn(summary));
                return summary.put("requests", calls).put("probeTimesMs", probes);
            });
        }

        // Each lane takes the next available request as soon as its previous response arrives.
        private Future<Void> next() {
            if (calls.size() == CALLS || disconnected.getAsBoolean()) {
                return Future.succeededFuture();
            }
            int index = calls.size();
            int book = index / PROVIDERS.size() + 1;
            DemoInventoryProvider provider = PROVIDERS.get(index % PROVIDERS.size());
            peak = Math.max(peak, ++pending);
            JsonObject call = new JsonObject().put("index", index).put("bookId", book)
                    .put("provider", provider.slug()).put("startMs", elapsed());
            calls.add(call);
            trace.accept(frame("start").mergeIn(call));
            return inventory.fetch(provider, book, provider.slug().equals(failure)).compose(offer -> {
                pending--;
                String status = offer.getString("status");
                if ("UNAVAILABLE".equals(status)) {
                    errors++;
                }
                call.put("endMs", elapsed()).put("status", status)
                        .put("callbackThread", Thread.currentThread().getName());
                trace.accept(frame("finish").mergeIn(call));
                return next();
            });
        }

        private void probe() {
            if (probing || finished || pending == 0 || disconnected.getAsBoolean()) {
                return;
            }
            probing = true;
            client.get(port, "127.0.0.1", "/").timeout(1000).as(BodyCodec.jsonObject())
                    .send().onComplete(reply -> {
                        probing = false;
                        if (!finished && pending > 0 && reply.succeeded() && reply.result().statusCode() == 200
                                && reply.result().body() != null
                                && thread.equals(reply.result().body().getString("servedByThread"))) {
                            long at = elapsed();
                            probes.add(at);
                            trace.accept(frame("probe").put("atMs", at));
                        }
                    });
        }

        private JsonObject frame(String event) {
            return new JsonObject().put("phase", name).put("event", event).put("thread", thread);
        }

        private long elapsed() {
            return (System.nanoTime() - start) / 1_000_000;
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
