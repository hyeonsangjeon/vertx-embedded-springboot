# Concurrent HTTP Fan-Out

`GET /book/availability/{bookId}` calls three local inventory providers with deterministic behavior. `BookAvailabilityAggregator` starts every `WebClient` request before waiting for a response, then combines the futures.

```bash
curl http://localhost:8989/book/availability/1
```

The providers simulate 180, 320, and 240 milliseconds of latency. A typical request finishes near the slowest provider rather than the 740 millisecond sequential sum:

```json
{
  "statusCode": 200,
  "data": {
    "bookId": 1,
    "strategy": "concurrent-http-fan-out",
    "providerCount": 3,
    "respondedProviders": 3,
    "unavailableProviders": 0,
    "totalQuantity": 8,
    "partial": false,
    "simulatedSequentialLatencyMs": 740,
    "elapsedMs": 329,
    "offers": [
      { "provider": "seoul", "status": "AVAILABLE", "quantity": 3 },
      { "provider": "busan", "status": "OUT_OF_STOCK", "quantity": 0 },
      { "provider": "incheon", "status": "AVAILABLE", "quantity": 5 }
    ]
  }
}
```

## Partial Failure

The `fail` query parameter makes one provider return `503` after its normal delay:

```bash
curl "http://localhost:8989/book/availability/1?fail=busan"
```

The aggregate response remains `200 OK`. It marks Busan as `UNAVAILABLE`, sets `partial` to `true`, and retains the two successful offers.

## Event Loop Lab

Start the app with `./scripts/quickstart.sh --lab` and open [the lab](http://localhost:8989/lab/). The browser starts a comparison immediately. After it finishes, you can also request the full trace as JSON or stream one event per line.

```bash
curl -X POST 'http://localhost:8989/demo/compare?concurrency=12'
curl -N -X POST -H 'Accept: application/x-ndjson' \
  'http://localhost:8989/demo/compare?concurrency=3&fail=busan'
```

[EventLoopLab](../src/main/java/com/vertx/worker/availability/EventLoopLab.java) looks up four books at three providers. It makes the same 12 HTTP calls twice. Both passes use non-blocking I/O on one Vert.x context.

- **Sequential** starts the next call when the previous one finishes. The simulated waits add up to 2,960 ms.
- **Concurrent** starts up to 2, 3, 6, or 12 calls (default 12). Every completion frees a slot immediately. At 12, the waits overlap and the slowest simulated provider takes 320 ms.

Both charts use the same scale. Hover over a bar for its status and duration. With `fail=busan`, the four striped bars in each chart mark failed calls. An out-of-stock reply still counts as a successful HTTP call.

Every 100 ms, the lab tries a separate `GET /` with at most one probe outstanding per pass. A tick appears only if the response names the same event-loop thread and at least one inventory call is still pending. A shorter run usually has fewer ticks. The counts below the charts cover the concurrent pass. Time saved is sequential elapsed time minus concurrent elapsed time.

The stream sends `start`, `finish`, `probe`, and `summary` events, then a final `result` with the same data as the JSON response. Each pass includes `requests` in launch order with start and end offsets in milliseconds, the callback thread, and the status of each call. `probeTimesMs` records when replies arrived.

One comparison can run at a time. Another gets `503` with `Retry-After: 1`. Unsupported limits and failure modes return `400`. Closing the stream stops new calls once the server observes the disconnect. Outstanding calls finish or time out.

The sequential pass runs first, so the concurrent pass can reuse warm connections. These timings illustrate overlapping waits on your machine. They measure neither CPU parallelism nor production throughput.

## Executable Guarantee

[EventLoopLabTest](../src/test/java/com/vertx/worker/availability/EventLoopLabTest.java) holds all 12 concurrent responses until the same event loop has answered a separate probe. It also checks the concurrency cap, partial failures, overlapping submissions, and client disconnects.

`BookAvailabilityAggregatorTest.startsEveryProviderRequestBeforeWaitingForAResponse` does not rely on a timing threshold. Its test server withholds every response until all three requests have arrived. A sequential implementation would time out, while the concurrent implementation completes.

The test provides structural evidence of concurrent request initiation. It is not a framework throughput benchmark, and the reported latency comes from local test doubles on the current machine.
