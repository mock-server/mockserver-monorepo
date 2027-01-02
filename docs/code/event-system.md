# Event System, Logging & Verification

## Architecture Overview

All events in MockServer -- received requests, matched expectations, forwarded requests, verification results -- flow through a high-performance LMAX Disruptor ring buffer. A single consumer thread serializes all reads and writes, eliminating the need for locks.

```mermaid
graph TB
    subgraph "Producers (Netty I/O threads)"
        P1["HttpActionHandler
RECEIVED_REQUEST"]
        P2["HttpActionHandler
EXPECTATION_RESPONSE"]
        P3["HttpActionHandler
FORWARDED_REQUEST"]
        P4["HttpActionHandler
NO_MATCH_RESPONSE"]
        P5["HttpState
CREATED_EXPECTATION, CLEARED, etc."]
    end

    RB["LMAX Disruptor
Ring Buffer
Pre-allocated LogEntry slots"]

    P1 --> RB
    P2 --> RB
    P3 --> RB
    P4 --> RB
    P5 --> RB

    subgraph "Single Consumer Thread"
        PROC[processLogEntry]
        PROC -->|"1 disk write first"| NDJSON["RecordedRequestsFileSystemPersistence
NDJSON file (full bodies)"]
        PROC -->|"2 optional truncation"| TRUNC["truncateBodiesForLog
x-mockserver-body-truncated header"]
        TRUNC --> STORE["CircularConcurrentLinkedDeque
Count bound: maxLogEntries
Byte bound: maxEventLogSizeInBytes"]
        PROC --> NOTIFY[notifyListeners]
        PROC --> SLF4J[SLF4J / Console output]
    end

    RB --> PROC

    subgraph "Listeners"
        DASH["DashboardWebSocketHandler
Real-time UI push"]
        PERSIST["ExpectationFileSystemPersistence
File persistence"]
    end

    NOTIFY --> DASH
    NOTIFY --> PERSIST

    subgraph "Read Operations (via RUNNABLE entries)"
        VERIFY[Verification]
        RETRIEVE[Retrieve requests/logs]
        CLEAR[Clear/Reset]
    end

    VERIFY --> RB
    RETRIEVE --> RB
    CLEAR --> RB
```

## LMAX Disruptor Integration

### Why Disruptor?

The Disruptor provides:
- **Lock-free publishing**: Multiple Netty I/O threads can publish events without contention
- **Single-writer principle**: One consumer thread processes all events, eliminating data races
- **Pre-allocated objects**: Ring buffer slots are pre-allocated `LogEntry` instances, reducing GC pressure
- **Backpressure**: `tryPublishEvent()` is non-blocking; if the ring buffer is full the event is dropped and counted as `mock_server_dropped_log_events{reason="ring_full"}` (an entry whose bodies would exceed the in-flight byte cap is dropped before publish, as `reason="in_flight_bytes"`; see [memory-management.md](memory-management.md#ring-in-flight-bounding-and-drops))

### Ring Buffer Mechanics

```mermaid
sequenceDiagram
    participant IO as Netty I/O Thread
    participant RB as Ring Buffer
    participant CT as Consumer Thread
    participant EL as Event Log

    IO->>IO: Create LogEntry with event data
    IO->>RB: tryPublishEvent(logEntry)
    Note over RB: logEntry.translateTo(slot, seq). Copies fields into pre-allocated slot. Clears the original logEntry
    RB->>CT: Event available
    CT->>CT: processLogEntry(slot)
    CT->>CT: clone = slot.cloneAndClear()
    CT->>CT: writeToSystemOut() renders while bodies still decoded
    CT->>CT: clone.releaseDerivedForms() drops the decoded body copies
    CT->>EL: eventLog.add(clone)
    CT->>CT: notifyListeners()
```

`writeToSystemOut()` runs **before** `releaseDerivedForms()`: rendering a body to stdout decodes it, so doing that first lets the release drop that decode instead of leaving it re-cached on the retained entry (which undid the release at `INFO`, the default level). The release stays **before** `eventLog.add()` so the entry's weight reflects the released body.

### Consumer Wake-ups (`CoalescingWakeWaitStrategy`)

**Producers do not wake the consumer for every entry; control-plane operations still wake it at once.** The ring uses `CoalescingWakeWaitStrategy`, a MockServer-owned `WaitStrategy`, instead of the Disruptor's default `BlockingWaitStrategy`. Below the ceiling the consumer finishes each entry long before the next arrives, so with `BlockingWaitStrategy` nearly every request's first publish paid a futex wake on the Netty worker loop (about 0.7 wakes per request; ~22% of worker-loop CPU samples at the ceiling in the build 502 JFR). Conditional signalling alone (the `LiteBlockingWaitStrategy` idea) does not help, because the consumer really is asleep at almost every first publish; only waking it less often does. Measured locally at `logLevel ERROR` (4 pinned cores, Docker Desktop arm64, JDK 25), coalescing cut container CPU per request by 21–22% at 20k and 40k req/s. At `INFO` the consumer is about half busy rendering every entry and almost never sleeps, so there is no wake cost to save and no measurable change.

| Consumer state | When a producer publishes |
|---|---|
| Running | Nothing — it re-checks the cursor before it next parks |
| Polling: idle under 50 ms, timed park backing off 1 ms → 10 ms | Wakes it only when the backlog reaches `min(256, ringSize / 4)` entries, when the in-flight bytes pass a quarter of the in-flight cap (`add()` calls `wakeConsumer()`), or for a control-plane publish; otherwise the next poll picks the entry up |
| Deep: idle 50 ms or more, parked with no timeout | Always wakes it, so an idle server spends no CPU on the consumer and the first entry after idle is processed at once |

Every `RUNNABLE` (verify, retrieve, clear, reset, drain) is published through `publishControl()`, which calls `wakeConsumer()` after the publish, so control-plane reads see everything published before them with no added latency. Other consumers of the processed log (disk capture, stdout rendering, listeners, which are already debounced by 250 ms) see a data entry at most 10 ms after it is published.

The deep park must never lose a wake-up. The consumer writes its volatile park state, issues `VarHandle.fullFence()`, then reads the cursor; a producer claims its slot with a volatile read-modify-write and only then reads the park state. The fence is load-bearing: `Sequence.get()` is a plain read plus an acquire fence, which on arm64 can be satisfied before the preceding volatile store. Removing it loses wake-ups within seconds in `CoalescingWakeWaitStrategyTest.shouldNeverLoseAWakeUpWhenPublishRacesThePark` on arm64. The strategy supports exactly one consumer thread; a second thread calling `waitFor` fails with `IllegalStateException`, because a producer only ever unparks one thread.

### LogEntry as EventTranslator

`LogEntry` implements LMAX Disruptor's `EventTranslator<LogEntry>` interface. Its `translateTo()` method copies all fields from the source entry into the pre-allocated ring buffer slot, then clears the source. This avoids object allocation in the hot path. It also copies the memoised `estimatedHeapSize`, so the consumer subtracts exactly the weight `add()` counted into the in-flight byte total (see [Ring In-Flight Bounding and Drops](memory-management.md#ring-in-flight-bounding-and-drops)).

### Serialized Read Operations

All read operations (verification, retrieval, clear, reset) are submitted as `RUNNABLE`-type `LogEntry` objects through the same ring buffer. This ensures that:

1. Reads see a consistent snapshot (no concurrent writes during iteration)
2. No locks are needed on the event log data structure
3. Operations are processed in FIFO order

```java
// Example: verify() publishes a RUNNABLE that runs on the consumer thread
disruptor.getRingBuffer().tryPublishEvent(
    new LogEntry()
        .setType(RUNNABLE)
        .setConsumer(() -> {
            // This runs on the single consumer thread
            List<LogEntry> matching = filterLog(predicate);
            future.complete(checkVerification(matching));
        })
);
```

## LogEntry

Each event is represented by a `LogEntry` with 26 possible types, organized into `LogMessageTypeCategory` groups for per-category log level overrides:

| Category Group | Types |
|----------------|-------|
| `MATCHING` | `EXPECTATION_MATCHED`, `EXPECTATION_NOT_MATCHED`, `NO_MATCH_RESPONSE` |
| `REQUEST_LIFECYCLE` | `RECEIVED_REQUEST`, `FORWARDED_REQUEST`, `EXPECTATION_RESPONSE`, `TEMPLATE_GENERATED`, `TEMPLATE_GENERATION_FAILED` |
| `EXPECTATION_MANAGEMENT` | `CREATED_EXPECTATION`, `UPDATED_EXPECTATION`, `REMOVED_EXPECTATION`, `CLEARED` |
| `VERIFICATION` | `VERIFICATION`, `VERIFICATION_FAILED`, `VERIFICATION_PASSED`, `RETRIEVED` |
| `SERVER` | `SERVER_CONFIGURATION`, `AUTHENTICATION_FAILED`, `OPENAPI_RESPONSE_VALIDATION_FAILED` |
| `GENERAL` | `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, `EXCEPTION` |
| (Internal) | `RUNNABLE` (used to serialize read operations through the ring buffer; excluded from categories) |

Users can override the log level per category or per individual type via the `logLevelOverrides` configuration property (a JSON map). Resolution order: individual type override > category group override > global `logLevel`. Overrides affect stdout/SLF4J output and the dashboard UI only; the event log stores entries based on the global `logLevel` threshold to preserve verification functionality. Note: overrides can only further suppress events that are already generated at the global `logLevel` — they cannot increase verbosity beyond the global threshold because events below the global level are never created or stored.

The `compactLogFormat` configuration property (default `false`) controls log output verbosity for stdout/SLF4J. When enabled, log messages use a compact single-line format showing summary information (e.g., `POST /path`, `200`, expectation ID) instead of full pretty-printed JSON. The setting only affects console output: the dashboard UI, verification and REST API log retrieval keep the full structured format, except as noted below for `LOG_ENTRIES`. The compact formatter is implemented in `StringFormatter.formatCompactLogMessage()` and called via `LogEntry.getCompactMessage()`, which is independent of the cached `getMessage()` used by the REST API. Each message part, the message of an entry without arguments, and each argument's compact form (`toCompactString`), all after redaction, go through `StringFormatter.joinLinesAndEscapeControlCharacters`. That is one scan that joins each whitespace run holding a line break (`\n`, `\r`, NEL, LS, PS) into one space and escapes every other control character as `escapeControlCharactersForLog` does (for a plain value or message text, a C0 control at the very start or end is removed rather than escaped; in a request path or expectation id it is escaped), so text from a request cannot forge a line or send terminal escapes. For `toCompactString` the scan stops once the output passes the 120-character cut, so a large body costs only the characters kept, and the cut never splits an escape or a surrogate pair. Text with no control character is returned without a copy. The throwable is passed to the logging backend separately, which still prints its message and stack trace on the following lines. `LogEntry.serializedArgumentsFor` quotes an entry's own request or response the same way: it scrubs the unescaped `StringFormatter.unescapedShortForm` (`METHOD path` or status) first and only then joins and escapes it, so a credential holding a control character is still found by the scrub. It does so in the `message` and `arguments` of `LOG_ENTRIES` output (`PUT /mockserver/retrieve` and the MCP `retrieve_logs` and `raw_retrieve` tools), whatever `compactLogFormat` is set to, so those quotes are joined and escaped too; the entry's `httpRequest` field keeps the raw values.

### Repeated failure lines (`RepeatedFailureLog`)

A failure that repeats on every request it matches goes through `org.mockserver.logging.RepeatedFailureLog`: the class callback handlers (`HttpResponseClassCallbackActionHandler`, `HttpForwardClassCallbackActionHandler`), the missing object-callback client `WARN` in `WebSocketClientRegistry.sendClientMessage`, and the catch-all action failure in `HttpActionHandler.handleAnyException`. `log(logger, key, entry)` logs the entry unchanged the first time and then at most once a minute per key; when repeats were left out it follows the entry with one whose literal format is `REPEATS_FORMAT` and whose argument is the count, under the same correlation id, so no format is built from values (`LogMessageFormatGuardTest`). The window is one minute per key, and keys are cut to 500 characters. The class callback keys carry the exception class, as `HttpActionHandler`'s do, so two exceptions with the same message, or none, are logged on their own. A count left out is never lost. With no thread or timer, it is logged when its key next fails after the minute, or when any key fails once the minute has ended (`nextCountDue` holds the earliest time a count is due, `Long.MAX_VALUE` while none is, so a failure then costs one read), and by `logAllCountsAndForget()`, which logs every pending count and forgets every key. That runs past 1,000 keys, before the table is cleared, so a failure never seen before is never left out, and for every limiter that has logged through a `MockServerLogger` (`trackRepeatedFailures`, weakly held) when `HttpState` calls `logRepeatedFailureCountsAndForget()` on reset and log clear. So a count is written when its minute ends and on reset or clear; a stop may not print the last one. No stop path logs the counts: a stop must never wait for the console (`StopWithBlockedConsoleIntegrationTest`, `StopWithSlowAsyncApiBrokerCloseIntegrationTest`), and a count, logged at its failure's `WARN` or `ERROR` level, is written on the calling thread when the event log's ring is full. Nothing writes past java.util.logging's handlers, so an embedding application's logger level, filters and handlers always decide what MockServer prints, also while its JVM exits (`EmbeddedStopLoggingSettingsIntegrationTest`); `MainStopRepeatedFailureCountIntegrationTest` checks that a command-line server with a count pending stops promptly, over the API and with `SIGTERM`, and logs nothing twice. On reset and clear this runs before the event log is emptied, so a count never becomes the first entry of the next test's log, and the same failure in the next test is logged again. The limiter is called only in a failure branch, so a request that does not fail does no work, and each handler owns its instance, so servers in one JVM do not hide each other's failures.

### JSON log lines (`logFormat`)

`logFormat=json` (system property, `MOCKSERVER_LOG_FORMAT`, property file or `ConfigurationProperties.logFormat(String)`; static store only, default `text`) makes the console handler MockServer installs write one JSON object per line. It costs nothing while off.

| Piece | Role |
|---|---|
| `MockServerLogger.configureLogger()` | Names `MockServerJsonLogFormatter` instead of `MockServerLogFormatter` as the `StandardOutConsoleHandler` formatter, and sets `JsonLogFields.formatterInstalled`. An unknown value logs one WARN and writes text. |
| `MockServerLogger.writeLogEntry` | When `formatterInstalled` is set, puts the entry in the `JsonLogFields.ENTRY_BEING_WRITTEN` thread-local around the SLF4J call and leaves the port out of the message; otherwise the text path is unchanged. |
| `MockServerJsonLogFormatter` | Writes `timestamp` (ISO-8601 UTC, ms), `level` (SLF4J names), `type`, `correlationId`, `namespace` (`LogEntry.getExpectationNamespace()`, the real expectation's only, so a synthetic one is never derived), `port`, `logger`, `version`, `message` and `exception` with Jackson's generator, which escapes quotes, backslashes and control characters, and every non-ASCII character as `\uXXXX` so the line is the same whatever charset the console handler encodes with, so a multi-line message or stack trace stays on one line. A record from another logger (Netty, a direct SLF4J call) gets the same shape without the entry fields. |

The message is the same `RedactedView` text the text format writes (compact when `compactLogFormat` is on), so `redactSecretsInLog` and the `LogMessageFormatGuardTest` rules cover JSON output unchanged. The fields come through a thread-local because slf4j-jdk14 passes the JUL handler only the formatted message; java.util.logging calls the formatter on the writing thread, inside the SLF4J call. Creating the formatter sets the flag too, so naming it in a `java.util.logging.config.file` works. The JSON path is taken only when the flag is set and the writing SLF4J logger is the slf4j-jdk14 adapter, relocated or not (`LogOutputProbe.writesToJavaUtilLogging`), because only that adapter reaches the formatter: with another SLF4J backend (Logback, Log4j) MockServer's lines stay in the text form, port prefix included, and the user configures JSON in that backend. `JsonLogFormatOffCostTest` (in the `allocation-tests-without-c2` execution) checks that with the formatter not installed, writing an entry allocates no more than the text path did before; `MockServerJsonLogFormatterTest` covers shape, escaping and redaction, and `JsonLogFormatInitializationTest` each property form in a fresh JVM.

### Key Fields

| Field | Type | Purpose |
|-------|------|---------|
| `id` | String | UUID (lazy-generated) |
| `correlationId` | String | Groups related entries (e.g., request + response) |
| `type` | LogMessageType | Event type (see above) |
| `httpRequests` | RequestDefinition[] | Associated requests |
| `httpResponse` | HttpResponse | Associated response |
| `expectation` | Expectation | Associated expectation |
| `expectationId` | String | ID of matched expectation |
| `epochTime` | long | Timestamp |
| `messageFormat` | String | Format string with `{}` placeholders |
| `arguments` | Object[] | Arguments for formatting |
| `deleted` | boolean | Soft-delete flag |

### Streamed Response Capture in FORWARDED_REQUEST

When MockServer proxies a streaming response (Server-Sent Events with `Content-Type: text/event-stream`) and `streamingResponsesEnabled` is `true`, the `FORWARDED_REQUEST` log entry is written **after the stream completes** rather than synchronously after `CompletableFuture.get()`. The entry is written from the stream-completion callback in `HttpActionHandler` once `LastHttpContent` arrives.

The `httpResponse` body in the log entry contains the bytes captured by `StreamingBody` (bounded to `maxStreamingCaptureBytes`, default 256 KB). Two additional headers may appear on the logged `httpResponse`:

| Header | Meaning |
|--------|---------|
| `x-mockserver-streamed: true` | Response was relayed incrementally (not buffered) |
| `x-mockserver-stream-truncated: true` | Captured body was truncated at `maxStreamingCaptureBytes`, the upstream broke mid-stream, the client closed it with `recordClientClosedStreamsComplete` off, or MockServer closed it itself (write stall, error or chaos action, an exception or connection error it or Netty's HTTP/2 or HTTP/3 codec closes the connection for, a QUIC transport or TLS error, server stop with `recordOpenStreamsOnStop` off); the client received the full stream only in the first case. A client close past `maxStreamingCaptureBytes` with the property on carries this header and `x-mockserver-stream-closed-by-client: true`. With `recordTruncatedStreamTiming` on, a truncated recording also keeps `x-mockserver-chunk-delays-ms` for the chunks captured before the cut |
| `x-mockserver-stream-closed-by-client: true` | The client closed the stream before it ended and `recordClientClosedStreamsComplete` is on, so the recording ends complete and keeps `x-mockserver-chunk-delays-ms` |
| `x-mockserver-stream-closed-by-mockserver-stop: true` | The stream was still open when MockServer stopped and `recordOpenStreamsOnStop` is on, so the stop ended it and the recording ends complete and keeps `x-mockserver-chunk-delays-ms` |
| `x-mockserver-chunk-delays-ms: 0,<gap>,...` | The milliseconds between consecutive chunks, written when chunk timing was captured and kept. The first value is always 0 |
| `x-mockserver-first-chunk-delay-ms: <ms>` | The milliseconds from the start of the forward (`forwardStartNanos`, the start of `x-mockserver-response-time-ms`) to the first chunk, written with `x-mockserver-chunk-delays-ms` |
| `x-mockserver-chunk-sizes-bytes: <n>,<n>,...` | The bytes of the recorded body each chunk of `x-mockserver-chunk-delays-ms` carried (the captured part only, so they sum to the body), written with it, so a fixture can replay each SSE event when the chunk that completed it arrived |

These headers are present only in the log entry — they are not sent to the client. A recorded expectation carries them too, so `SseAwareExpectationConverter` (`record_llm_fixtures`) removes them, with `x-mockserver-response-time-ms`, from every fixture it writes. The full stream always reaches the client regardless of the capture limit.

The trailers that ended the upstream's stream (an HTTP/1.1 trailer section or HTTP/2 trailers) are recorded as the logged response's `trailers`; unlike the headers above, they are also relayed to the client.

If the upstream connection closes mid-stream (`channelInactive`), the relay handler still emits a `FORWARDED_REQUEST` entry with the bytes captured so far, flagged with `x-mockserver-stream-truncated: true`. The exception is a stream the client closed when `recordClientClosedStreamsComplete` is on: the writer closes the upstream (`StreamingBody.closeUpstreamForClientClose()`), and the relay completes the body (`completeAfterClientClose()`) whether the upstream ends with a last chunk or by breaking, so the entry keeps its chunk timing and carries `x-mockserver-stream-closed-by-client: true`. A close by MockServer itself, a `responseWriteStallTimeoutMillis` abort, an exception it closes the connection or stream for (such as the direct-memory limit, a decoder fault or an unexpected exception, on a direct connection or a tunnel's relay), or a server stop, is recognised by `ServerClosedChannels` and so still ends truncated: the channel, a connection or listener above it, or a CONNECT/SOCKS tunnel's client leg was marked, or marked closing by an error or chaos action, or its event loop is shutting down (an HTTP/3 stop marks its listener first). A connection error that Netty's own codec closes the connection for is marked before it does: on HTTP/2 the codecs `Http2RequestHeaderLimit` builds mark it in `onConnectionError`, ahead of Netty's `GOAWAY` (a protocol error, a request header block over `maxHeaderSize` by more than a quarter, or the direct-memory limit or an unexpected exception inside the codec; the connection on a direct connection, the client leg on a tunnel's HTTP/2 legs), and on HTTP/3 `Http3ExceptionHandler` marks a QUIC connection closed through its pipeline, as Netty's HTTP/3 codec closes it for an `Http3Exception`. A QUIC transport or TLS error that quiche finds in what the client sent (a flow-control or stream-limit violation, a malformed frame, bad post-handshake TLS data) closes the connection outside its pipeline, so `Http3ExceptionHandler` marks the connection when Netty fires the error through the connection's pipeline, as a `QuicException` other than a stream reset or as an `SSLException` (`ServerClosedChannels.markTransportError`). A close of that connection afterwards, except a QUIC idle timeout, counts as MockServer's, since Netty's QUIC channel reports itself closed, and timed out if it did, before it closes the connection's streams, while a stream the client ends as the connection stays open is still the client's (`QuicConnectionCloseOrderIntegrationTest`). Netty also fires the few errors quiche returns sending that do not close the connection; a client's `CONNECTION_CLOSE` after one clears the mark (`clearTransportError`), as quiche takes no frame from the client once it has closed the connection for an error, so only a stateless reset after such an error is still taken as MockServer's. An HTTP/2 connection error raised writing, a client's `GOAWAY` or `CONNECTION_CLOSE`, a QUIC idle timeout and a client already gone are left unmarked. The first close of a body decides, so a later client-close call after a server close does not note the client. Replay (`SseAwareExpectationConverter`) strips all the internal headers, including this one. A body the upstream delimits by closing its connection is recorded the same way: once MockServer has closed or asked to close the upstream (`StreamingBody.isUpstreamCloseRequested()`), the last chunk the decoder makes when the connection closes is not taken as the body's end, so the stream ends truncated unless the client closed it with the property on. `maxStreamingCaptureBytes` still applies: a stream past it is recorded truncated, without timing unless `recordTruncatedStreamTiming` is on.

With `recordTruncatedStreamTiming` on (default `false`), the relay builds its `StreamingBody` with `keepChunkTimestampsWhenTruncated`, read once per stream. A body that becomes truncated, by `error()` (the upstream ends or breaks the stream without its last chunk, a stream idle timeout, an upstream failure, the unwritten-bytes bound, or a close MockServer causes) or by passing `maxStreamingCaptureBytes` in `addChunk`, then keeps the timestamps of the chunks it captured: the chunk that passes the limit is timed, as part of it was captured, while one with nothing captured is not. No chunk is timed after the cut, so the list never grows past the chunks of the captured bytes. The recording keeps `x-mockserver-stream-truncated: true` and gains `x-mockserver-chunk-delays-ms`. This is independent of `recordClientClosedStreamsComplete`: a stream the client closes is still recorded complete when that property is on, and truncated (now with timing) when it is off. With the property off the timestamps are dropped, as before. `SseAwareExpectationConverter` replays a truncated `text/event-stream` recording that has chunk delays as an `HttpSseResponse`: it drops an event the cut ended part way through (text after the last blank line), so each remaining event keeps its own index in the chunk delays, and adds `x-mockserver-fixture-warning`. A recording of any other content type, without chunk delays, or with no complete event keeps the static fallback.

#### Streams still open at a stop (`recordOpenStreamsOnStop`)

A stream is recorded only by its completion listener, so one still open at a stop was lost: the drain waited `stopDrainMillis` for its in-flight token (released only when its last chunk flushes), `httpState.stop()` then stopped the event log, and the channel close that ended the stream came after. With `recordOpenStreamsOnStop` on (default `false`), `HttpActionHandler.addRecordingListener` registers each stream's recording listener through `HttpState`'s `OpenRecordedStreams.track`, which keeps the stream, with a future, until that listener has run, whether the stream completes or fails. With the property off it is a plain `addCompletionListener`: nothing is tracked or allocated. A stop calls `OpenRecordedStreams.completeAllOnStop`, which ends each open stream with `StreamingBody.completeOnStop()` (on its upstream event loop, then closing the upstream), and waits, at most `OpenRecordedStreams.STOP_WAIT_MILLIS` (5 s), for those futures, so each `FORWARDED_REQUEST` entry, including one for a stream that ended by itself at that moment, is published before the stop goes on; a stream not recorded in time is logged at `WARN`. The client gets the normal end of the stream, so its in-flight token is released and the drain is not held. The recording keeps its chunk timing and carries `x-mockserver-stream-closed-by-mockserver-stop: true`; a stream tracked once the stop has begun is ended at once. `LifeCycle.stopAsync` calls it before the drain, `MockServer.stopAsync` before HTTP/3 stops (closing HTTP/3 streams would otherwise end them truncated), and `HttpState.stop()` again for the WAR and in-process servers. These calls share one deadline, set by the first: a later call still ends any stream opened since, but waits only for what is left of the 5 s of waiting, so a stuck stream holds the stop for at most 5 s in all and is logged at `WARN` once. `org.mockserver.cli.Main` registers a shutdown hook that calls `stop()` when this or any persistence property is on (`Configuration.persistsOnStop()`, see [cli.md](cli.md#stopping-on-sigint--sigterm)), so `SIGINT` and `SIGTERM` record the same way. `RecordOpenStreamsOnStopIntegrationTest` covers `stop()` and `PUT /mockserver/stop`, over HTTP/1.1 and HTTP/2. The CLI hook is decided at startup, so turning the property on with `PUT /mockserver/configuration` covers only the in-process stop paths.

### Mocked LLM Stream Capture in EXPECTATION_RESPONSE

A mocked LLM reply that is streamed (`httpLlmResponse` with `streaming: true`) is logged once, when its stream ends, as the `EXPECTATION_RESPONSE` entry a reply that is not streamed gets: message `returning response:{}for request:{}for action:{}from expectation:{}`, with the reply in its codec's whole (non-streamed) form, as if the call had not been streamed. So verification by expectation id, response verification, retrieval, the dashboard, the LLM optimisation report and the extension `served` listeners read a streamed call as they read one that is not streamed.

```mermaid
flowchart LR
    A["HttpActionHandler\nLLM_RESPONSE, streaming"] --> B["HttpLlmResponseActionHandler.handleStreaming\nevents + whole form + chaos change"]
    B --> C["HttpSseResponseActionHandler\nwrites head, events, end of body"]
    C -->|"every event and the end of body written"| D["EXPECTATION_RESPONSE\nwhole form"]
    C -->|"cut, changed, failed or stopped"| E["EXPECTATION_RESPONSE\nhead only, marked incomplete"]
```

`MockedStreamRecording` holds what each stream needs to log it: the head written, the whole form, and the first reason the stream was not sent as encoded. It stands in for the SSE handler's `responseEnded` callback, so a plain SSE stream carries nothing more. `HttpLlmResponseActionHandler.handleStreaming(…, withWholeForm=true)` encodes the whole form beside the events, after `ProviderCodec.withToolCallIds` gives each tool call without an id the id it is then streamed with. Message ids, response ids and timestamps the codec generates still differ between the stream and the whole form. The whole form also lacks what a reply that is not streamed gets after encoding and the stream never carried either: the `x-ratelimit-*` headers of a chaos token quota, and the `timing` block of an injected delay. The entry is logged exactly once (a compare-and-set): from the end-of-body write's listener (the HTTP/1.1 last chunk, HTTP/2 `END_STREAM` or HTTP/3 FIN), a failed write, a close of the channel (a listener added when the head is written), a stop, or a failure before the head. A stream is logged whole only once its end-of-body write has succeeded; on a Gemini JSON-array stream a failed closing `]` also counts as cut.

| How the stream ended | Logged `httpResponse` |
|----------------------|-----------------------|
| Every event and the end of the body written as encoded | The whole form with its status and headers, plus `x-mockserver-streamed-whole-form: true` |
| Chaos cut it (`truncateMode: MID_STREAM`) or added a malformed event | The head's status and headers, no body, with `x-mockserver-streamed: true`, `x-mockserver-stream-truncated: true` and `x-mockserver-stream-incomplete-reason: chaos-truncated` or `chaos-malformed-event` |
| A `RESPONSE_STREAM` breakpoint modified, dropped or injected an event, or closed the stream | As above, with reason `breakpoint-modified`, `breakpoint-dropped`, `breakpoint-injected` or `breakpoint-closed` |
| The client left, or a write (including the end of body) failed | As above, with reason `client-closed`, `write-failed` or `mockserver-error` |
| MockServer stopped while it was open | As above, with reason `mockserver-stopped` |
| The whole form could not be encoded | As above, with reason `whole-form-not-encoded` |
| The stream failed before its head was written | No response, with the old message `returning streaming LLM response for request:{}…` |

The whole-form entry does not carry `x-mockserver-streamed`, since the dashboard parses a body with that header as an event stream. All three headers are in `RecordingHeaders.ALL`, so `SseAwareExpectationConverter` strips them from fixtures. They stay in the other places a logged response goes: retrieval, the HAR, OpenAPI, Postman and Bruno exports of requests and responses, and the disk archive. `maxLoggedBodyBytes`, `redactSecretsInLog` with `fixtureBodyRedactFields`, and the compact log format apply to the entry as to any other response entry.

**Stop.** `HttpState.getOpenMockedStreams()` (`OpenMockedStreams`) holds each stream until its entry is published. Every stop path first calls `HttpState.completeOpenRecordedStreams`, which marks it stopping, so a stream that the stop closes (HTTP/3 stops before the drain and closes its streams) is logged as `mockserver-stopped` rather than `client-closed`; a client that leaves during the drain is logged that way too. `HttpState.stop()`, which the Netty, WAR and in-process stops all reach after the drain, then logs every stream still open as `mockserver-stopped` before it stops the event log, so each reaches stdout, the disk archive and the `served` listeners. This does not depend on `recordOpenStreamsOnStop`, and it waits for nothing.

**Counting and explain.** While recording, the `returning streaming LLM response…` entry logged when the stream starts is typed `INFO`, logged only at `INFO`, so a streamed call still counts once for verification, and that count appears when the stream ends rather than when it starts: a verify while the stream is open sees 0. Explain (`PUT /mockserver/explain`) reads the open set first, so a request whose stream is still open reports `MATCHED` with the expectation serving it, at any log level. A load-generated request (dropped by the event log anyway) is not recorded and keeps the old request-only `EXPECTATION_RESPONSE` entry, so it costs nothing more. A reply that is not streamed logs two `EXPECTATION_RESPONSE` entries, the request-only `returning LLM response…` and the response, so it counts twice for verification by expectation id or disposition. That is unchanged.

**Readers that now see streamed replies.** The MCP tools `verify_cost_budget` and `verify_structured_output` parse the logged response, so they now count streamed mocked calls and their verdicts can change. The request-and-response exports show a streamed call as its whole `application/json` (or provider) body, which is what the call returns when not streamed, not what went over the wire.

Plain `httpSseResponse` mocks, and the MCP and A2A responses built on them, WebSocket, gRPC streams and realtime voice keep their current entries: they are not LLM replies with a whole form.

## Event Log Storage

`CircularConcurrentLinkedDeque<LogEntry>` is a bounded, thread-safe deque. When either bound is reached, the oldest entries are evicted and their `clear()` method is called (releasing references for GC):

- **Count bound** — `maxLogEntries` (default: heap-based formula, up to 250,000).
- **Byte-budget bound** — `maxEventLogSizeInBytes` (on by default: a twentieth of the heap-ceiling budget at `INFO`/`WARN`/`ERROR`/`OFF`, a twelfth at `DEBUG`/`TRACE`; `0` disables it). The deque also tracks a running total of body bytes (`LogEntry.estimatedHeapSize()`) and evicts oldest-first when an incoming entry would push the total over the budget. The bytes waiting in the ring have their own cap, `Configuration.maxEventLogInFlightBytes()`: the larger of this budget and a heap-derived default (a seventh at `WARN`/`ERROR`/`OFF` and `INFO`, a twelfth at `DEBUG`/`TRACE`), so the small `INFO`/`WARN` retention budget, which keeps entries from outliving a young-GC cycle under load, does not make a burst drop events. The divisors are sized for both together. See [memory-management.md](memory-management.md) for the full byte-budget eviction design.

### Filtering Predicates

Static predicates filter log entries for different retrieval operations:

| Predicate | Passes Types |
|-----------|-------------|
| `requestLogPredicate` | `RECEIVED_REQUEST` |
| `requestResponseLogPredicate` | `EXPECTATION_RESPONSE`, `NO_MATCH_RESPONSE`, `FORWARDED_REQUEST` |
| `recordedExpectationLogPredicate` | `FORWARDED_REQUEST` |
| `expectationLogPredicate` | `EXPECTATION_RESPONSE`, `FORWARDED_REQUEST` |
| `notDeletedPredicate` | Any non-deleted entry |

**Filter ordering matters for CPU (issue #2359).** When a retrieve also applies an `HttpRequestMatcher`, the cheap type/not-deleted predicate is applied **before** the matcher. The matcher clones the request and runs full field-by-field matching, so running it first would evaluate it against deleted tombstones and wrong-type entries that are then discarded — making each `/retrieve` cost grow with total log size as the log fills toward `maxLogEntries` (and `clear` at `INFO` only tombstones entries, leaving them in the deque). Keep the predicate filter first when adding or changing a retrieve path. For the same reason, `clear` skips entries already marked deleted rather than re-matching them on every clear.

**No filter means every entry.** A log read with no filter, or with the empty filter `{}` that the retrieve endpoint (empty body), MCP `retrieve_logs` and the dashboard send for "all", runs no matcher (`MockServerEventLog.filterMatcher`, using `RequestMatchers.isUnfiltered`). An empty HTTP request matcher would reject every entry that carries a DNS or binary request, such as the `EXPECTATION_MATCHED` entry for a DNS query or the `CREATED_EXPECTATION` entry for a DNS mock, and those entries are only reachable through a log read. A filter that sets any field still runs its matcher, so an HTTP filter still leaves out DNS and binary entries, and an entry with no request still matches every filter. Recorded-request reads and request verification counts are the exception: their unfiltered form adds `notDnsOrBinaryRequest` (`MockServerEventLog.recordedRequestPredicate`), because the `RECEIVED_REQUEST` entry of a DNS query or binary message carries its definition (see below), and `{}` or `request()` there has always meant every HTTP request. Request-response pairs read entry types that never carry a DNS or binary request.

### Unmatched Request Retrieval

`MockServerEventLog.retrieveUnmatchedRequests(limit, Consumer<List<LogEntry>>)` retrieves the most recent `NO_MATCH_RESPONSE` log entries (requests that matched no expectation), leaving out failed forwards: their `502` is logged as `NO_MATCH_RESPONSE` too, but the request was forwarded or proxied, often by a matching forward expectation, so it belongs to `retrieveForwardFailures` below and must not be explained as unmatched or take a place within `limit`. It drains the disruptor first to ensure all pending events are processed, then iterates the event log in reverse order (most recent first) to return up to `limit` entries (capped at 100). This is used by `HttpState.explainUnmatched()` and the MCP `explain_unmatched_requests` tool to provide post-hoc mismatch diagnostics without requiring users to reconstruct the failing request.

`MockServerEventLog.retrieveForwardFailures(correlationId, limit, consumer)` does the same for failed forwards: the `NO_MATCH_RESPONSE` entries whose message format is `LogEntryMessages.FORWARD_FAILURE_MESSAGE_FORMAT` (written with each forward's `502`), most recent first, optionally for one correlation id. It backs `HttpState.explainForwardFailures()` and the MCP `explain_forward_failure` tool.

### Retrieve Response Size

**A retrieve builds its whole response in memory once, as the bytes the frontend writes, and answers `500` with an explanation when it cannot.** `HttpState.retrieve()` serialises the matching entries through a `Writer` (`SegmentedBytes.writer`) that encodes the text straight into a list of byte arrays, which start at 1 KiB and double up to 1 MiB and are kept rather than joined. The response body is a `StringBody` built from those arrays (`StringBody.fromSegmentedBytes`): Netty wraps them as one composite buffer, the servlets write them in turn, and HTTP/3 wraps them as one data frame, so no `String` of the response and no second copy of its bytes is made. Every format goes this way. `POSTMAN` writes its collection one item at a time through a `JsonGenerator`, and `HAR` converts each entry (with its bodies as text) only as it is written, so neither holds a model of the whole response. `OPENAPI` still builds its document as one Jackson tree, because operations are merged by path and method, and writes that tree into the arrays. The code formats write one expectation at a time and no expectation as a String: `JAVA` writes its code through `JavaCode`, which escapes each body as it is written, and the other languages write the expectation's JSON through a filtering writer (C# doubles each quote, Go escapes it when it holds a backtick, Rust chooses its raw-literal hashes), Go and Rust serialising it once more first to scan for the backtick or the hashes. Plain-text `LOGS` writes each message as `LogEntry.writeMessage` renders it (`StringFormatter.writeLogMessage`), streaming each argument's JSON through a writer that indents its lines; if an argument cannot be serialised as JSON, which the rendered message shows by its fields, the text is built again from the rendered messages. The `BRUNO` zip is written straight into the arrays and answered as a `BinaryBody` built from them (`BinaryBody.fromSegmentedBytes`), which the frontends write the same way. If an `OPENAPI`, `POSTMAN` or `BRUNO` export fails part-way, what was written is discarded and the retrieve answers what the String-built export answered on a failure: a minimal valid OpenAPI document, `{}`, or an empty zip body (the response is built whole before it is sent, so it can). The bytes, content type and redaction are the same as before; `HttpStateRetrieveGoldenTest` pins every type and format to digests recorded from the earlier implementation (with the random OpenAPI operation ids and the zip entries' times replaced first), and `HttpStateRetrieveAllocationTest` bounds what a large retrieve allocates per response byte. It runs twice: in the parallel phase, and in its own fork with C1 only (`-XX:TieredStopAtLevel=1`, the `allocation-tests-without-c2` execution), so a bound that holds only once C2's escape analysis has removed an allocation fails every run rather than now and then. For the same reason `JavaCode` writes the characters Java escaping leaves alone straight to the writer and hands commons-text's `ESCAPE_JAVA`, which allocates for every character it reads, only the characters it changes (`JavaCodeTest` checks the output against `escapeJava` for every UTF-16 unit). The writer encodes as `String.getBytes` does (an unpaired surrogate becomes `?`), keeping a high surrogate that ends one write for the next. Two limits remain:

| Limit | What hits it |
|-------|--------------|
| The heap | While the response is built the JVM holds it once, plus at most one partly filled 1 MiB array, on top of the log itself; serialising a recorded body also decodes it from its stored bytes |
| One buffer | The response holds at most `Integer.MAX_VALUE - 8` bytes (about 2 GB), the most one Netty buffer or one `Content-Length` frame can carry, whatever the heap; `SegmentedBytes` throws `OutOfMemoryError` past it |

Either way an `OutOfMemoryError` is thrown. A serializer's `RuntimeException` message, and the `ERROR` the serializer logs, say only how many values were being written and which one failed (for a log entry, its type and correlation id), through `SerializationFailure`; they never render the values, which would build a second copy of the log just as memory runs short. The other list serializers (requests, responses, request-response pairs, expectations, expectation ids, and the two expectation persistence classes) do the same. `retrieve()` catches the `OutOfMemoryError`, logs it at `ERROR` and answers `500` with a plain-text body that starts `the retrieve response is too large to build in memory`, names the error, and says how to retrieve less: a request matcher that matches fewer requests, clearing the log, keeping less in it (`maxLogEntries`, `maxEventLogSizeInBytes`, `maxLoggedBodyBytes`), or more heap. Every `type` and `format` returns through `retrieve()`, on every frontend (Netty, HTTP/3, the two servlets), so one catch covers them all. Without it an `Error` passes each frontend's `catch (Exception)`; `HttpRequestHandler` (HTTP/1.1 and HTTP/2) then closes the connection with no response.

The response is larger than the bodies it reports, because a byte that is not printable is written as a six-character JSON escape. Since 9.0.0 `LOG_ENTRIES` writes each body once: the entry's own request and response appear in full in `httpRequest`/`httpRequests` and `httpResponse`, and an argument that is that same request or response, or the curl command for the request, is written in `arguments` and in `message` in a compact form (`LogEntry.RedactedView.getSerializedArguments`/`getSerializedMessage`): a request as its method and path (`POST /upload`) and a response as its status code (`201`), as `compactLogFormat` shows them on the console, and the curl command as its request's method and path (`POST /upload`), where the console's compact form shows the start of the command. An argument that is any other request or response is still written in full. The dashboard and the plain-text `LOGS` formats are unchanged: they read `getArguments`/`getMessage`, which still quote the full request. A `RECEIVED_REQUEST` entry whose body is 1 MiB of zero bytes went from about 19 characters of `LOG_ENTRIES` response for each body byte (the body in `httpRequest`, again in `arguments`, and escaped twice in `message`) to about 6, and from 4 to 1.3 for random binary, written as base64. The expectation a forwarded or recorded exchange derives from its own request and response (`setExpectation(request, response)`) is written without their bodies (`getSerializedExpectation`), keeping its id, method, path, headers and status; a real expectation (matched or closest) is written in full. The in-memory expectation, which `RECORDED_EXPECTATIONS` retrieval in the other formats, the dashboard and *Capture as Mock* read, keeps its bodies. <!-- version-ref:keep -->

**Encoding long text (`BodyTextEncoder`).** `String.getBytes(charset)` sizes a working array as the text's length times the charset's largest bytes-per-character, in an `int`. On Java 17 a UTF-8 encode of a `String` held as UTF-16 asks for `length * 3` bytes, which is negative past 715,827,882 characters: a `NegativeArraySizeException` whose message is that negative size, although the encoded text would fit. (A `LOG_ENTRIES` retrieve of a large log used to answer exactly that, as `400` with a bare negative number, through the frontends' catch-all.) Every place that encodes a body's text therefore goes through `BodyTextEncoder`: the text bodies (`StringBody`, `JsonBody`, `XmlBody`, `FileBody`), `Body.getRawBytes()` for the bodies that keep no bytes of their own, `HttpRequest.getBodyAsJsonOrXmlString()` and the wire encode in `BodyDecoderEncoder`. Text short enough for the JDK's estimate goes to `getBytes` unchanged; longer text is measured with a `CharsetEncoder` and encoded into an array of exactly that size, giving the same bytes without the worst-case working array; text whose encoding is larger than one array throws `OutOfMemoryError` with the sizes in its message, the error the JDK raises for an array it cannot allocate.

The measured path differs observably from the JDK's only past 715 million characters, which takes gigabytes of heap. So `BodyTextEncoderTest` reaches it by lowering the two limits, `BodyTextEncoderUseTest` replaces the encoder to prove each of those places calls it, and `HttpStateRetrieveOutOfMemoryTest` raises the error from a recorded body rather than by exhausting the heap.

## Verification

### Request Count Verification

```mermaid
sequenceDiagram
    participant C as Client
    participant HS as HttpState
    participant EL as MockServerEventLog
    participant RB as Ring Buffer

    C->>HS: PUT /mockserver/verify
    HS->>EL: verify(Verification)
    EL->>RB: Publish RUNNABLE
    RB->>RB: Consumer thread runs verification logic
    
    Note over RB: 1. Filter log by request matcher 2. Count matching entries 3. Check VerificationTimes.matches(count)
    
    alt Count matches
        RB->>EL: Log VERIFICATION_PASSED
        EL-->>C: 202 Accepted (empty body)
    else Count mismatch
        RB->>RB: Retrieve all requests for error message
        RB->>EL: Log VERIFICATION_FAILED
        EL-->>C: 406 Not Acceptable (failure message)
    end
```

The request matcher (`VerificationDTO.httpRequest`, `VerificationSequenceDTO.httpRequests`) is read by `RequestDefinitionDTODeserializer`, the same polymorphic reader expectations, retrieve and clear use, so an OpenAPI matcher (`specUrlOrPayload` plus optional `operationId`) counts only the recorded requests that match that operation. Binding the field to `HttpRequestDTO` instead silently drops the OpenAPI fields and leaves an empty matcher that counts every request.

A DNS query or binary message is counted like an HTTP request. `DnsRequestHandler` and `BinaryRequestProxyingHandler` log its `RECEIVED_REQUEST` entry at every log level with its `DnsRequestDefinition` or `BinaryRequestDefinition`, so a DNS or binary matcher counts it, a sequence step finds it, and a DNS or binary filter retrieves it. A binary definition is cut to `maxLoggedBodyBytes` like an HTTP body (`truncateBodiesForLog`), is weighed in `estimatedHeapSize`, and its bytes are masked by the event-log redactor when `redactSecretsInLog` is on, as the binary handler's `SensitiveLogValue` arguments are. Matching and verification read the unredacted requests: a count filters the raw entries, and a request sequence matches its steps on `LogEntry::getHttpRequests`, redacting only the copies its failure message shows (`redactedRequestsForDisplay`), so redaction never changes whether a sequence passes. The logged `VERIFICATION_FAILED` entry keeps the raw requests and redacts them when rendered; `LogEntry.redactArgument` masks a `BinaryRequestDefinition` argument through the event-log redactor.

A DNS query or binary message has no response entry, so its `RECEIVED_REQUEST` entry carries the id of the expectation that answered it: one with a DNS response, or one with a binary response that is written or, on a relayed connection, replaces the upstream's reply. A query or message that no expectation answered, or that matched an expectation with no DNS or binary response, has no id. To know the id, both handlers log that entry after matching (in a `finally`, so a matcher that throws does not lose it), so at `INFO` the matcher's `EXPECTATION_MATCHED`/`EXPECTATION_NOT_MATCHED` entries precede it; it keeps the time the request arrived. Verification by expectation id, single or as a sequence of ids, and the other reads of the requests expectations answered use `answeredRequestLogPredicate`: `EXPECTATION_RESPONSE`/`FORWARDED_REQUEST` entries, plus a DNS or binary `RECEIVED_REQUEST` entry with an id. An HTTP request is still counted only from its response entry, and response retrieval, response verification, disposition and recorded expectations read the same entry types as before, so none of them sees a DNS or binary request.

Two kinds of verification still cannot count one, and `HttpState.verify` rejects them with an `IllegalArgumentException` (`400` and the reason), not a `406` failed verification, which the Java client's `verifyNever` reads as "not matched":

| Verification | Why it cannot count a DNS or binary request |
|---|---|
| With a response (single or sequence) | It counts request-response pairs; a DNS or binary request has no HTTP response |
| By disposition | It counts mocked or forwarded HTTP entries |

The Java client's `retrieveRecordedRequests` returns `HttpRequest[]`, so it leaves out DNS and binary definitions; `retrieveRecordedRequestDefinitions` returns them. The dashboard does not show them as received-request rows: `LogEntry.updateBody` renders only HTTP requests, so a DNS or binary row has no request and is skipped.

Clients build these DTOs with `RequestDefinitionDTO.of`, which maps every request definition type and throws for an unknown one instead of dropping it.

#### Verification Summary on Failure

When `detailedVerificationFailures` is on (the default) and a request-count, response or sequence verification fails, `VerificationFailureSummary` appends a `verification summary:` block after the existing message and its `closest match diff:`. Clients parse the message by prefix (the Node client cuts it at `, expected:<`), so the block is only ever appended, never inserted. For a request-count verification it states:

- the expected times and the matched count, naming matches counted on other cluster nodes, and the number of recorded requests;
- for a verification by disposition, how many recorded requests matched the request but were handled the other way (forwarded instead of mocked, or the reverse). This is one extra failure-path query over the log entries of the other disposition;
- up to three closest **non-matching** recorded requests (method, path, every differing field), fewest differing fields first and most recent first on a tie. A field that failed a schema also names its problems as `kind@location`, such as `body (type@$.id, required@$.name)`: at most three, each location at most 80 characters, then `N more` (`N+ more` when the field's list is at its 25-problem cap). The value found is never named, but a location can hold a property name taken from the request. Each is evaluated with `collectAllDifferences()` and `suppressMatchResultLogging()`, so it names every differing field and writes nothing to the event log. Only the 500 most recent recorded requests are ranked, and the block says when it ranked fewer than were recorded. A "found too often" failure skips this list;
- how many recorded requests arrived after the verification started: log entries whose `epochTime` is later than the instant `verify(...)` was called. This is mainly useful for a waiting (`timeout > 0`) verification. With cluster verify fan-in, the matched count includes the peers' matches but the recorded requests, near misses and late-arrival count cover only the node that answered the verify.

**Escaped credentials.** A schema problem shows a request value masked first, then escaped: `MatchDifference.foundValues` gives the JSON Schema, GraphQL-variables and JSON-RPC-params matchers `LogEntry.foundValueRedactor`, which hides a value holding one of the request's credentials (by header, cookie, query and body-field name) and collects them only when a value is first shown. The render-time scrub (`LogEntry.Redaction`) also matches each credential's JSON-escaped, control-character-escaped and XML-escaped forms, as the backstop for any site that escapes before the scrub runs, such as the XML Schema problem wording. A raw body quotes a credential as its client escaped it (`\/`, a `\u` escape in either case, a surrogate pair, `&#233;` or `&#xE9;`), so `SensitiveValueMatcher.scrub` and `containsAny` also match the values against an unescaped view of a text that holds such an escape (`EscapedView`), mapping each match back to the escaped stretch it came from; a text without one costs a single scan. Not covered: a header credential the client copies into a body field of a received request shows in that request's dump, which the event-log redactor masks by field name only; a failure report masks it (`ErrorBodyRedactor`).

**Masked closest-match diffs come from the real match.** The closest-match diff of a failed verify or verifySequence (`MockServerEventLog.shownRequestDiff`/`shownResponseDiff`) and the `attachMismatchDiagnosticToResponse` 404 (`RequestMatchers.masked`) show the differences of the one real match, of the raw verification or expectation with the raw closest request, so every reason, schema problem, count and location is that match's; nothing is matched again. `MatchDifference.shown` passes each value a difference prints through `org.mockserver.error.MismatchMask`, which finds the credentials by name in both documents, as `Credentials` does: credential headers, query and path parameters, every cookie, and the `fixtureBodyRedactFields` fields of JSON, form and XML bodies, with a JSON schema's `const`, `enum`, `default`, `examples` and `pattern` for such a field. A printed JSON value, such as a body or a header map, has those fields replaced by `***REDACTED***`; any text has each credential of 4 or more characters replaced wherever it appears, and reads `(value masked)` when it holds a shorter credential of its own field as a whole word. A schema problem at or under a credential, or whose found, expected or message text, or whose value at its pointer in the received body, holds one, reads `differs (value masked)` and keeps its kind, keyword, pointer and location, so no count or format describes the secret; an XML problem at the same line and column as a masked one is masked too. A schema failure's text is built again from its masked problems, with the same count. A body that names a configured field and cannot be read as JSON, a form or XML shows `differs (not shown, as it could not be checked for credentials)`. `LogEntry.errorBodyRedactor` keeps a matcher body's type (`keepsBodyMatcherType()`) only for the masked copies the report prints beside the diff. Fixture redaction still turns a redacted JSON body into a string body.

**The event log's explanations use the same mask, when `redactSecretsInLog` is on.** `MismatchMask.forLog` returns the mask only when the event log redacts, and null otherwise, so with the setting off these outputs are what the match recorded. `PUT /mockserver/explain`, `explainUnmatched` (`RequestMatchExplainer.compareFields`/`addDifferences`), `debugMismatch`, the DEBUG closest-match diff of an unmatched request (`RequestMatchers.maskedForLog`) and the did-not-match entry's "because" show the real match's lines through `MismatchMask.lines`. The "because" is masked as `HttpRequestPropertiesMatcher.failFast` builds it, so the stored entry (LOGS in every format, the console, the dashboard) carries the masked text: it follows the setting as it was when the request arrived, and the render-time scrub still applies. The mask is made only once a field has a difference to print, and kept on the evaluation's `MatchDifferenceCount`, so a match, or matching with redaction off, allocates nothing more (`MaskedBecauseCostTest`). `explainUnmatched`'s suggested fix also refuses to copy any value the mask hides. An XML document printed in a difference has its credential elements' content and attribute values and its credential attributes replaced, and an XMLUnit comparison that reads one keeps its kind and XPath with its values masked; a regex, JSON path or XPath body matcher that names a credential field is printed as `(value masked)`. Both XML rewrites are hand-written single passes (no regular expression), and text over 262,144 characters is masked whole, so a request body built to backtrack costs time linear in its size (`MaskedMismatchLinearCostTest`). A form, query or path credential is registered in each spelling a message may quote it in (`addEncoded`: as sent, decoded once or twice, `+` or `%20`, either hex case, encoded twice), a field name counts when it spells a credential after up to two decodings, a string matcher's body is read as a form when the request it is compared with is one, and a credential path parameter named by the expected template (`/users/{api_key}`) registers the received segment; `MismatchMask.pathForLog` hides such a segment in the explain and `explainUnmatched` request summaries. A logged request's own path is still shown as received, and so is each received request a failed verification lists, with the setting on or off. A real expectation is still written as authored in `LOG_ENTRIES` and in the log's text (`LogEntry.getRedactedExpectation`).

**A filter that cannot be built.** The public log reads that take a caller's `RequestDefinition` (and `clear(RequestDefinition)`) build its matcher on the calling thread, so an `UnusableMatcherException` reaches `HttpState`, which answers it `400 INVALID_REQUEST` for the log and the expectations alike. The verification paths still build theirs on the event thread and treat a failure as matching nothing, so `HttpState` first builds each verify and verifySequence matcher on the calling thread with `MockServerEventLog.requireUsableMatcher` (the matcher is cached, so the verification reuses it) and answers one that cannot be built `400 INVALID_REQUEST`, located at `$.httpRequest.body` or `$.httpRequests[i].body`, instead of a `406`. A matcher that builds is then checked with `ExpectationSchemaCheck.verificationRefusal`, the check saving an expectation makes: a schema that never matches or is undecided where every request must pass it (such as `{"type": "objekt"}`) is answered the same `400`, located where it is in the matcher, as otherwise `never()` or `atMost` would pass without checking anything.

Near misses are ranked against the same copies the failure message shows: with `redactSecretsInLog` on, those are the redacted requests, so a field that differs only in a redacted value (a masked header, for example) can rank differently than the raw request would. A waiting verification builds the block only on its final, logged evaluation; the in-between re-evaluations discard their message and skip the ranking.

The block is left out when it would add nothing: no non-matching request to list, no request with the other disposition, nothing arrived late, and the verification did not wait. For a verification by expectation id, the recorded requests are those that matched any expectation, the same set the closest-match diff uses. It is built on the failure path only; a passing verification pays nothing.

The other verification kinds get the same block, with the same 500-entry budget, three near misses and "left out when it adds nothing" rule:

| Verification | What the block states |
|---|---|
| Response count (`httpResponse` set) | expected vs matched count among the recorded responses (already narrowed by any request matcher); the three closest non-matching responses as `METHOD /path returned STATUS`, with the differing response fields (`response status`, `response headers`, `response cookies`, `response body`); responses logged after the verification started. Ranked against the raw responses, as the count is; described from the redacted copies. "Found too often" skips the list |
| Request sequence | which step failed (`step 2 of 3`) and where its search began (after the recorded request that matched the previous step); how many earlier requests matched the failed step but came before the previous step's match (out of order), excluding that match itself; the three closest non-matching requests for the failed step; late arrivals. The step line is always new, so the block is always appended |
| Response-aware sequence | as for a request sequence, over request-response pairs; a near miss names request fields (`path`) and response fields (`response status`) together |
| Expectation-id sequence | the failed step and the out-of-order count only: steps match by id, so there are no fields to rank, and these entries carry no arrival time |

For a sequence, the 500-entry budget covers the near misses and the out-of-order count together (the most recent 500 recorded entries), and the block says so with `only the 500 most recent of N recorded requests were checked`. A sequence step whose request is not an `HttpRequest` (an OpenAPI matcher) gets the step line only, with no near misses and no out-of-order count, in request and response-aware sequences alike: judging a pair on its response alone would report matches that are not there.

#### Server-Side Eventual Verification (`timeout`) — #1713

Both `Verification` and `VerificationSequence` carry an optional `timeout` (milliseconds). When it is
`null`, absent, or `0`, verification is **single-shot**: `MockServerEventLog.verify(...)` evaluates the
event log once and immediately accepts (`202`) or rejects (`406`) — byte-identical to the original
behaviour (no listener, no scheduling). When `timeout > 0`, verification becomes **eventual**: the
server re-evaluates as the log changes until the verification passes or the deadline elapses.

```mermaid
flowchart TD
    A["verify(timeout > 0)"] --> B["first evaluation\n(logging suppressed)"]
    B -->|"passes"| P["final logging-on eval\nlog PASSED, complete 202"]
    B -->|"fails"| C["register transient MockServerLogListener\narm deadline on scheduler executor"]
    C --> D{"updated() notification\n(coalesced ~250ms)"}
    D -->|"re-eval passes\n(suppressed)"| Q["completeOnce"]
    D -->|"re-eval fails\n(suppressed)"| E["keep waiting"]
    C --> F{"deadline fires"}
    F --> Q
    Q --> G["cleanup, then ONE final logging-on eval\nlog PASSED/FAILED, complete 202/406"]
```

The harness lives in `MockServerEventLog.eventuallyVerify(...)` / `armEventualVerification(...)` and is
shared by request, response, and sequence verification (each supplies a `SingleVerificationEvaluation`
lambda that calls the existing `verifyRequest` / `verifyResponse` / `verifySequenceOnce`, threading a
`logResult` flag).

- **Exactly one logged outcome.** Intermediate re-evaluations during the wait run with
  `logResult = false`, so a failing-and-waiting verify does **not** append a `VERIFICATION_FAILED` entry
  per retry (which would pollute the bounded ring buffer — up to ~`timeout / 250ms` entries — and could
  evict real traffic). Only the winning completion (first pass or the deadline) runs one final
  `logResult = true` evaluation that emits the single `VERIFICATION_PASSED`/`VERIFICATION_FAILED` entry.
  Single-shot (`timeout` null/0) is unchanged: its one evaluation always logs.
- **One report per verification.** An intermediate re-evaluation that fails only counts: `verifyRequest`,
  `verifyResponse` and the two sequence failure builders answer the constant `NOT_YET_VERIFIED` when `logResult`
  is false, skipping the serialisation, the other-disposition count and the closest-match diff, since the harness
  only tests the result for blank. The failure report is built once, by the final evaluation, however many events
  arrive while it waits (`MockServerEventLogEventualVerificationReportTest` checks N and 10N events).
- **Single-completion guard.** An `AtomicBoolean` ensures the result consumer is invoked exactly once,
  whether the first passing re-evaluation or the deadline wins the race; the winner re-derives the real
  result (so a request arriving right at the deadline is honoured) in its final logging-on evaluation.
- **No leak.** On completion the transient listener is always unregistered and the deadline
  `ScheduledFuture` is always cancelled (via the same single-completion guard) — before the final
  evaluation runs, so it cannot itself re-trigger the listener.
- **No I/O-thread blocking.** Re-evaluation runs on the coalesced notification path (scheduler
  executor) and the deadline runs on the scheduler — completion is delivered through the existing async
  result consumer, never a blocking sleep on the request thread.
- **Coalesced-notification safe.** Because async listener notifications are debounced (~250 ms), the
  harness also re-runs the evaluation once right after registering the listener, so a passing event that
  arrived between the first evaluation and registration is not missed.
- **Bounded.** The accepted timeout is hard-capped at `MockServerEventLog.MAX_VERIFY_TIMEOUT_MILLIS`
  (60 s) so a client cannot tie up server resources indefinitely. When no scheduled executor is available
  (synchronous `Scheduler`, e.g. WAR/servlet) the eventual path cannot be armed and verification
  degrades gracefully to single-shot.

This is the **server-side** complement to the Java client's existing client-side timeout-aware
`verify(request, times, Duration)` poll (see "Verification in Parallel Testing" below); a non-Java
client can now get eventual semantics by setting `timeout` on the verification JSON instead of polling.

`VerificationTimes` supports:
- `never()` — must not have been received
- `once()` — exactly 1
- `exactly(n)` — exactly n
- `atLeast(n)` — n or more
- `atMost(n)` — n or fewer
- `between(min, max)` — within range

#### Verify by Disposition

`Verification.withDisposition(Disposition)` narrows a request-count verification to only those requests handled with a particular disposition:

| Disposition | Counts log entries of type | Meaning |
|-------------|----------------------------|---------|
| `FORWARDED` | `FORWARDED_REQUEST` | request was forwarded/proxied to an upstream server |
| `MOCKED` | `EXPECTATION_RESPONSE` | request matched an expectation and got a mocked response |
| (unset) | `RECEIVED_REQUEST` | every received request (original behaviour) |

When a disposition is set, `MockServerEventLog.retrieveRequests(Verification, ...)` swaps `requestLogPredicate` for `forwardedRequestLogPredicate` or `mockedRequestLogPredicate` (both exclude `NO_MATCH_RESPONSE`, MockServer's own auto-404). The disposition is serialized as the `disposition` field on the verification JSON (enum `MOCKED`/`FORWARDED`). It applies to the request-count path only — it is ignored for response verification (`httpResponse` set) and expectation-id verification.

#### Soft / Collecting Verify (`verifyAll`)

`MockServerClient.verifyAll(Verification...)` runs every supplied verification client-side and, instead of throwing on the first failure like `verify(...)`, collects all failure messages and throws a single `AssertionError` listing every mismatch. This is purely a client convenience — each verification is still sent through the standard `PUT /mockserver/verify` path; no server change is involved.

### Response Verification

When `Verification.httpResponse` is non-null, the verification switches from the request-only path to a response-aware path that counts matching **request-response pairs** rather than received requests.

```mermaid
sequenceDiagram
    participant C as Client
    participant HS as HttpState
    participant EL as MockServerEventLog
    participant RB as Ring Buffer

    C->>HS: PUT /mockserver/verify (with httpResponse)
    HS->>EL: verify(Verification)
    EL->>RB: Publish RUNNABLE
    RB->>RB: Consumer thread runs verifyResponse logic

    Note over RB: 1. retrieveRequestResponses() using responseVerificationLogPredicate (excludes NO_MATCH_RESPONSE)
    Note over RB: 2. Map LogEntry → LogEventRequestAndResponse (request + response pair)
    Note over RB: 3. If httpRequest set, filter pairs by HttpRequestMatcher
    Note over RB: 4. Build HttpResponseMatcher from httpResponse template
    Note over RB: 5. Filter pairs by responseMatcher.matches(pair.getHttpResponse())
    Note over RB: 6. Check VerificationTimes.matches(matchingPairs.size())

    alt Count matches
        RB->>EL: Log VERIFICATION_PASSED
        EL-->>C: 202 Accepted (empty body)
    else Count mismatch
        RB->>RB: Serialize actual responses for error message
        RB->>EL: Log VERIFICATION_FAILED
        EL-->>C: 406 Not Acceptable ("Response not found ..." message)
    end
```

**Dispatch logic** in `MockServerEventLog.verify(Verification, Consumer<String>)`:

```java
if (verification.getHttpResponse() != null) {
    verifyResponse(verification, logCorrelationId, resultConsumer);
} else {
    verifyRequest(verification, logCorrelationId, resultConsumer);
}
```

The `verifyResponse` path uses `responseVerificationLogPredicate` — an alias for `expectationLogPredicate` — which passes only `EXPECTATION_RESPONSE` and `FORWARDED_REQUEST` entries. It deliberately **excludes** `NO_MATCH_RESPONSE` (MockServer's own auto-generated 404 for unmatched requests), so a template such as `response().withStatusCode(404)` does not accidentally count MockServer's own no-match responses. The `requestResponseLogPredicate` used by `/retrieve` is intentionally broader (includes `NO_MATCH_RESPONSE`); the verification predicate is a separate alias so future changes to one do not silently affect the other.

#### Response Matching Semantics

`HttpResponseMatcher` (`mockserver-core/src/main/java/org/mockserver/matchers/HttpResponseMatcher.java`) is a self-contained matcher built from the `HttpResponse` template in a `Verification` or `VerificationSequence`. Every field is optional: an unset field imposes no constraint, so a null template matches any response.

| Field | Matching strategy | Notes |
|-------|-------------------|-------|
| `statusCode` | Exact integer equality | Not used when `statusCodeRange` is set |
| `statusCodeRange` | `StatusCodeMatcher` — class range or numeric operator | See below |
| `reasonPhrase` | `RegexStringMatcher` — string or regex | Respects `matchExactCase` (see below) |
| `headers` | `MultiValueMapMatcher` — subset match, extra response headers allowed | Notted key/value strings supported |
| `cookies` | `HashMapMatcher` — subset match, extra cookies allowed | Same semantics as request cookie matching; notted values supported |
| `body` | `BodyMatching` dispatch — full parity with request body matching | See below |

**Status-code range / operator matching (`statusCodeRange`)** — `StatusCodeMatcher` supports three forms:

- **Exact** (default): when `statusCodeRange` is absent/blank, exact `Integer` equality is used.
- **Class range**: a single digit followed by `XX` (case-insensitive), e.g. `"2XX"` or `"5xx"`, matches the range `[N00, N99]`.
- **Numeric operator**: a leading comparison operator followed by a number, e.g. `">= 400"`, `"> 200"`, `"< 300"`, `"<= 204"`, `"== 201"`. Delegated to `NumericComparisonMatcher`.

When both `statusCode` and `statusCodeRange` are set on the template, `statusCodeRange` takes priority (the matcher is built from it). An unparseable `statusCodeRange` expression is a clean non-match (logged at DEBUG; never throws).

**`matchExactCase` scope** — the `reasonPhrase` matcher honours the `matchExactCase` configuration flag: when `true`, the reason-phrase comparison is case-sensitive. This mirrors the request-side behaviour for method, path, and string-body. Header names/values, cookie names/values, and query parameters are always matched case-insensitively regardless of this flag. The flag has no effect on `statusCode`/`statusCodeRange` (numeric) or on control-plane operations (clear/retrieve).

**Body matching** — response body matching shares `BodyMatching` (`mockserver-core/src/main/java/org/mockserver/matchers/BodyMatching.java`) with request matching. This means:

- All body matcher types are supported: string, regex, sub-string, JSON, JSON Schema, JSONPath, XML, XML Schema, GraphQL, JSON-RPC, binary, multipart.
- The template body is read as a request body matcher: `VerificationDTO.httpResponse` and `VerificationSequenceDTO.httpResponses` are deserialised by `VerificationHttpResponseDTODeserializer`, which parses `body` with the request `BodyDTODeserializer` (so `subString`, `matchType`, `not` and every type survive). A matcher with no content type (regex, JSON path, ...) cannot be an `HttpResponse` body, so it travels wrapped in `ResponseMatchingBody` (`HttpResponse.withBodyMatching(...)` in Java), which `HttpResponseMatcher` unwraps and `Expectation.thenRespond` rejects. The response deserialiser used for expectation actions only knows string, JSON, XML, binary and file bodies, which is why verification must not use it.
- `optional: true` body template matches a response with no body.
- XML and form actual bodies are converted to JSON before JSON-family matching.
- Binary matchers try the decompressed bytes; for response bodies (no compressed-original representation) only one byte array is tried.
- An absent actual body is a clean non-match for JSON/XML matchers (no internal NPE).

**`detailedVerificationFailures` now covers response verification** — when `detailedVerificationFailures` is `true` and a response verification fails, MockServer appends a field-level closest-response diff to the error message. It scores recorded responses by how many fields differ from the template, picks the closest one, and lists the differing fields with expected-vs-found values. This is diagnostic only and never changes the pass/fail result.

**Intentional asymmetries vs. request matching** — features present on the request side that are absent from response matching:

- There is no top-level `not(...)` on a response template. The `HttpResponse` model has no `isNot()` method. Per-field negation (notted header/cookie strings and body `not`) still works.
- `connectionOptions` and HTTP trailers are not matched; they are action-configuration fields, not observable response properties.
- Control-plane operations (clear, retrieve) do not apply `matchExactCase`.

### Sequence Verification

Sequence verification checks that requests were received in a specific order:

```mermaid
sequenceDiagram
    participant C as Client
    participant EL as MockServerEventLog

    C->>EL: verify(VerificationSequence)
    Note over EL: Consumer thread: 1. Retrieve all received requests 2. Walk forward through list 3. For each expected request, find next match after last position 4. If any expected request not found in order, report failure
```

Verification can be done by request matcher or by expectation ID.

**Field-level closest-match diff on sequence failure** — when `detailedVerificationFailures` is enabled (on by default) and a request-matcher sequence step fails to find a match, the failure message appends a `closest match diff:` block for that specific step (via the same `buildClosestMatchDiff` used by single-request verify), naming the differing fields (method/path/headers/body/...) for the closest recorded request. Response-aware sequences append the analogous `buildClosestResponseMatchDiff` for the failing step's response template. The expectation-ID path appends no diff (steps match by recorded expectation id, not request fields). The diff is diagnostic only; when `detailedVerificationFailures` is disabled the legacy message format is unchanged.

**Request matcher count verification** filters `RECEIVED_REQUEST` entries. **Expectation ID verification** retrieves entries matching `expectationLogPredicate` (includes `EXPECTATION_RESPONSE`, `FORWARDED_REQUEST`). **Sequence verification** scans recorded requests in order rather than counting.

#### Response-Aware Sequence Verification

When `VerificationSequence.httpResponses` is non-empty, sequence verification switches to a response-aware path that checks both requests and responses at each step:

1. Validates inputs: an entirely-empty sequence (no expectation IDs, no requests, no responses) is rejected; when both `httpRequests` and `httpResponses` are non-empty they must be the same length, otherwise the sequence is rejected (a mismatched-length sequence previously padded with null and silently passed the unspecified steps — this is no longer allowed).
2. Retrieves all recorded request-response pairs via `retrieveRequestResponses()` using `responseVerificationLogPredicate` (excludes `NO_MATCH_RESPONSE`).
3. Iterates `stepCount = httpResponses.size()` steps; `httpRequests` may be empty (response-only sequence).
4. At each step, creates an `HttpRequestMatcher` from `httpRequests[i]` (if present) and an `HttpResponseMatcher` from `httpResponses[i]`; a null matcher acts as a wildcard for that side.
5. Uses a forward-scanning pointer (`pairLogCounter`) that only advances — order is preserved.
6. A step passes when both matchers match the same `LogEventRequestAndResponse` entry: `requestMatches && responseMatches`.
7. If any step fails to find a match after the previous step's position, the sequence verification fails; the failure message serializes the response side (not the request side) to make the failure actionable.

### Verification in Parallel Testing

**Common issue (#1713):** When running tests in parallel, verification may intermittently fail even though requests were sent successfully.

**Root causes:**

1. **Async application under test** — If your application sends requests asynchronously (e.g., fire-and-forget, background workers), calling `verify()` before the application has actually sent the request will fail. Verification queries are themselves published as `RUNNABLE` events to the same disruptor ring buffer as request recording. Because the Disruptor has a single consumer thread that processes events in FIFO order, a verification query published after a log entry is guaranteed to see that entry. This means: once a request has reached MockServer and been published to the ring buffer, subsequent verification calls will see it.
2. **Log eviction** — The event log is bounded by `maxLogEntries` (default: `min(heap ceiling KB / 8, 250000)`). In high-throughput parallel testing, old entries may be evicted before verification runs, and under sustained load entries can be dropped before they are recorded. An upper-bound verification then fails closed with a message naming which of these happened since the last reset and its remedy (see [memory-management.md](memory-management.md#ring-in-flight-bounding-and-drops)).
3. **Cross-test interference** — If multiple tests share the same MockServer instance, requests from other tests may inflate the count or interfere with sequence verification.

**Solutions:**

- **Increase `maxLogEntries`** if running many parallel tests that generate thousands of requests:
  ```java
  ConfigurationProperties.maxLogEntries(200_000);
  ```
- **Use separate MockServer instances per test** (different ports or separate containers) to isolate event logs
- **Use unique test identifiers** if sharing an instance:
  - Unique paths per test: `/test/{testId}/...`
  - Unique headers or query parameters in matchers
  - Avoid broad matchers like only `path("/api")` in parallel tests
- **Be careful with `clear()` / `reset()`** — they affect all tests sharing the instance
- **Retry verification with backoff** if testing asynchronous systems where you need to wait for the application to send requests. The Java client has this built in via timeout-aware overloads (no external retry helper needed):
  ```java
  // Eventual verification: poll until the request arrives or the timeout expires
  mockServerClient.verify(request, VerificationTimes.once(), Duration.ofSeconds(5));

  // Negative-within-timeout: assert no matching request arrives during the window
  mockServerClient.verifyNever(request, Duration.ofSeconds(2));
  ```
  These poll the standard `PUT /mockserver/verify` endpoint client-side with a 100 ms backoff (`MockServerClient.verify(Verification, Duration)` / `verifyNever(Verification, Duration)`); there is no server-side wait. `verifyNever(RequestDefinition, Duration)` polls with `atLeast(1)`, which reads evicted entries as "no match", so it ends with one `never()` check that hits the eviction guard; this stop-gap goes once the server can hold a verification for a window. The equivalent with an external library is:
  ```java
  // Wait for application under test to send request, not for MockServer to process it
  Awaitility.await()
      .atMost(Duration.ofSeconds(5))
      .pollInterval(Duration.ofMillis(100))
      .untilAsserted(() -> mockServerClient.verify(request, VerificationTimes.once()));
  ```
- **Debug by retrieving recorded requests** — if verification fails, check what was actually recorded:
  ```java
  // Retrieves recorded requests (not the full event log)
  HttpRequest[] recorded = mockServerClient.retrieveRecordedRequests(null);
  System.out.println("Recorded requests: " + Arrays.toString(recorded));
  ```

See consumer documentation at [/mock_server/verification.html#how_verification_works](https://www.mock-server.com/mock_server/verification.html#how_verification_works) for user-facing guidance.

## Retrieve Formats (Expectation Code Generation)

`PUT /mockserver/retrieve?type=<scope>&format=<format>` converts recorded or active state into a
chosen representation. The `format` query parameter maps to the `Format` enum
(`mockserver-core/.../model/Format.java`) via `Format.valueOf(param.toUpperCase())`, defaulting to
`JSON`. `HttpState.retrieve()` dispatches on `(scope, format)` in four `switch(format)` blocks —
one per scope: `REQUESTS`, `REQUEST_RESPONSES`, `RECORDED_EXPECTATIONS`, `ACTIVE_EXPECTATIONS`.

| Format | Scopes producing code/output | Content-Type | Generator |
|--------|------------------------------|--------------|-----------|
| `JAVA` | recorded + active expectations | `application/java` | `ExpectationToJavaSerializer` (typed builder DSL) |
| `JAVASCRIPT` | recorded + active expectations | `application/javascript` | `ExpectationToJavaScriptSerializer` |
| `PYTHON` | recorded + active expectations | `text/x-python` | `ExpectationToPythonSerializer` |
| `GO` | recorded + active expectations | `text/x-go` | `ExpectationToGoSerializer` |
| `CSHARP` | recorded + active expectations | `text/x-csharp` | `ExpectationToCSharpSerializer` |
| `RUBY` | recorded + active expectations | `text/x-ruby` | `ExpectationToRubySerializer` |
| `RUST` | recorded + active expectations | `text/x-rust` | `ExpectationToRustSerializer` |
| `PHP` | recorded + active expectations | `application/x-httpd-php` | `ExpectationToPhpSerializer` |
| `JSON` | all | `application/json` | `ExpectationSerializer` / `RequestDefinitionSerializer` |

**Why the non-Java languages are cheap.** Unlike the Java client (which needs the typed builder DSL,
hence the ~20-class `*ToJavaSerializer` family), every other official client accepts an expectation as
a JSON object. So each `ExpectationTo<Lang>Serializer` (all in `org.mockserver.serialization.code`)
reuses the existing JSON serialization (the same `ExpectationSerializer` used for `format=json`) and
wraps each expectation in the language's real upsert call plus an import/instantiation preamble — one
call per expectation. The embedded JSON is byte-identical to `format=json`, so the generated code
round-trips through the real clients.

- **JavaScript**: `const { mockServerClient } = require('mockserver-client');` then one
  `mockServerClient("localhost", 1080).mockAnyResponse(<expectation JSON>);` per expectation. An
  expectation whose JSON holds a `"__proto__"` key (a header, query parameter or cookie can have that
  name) is embedded as `JSON.parse("<escaped JSON>")` instead, because an object literal would treat
  that key as the prototype and drop it.
- **Python**: `import json` / `from mockserver import MockServerClient, Expectation` then one
  `client.upsert(Expectation.from_dict(json.loads(r"""<expectation JSON>""")));` per expectation.
  The raw (`r`) prefix leaves the JSON's backslash escapes for `json.loads` to decode.
- **Go**: `mockserver.New("localhost", 1080)` then `json.Unmarshal([]byte(`​`<JSON>`​`), &e); client.Upsert(e)`.
  A Go raw-string (backtick) literal carries the JSON; it falls back to a double-quoted interpreted
  string if the JSON contains a backtick or a byte order mark (U+FEFF, which Go rejects in a source
  file except at its start). The first expectation declares `var e`; later ones reset it with
  `e = mockserver.Expectation{}`.
- **C#**: `new MockServerClient("localhost", 1080)` then
  `client.Upsert(JsonSerializer.Deserialize<Expectation>(@"<JSON>", jsonOptions));`. The JSON sits in a
  C# verbatim string (`@"..."`, double-quotes doubled).
- **Ruby**: `require 'mockserver-client'` then
  `client.upsert(MockServer::Expectation.from_hash(JSON.parse(<<'JSON')));` with the JSON in a
  single-quoted heredoc, which Ruby takes verbatim: no `#{}` interpolation and no escape processing.
- **Rust**: `ClientBuilder::new("localhost", 1080).build()?` then
  `client.upsert(&[serde_json::from_str::<Expectation>(r#"<JSON>"#)?])?;`. The hash count of the raw
  string is bumped if the JSON contains a quote-followed-by-hashes terminator. JSON that holds a
  text direction control character (U+202A–U+202E, U+2066–U+2069), which rustc rejects in a literal
  as written, is embedded instead as an escaped string with `\u{..}` escapes.
- **PHP**: `new MockServerClient('localhost', 1080)` then
  `$client->upsertExpectation(Expectation::fromArray($decode(<<<'JSON' ... JSON)));`. The JSON
  sits in a nowdoc (no interpolation). The PHP client's `Expectation::fromArray()` factory stores the
  decoded array verbatim and replays it from `toArray()`, so every field round-trips without a typed
  field-by-field inverse. `$decode`, emitted once at the top in plain PHP so released clients run it,
  gives the arrays `json_decode(..., true)` gives except that an empty object stays a `\stdClass`:
  `json_decode(..., true)` turns a match-all `httpRequest` into `[]`, which the server rejects.

Each generator escapes the embedded JSON for its language's string literal, so hostile values (quotes,
backslashes, newlines, and the language's own raw-string/heredoc terminator) copy-paste cleanly. The
embedding relies on the JSON being well-formed Jackson output, whose lines never equal a heredoc
terminator: a scalar JSON body is written as its original text only when that text is exactly one
standard JSON value (`JsonBodySerializer.writeScalar`), and otherwise as its parsed value, so content
after the value cannot reach the generated code. `GeneratedCodeLiteralSafetyTest` runs a corpus of
quotes, backslashes, newlines, `$`, backticks, interpolation markers and unicode in every field through
every generator (including Java and curl), and parses or runs the output with each language's own
toolchain where it is on the PATH (`node`, `python3`, `ruby`, `go`, `rustc`, `dotnet`, `php`, `sh`,
and the in-process Java parser), skipping a language whose toolchain is missing. The same test checks
the curl command's argv under `sh`, and that each Bruno and Postman export reads back as the same
request, with a note for each part left out or changed and no `{{` that the tool would fill in. The
`BRUNO` case reads each `.bru` file with `BrunoFileReader`. That reader reimplements Bruno's grammar
(from `bruToJson` in `@usebruno/lang`) for the blocks an export writes, and fails on any annotation,
disabled pair, list value or extra block. The `BRUNO_LANG` case runs Bruno's own parser instead. It
runs only where `node` is installed and `MOCKSERVER_BRUNO_LANG_MODULES` names a `node_modules` folder
that holds `@usebruno/lang`. The CI build image has a JDK, `sh` and `ruby`, so in CI these cases run:
Java, curl, Ruby, Bruno and Postman. The JavaScript, Python, Go, C#, Rust, PHP and `BRUNO_LANG` cases
skip in CI.
`GeneratedCodeLiteralStructureTest` covers those languages everywhere, with no toolchain: it reads
each embedded literal back by the language's own literal rules (heredoc and nowdoc terminator lines,
raw-string hash counts, verbatim quote doubling, the Python raw literal's closing quotes, the Go
byte-order-mark fallback, the Rust escape fallback, and the JavaScript `JSON.parse` route for a
`"__proto__"` key) over the same corpus and compares the result with the expectation JSON.

The curl command quotes the URL, each header and the body in single quotes, quotes a method that is
not a plain word, sends a body that starts with `@` with `--data-raw`, adds `--globoff` when the URL
holds `[`, `]`, `{` or `}`, and leaves out a header whose name starts with `@` (which curl reads as a
file), noting the omission in a trailing shell comment.

The Bruno and Postman exports percent-encode the path and the query names and values in the request
URL. They write every header value, every query value, and the cookies as one `Cookie` header. They
leave out any header or body that holds `{{`, because both tools fill in `{{name}}` from their
variables, and the Bruno CLI from the whole environment. Postman writes a method that holds `{{` as
`GET`. The Postman item name, and the example response's body, headers, reason phrase and
body content type, follow the same rule. No note names the variable reference it describes.

A Bruno request file follows Bruno's own writer (`jsonToBru`):

- A key that is not an HTTP token is written as a quoted key.
- A value with line breaks is written as a `'''` block, indented four spaces.
- A method other than the nine standard ones is written in an `http { method: ... }` block.

Anything Bruno would read back differently is left out or changed, and a `Note:` line in the `docs`
block says what (`brunoKey`, `brunoValue`):

- A key starting with `~`, which Bruno reads as disabled.
- A key holding a backslash or a line break, or the key `__proto__`, which Bruno's parser loses.
- A value Bruno would trim, start a `'''` block at, or read as a list.
- A method Bruno cannot write, which becomes `GET`.
- A carriage return in a body, which Bruno reads as a line break.

A Postman export notes what it leaves out in the request `description`. These
are all expectation-scope formats; for `REQUESTS`/`REQUEST_RESPONSES` they return a clear "not
supported" message, exactly as `JAVA` does for `REQUEST_RESPONSES`. The dashboard surfaces these via
Library → Export (format dropdown + "Copy as code" button). The same Export tab also offers
**verification code** for the recorded-requests scope in Java, JavaScript, Python, Go, C#, Ruby and
Rust — that code is generated client-side in the dashboard (by `verificationCodegen.ts`) from the
retrieved request JSON, one `verify(...)` per request, rather than by a server-side serializer.

## Record &rarr; Mock (Consolidation, Promotion, HAR Import)

Raw recorded expectations are a verbatim 1:1 dump: `MockServerEventLog.retrieveRecordedExpectations()`
maps every `FORWARDED_REQUEST` log entry (via `LogEntry::getExpectation`) to an exact-match
`Times.once()` expectation. Recording 50 hits to `GET /users/123` therefore yields 50 identical,
brittle expectations. `RecordedExpectationPostProcessor` turns that dump into reusable mocks.

```mermaid
flowchart LR
    LOG["FORWARDED_REQUEST\nlog entries"] --> RET["retrieveRecordedExpectations()\n(verbatim, Times.once())"]
    RET -->|"?consolidate=true"| CONS["RecordedExpectationPostProcessor.consolidate()"]
    CONS --> OUT["reusable mocks:\nTimes.unlimited(),\n{id} path params,\nSEQUENTIAL responses,\nvolatile headers stripped"]
    RET -->|"default (no option)"| VERBATIM["unchanged output"]
```

Two engines live in `RecordedExpectationPostProcessor` (both pure functions):

| Method | Behaviour | Trigger |
|--------|-----------|---------|
| `deduplicateAndTemplatize(list, templatizeValues)` | Conservative dedup: preserves recorded `Times`, emits **one expectation per distinct response** (differing responses are *not* merged). | config flags `deduplicateRecordedExpectations` / `templatizeRecordedValues` |
| `consolidate(list, parameterizeValues)` | Record&rarr;mock: **one expectation per request shape**, `Times.unlimited()`, differing responses **sequenced** into a `SEQUENTIAL` list, volatile request headers stripped (reusing `HarImporter.volatileRequestHeaders()`). | `?consolidate=true` retrieve/import query param, or the promote endpoint |

`consolidate` groups eligible exchanges (concrete `HttpResponse` only) by structural signature
(method + templatized path shape + body shape). Where a group spans several concrete ids the varying
`/users/{id}` segments become declared path parameters; a single id keeps its concrete path. Distinct
responses are collected in first-seen order and de-duplicated — identical hits collapse to one
response, differing responses become a `ResponseMode.SEQUENTIAL` multi-response list on a single
expectation. With `parameterizeValues` (`?parameterize=true`) volatile query-parameter, header and
JSON-body leaf values are additionally generalised to regex matchers (same heuristics as
`deduplicateAndTemplatize`).

`HttpState.postProcessRecordedExpectations(list, request)` wires the query parameters into every
`RECORDED_EXPECTATIONS` retrieve format: `?consolidate=true` (and/or `?parameterize=true`) takes
precedence over the config-flag path; with neither present and the flag off, output is byte-for-byte
identical to historical behaviour (non-breaking).

**Retrieve-time recording options.** Three more query parameters shape the retrieved recording; each is
off unless given and none touches the recording or serving path (the stored log entries are never changed).
`postProcessRecordedExpectations` applies them in this order:

| Step | Query parameter | Implementation |
|------|-----------------|----------------|
| 1 | `captureHeaders=a,b` (empty value = none) | `RecordedExpectationPostProcessor.captureHeaders` keeps only the named request headers (case-insensitive) |
| 2 | `repeatsAsScenarios=true` | `RecordedExpectationPostProcessor.sequenceRepeats` turns a request recorded with *different* responses into one `ResponseMode.SWITCH`, `Times.unlimited()` expectation holding every recorded response in order (clamps on the last); requests with one distinct response pass through untouched |
| 3 | existing `consolidate` / dedupe | sequence expectations have no single `httpResponse`, so both engines pass them through |
| 4 | existing `redactSecretsInRecordedExpectations` | redacts headers, cookies and query parameters of each response of a sequence too, and the body fields `fixtureBodyRedactFields` names (none by default) |
| 5 | `extractBodiesLargerThan=<bytes>` | `RecordedBodyFileExtractor` writes each larger `STRING`/`JSON`/`XML`/`BINARY` response body to the `recordedBodyFilesDirectory` configuration property and replaces it with a `FileBody` |

`sequenceRepeats` groups by the full matcher identity: the recorded request with only the fields the
matcher never compares (`remoteAddress`, `localAddress`, `streamId`) removed, every header included, so
recordings that differ in `Host`, `Authorization` or `Accept` stay separate expectations; the first
recording is the sequence's matcher, unchanged. `captureHeaders` (step 1) is how a caller chooses which
headers tell requests apart. Responses are compared without `HarImporter.volatileResponseHeaders()`
(`Date`, `Set-Cookie`, `x-request-id`, ...), so repeats that differ only there are left alone. `SWITCH`
was chosen over a scenario state machine because it needs no shared scenario name and clamps on the last
response, which is WireMock's `repeatsAsScenarios` end state.

Body extraction is a server-side file write, so the directory comes only from configuration (blank =
disabled, and the retrieve is a 400), file names are `sha256(body)` plus an extension chosen from a fixed
content-type table, and each file is written to a temp file in the directory and atomically moved into
place, which replaces a symlink at the target name instead of writing through it. A write failure leaves
that body inline and logs a warning; each run logs one INFO line with the directory and the files and
bytes written. One retrieve references at most 1,000 files and 256 MB, files are never deleted, and the
directory is fixed at startup. Because it writes, a retrieve with `extractBodiesLargerThan` is a mutation
for control-plane authorization and audit, and `HttpState.handle` dispatches it on the scheduler
(`dispatchOffTheEventLoop`, as for OpenAPI loads) so the file I/O never runs on a Netty event loop; other
retrieves keep the in-line path. A run starts no new write once `maxFutureTimeoutInMillis` has elapsed, and
the remaining bodies stay inline. Redaction runs first, so with `redactSecretsInRecordedExpectations` on, the fields `fixtureBodyRedactFields` names are masked in the files too; any other content, and every body when no fields are configured, is written exactly as recorded, so treat the directory as sensitive.

**Promotion (`PUT /mockserver/recordings/promote`).** The server-side equivalent of the MCP
`create_expectations_from_recorded_traffic` tool. It retrieves recorded expectations matching an
optional request-matcher filter (JSON body; empty body = all), **redacts secrets first** (via
`ImportRedaction`, on by default — redacting the raw single-response recordings before consolidation
so responses differing only in a secret collapse and the single-response redactor never flattens a
sequenced list), consolidates/parameterizes them (`?consolidate` / `?parameterize`, both on by
default; `?consolidate=false` promotes verbatim but still upgraded to `Times.unlimited()`), then
**activates** the result via `HttpState.add(...)` and returns it as `201 Created`.

**HAR import.** `PUT /mockserver/import?format=har` already turns a HAR capture into expectations via
`HarImporter` (HAR was previously export-only for the recorded-request path; import has since been
added for HAR/Postman/Pact). `?consolidate=true` / `?parameterize=true` now run the same consolidation
engine over the imported expectations before they are upserted, so a HAR that captured one endpoint
many times collapses into a compact reusable mock set.

**Base64 bodies.** A `content.encoding: "base64"` response body is decoded to bytes and passed to
`DecodedBody.of(bytes, contentType)` (shared with `WireMockImporter`'s `base64Body`). It is a
`StringBody` only when the `Content-Type` is text (or absent) and the bytes decode strictly, and
re-encode identically, in the charset `BodyDecoderEncoder` writes under that header; otherwise it is a
`BinaryBody` with that content type. A text type with no `charset` that defaults to ISO-8859-1 is a
`StringBody` only for ASCII bytes, so UTF-8 is not shown garbled or hidden from field redaction. A
charset that does not write ASCII as ASCII (UTF-16, UTF-32) always gives a `BinaryBody`, so 8-bit bytes
mislabelled that way are searched as they are, not as a garbage decoding. So the bytes served equal the bytes in the HAR, which
`HarImportFidelityTest` checks through a `HarConverter` export and import. HAR 1.2 `postData` has no
`encoding`, so a binary request body exported as base64 is imported as its base64 text.

**Import ids.** HAR and Postman expectations get ids from `ImportIds.fromRequestMatchers`: the format
prefix (`har`, or `postman-<request name>`) plus the first 12 hex digits of a SHA-256 of the redacted
request matcher, with `-2`, `-3`, ... for a request repeated within one file. Re-importing a file, or
a version whose responses changed, upserts the same ids; a different file adds to what is there. (Ids
were positional, `har-0`, so a second file replaced the first.)

**Redaction preserves multi-response lists.** `FixtureRedactor.redactExpectation` now redacts and
preserves a `SEQUENTIAL`/`WEIGHTED`/`SWITCH` `httpResponses` list (with its `responseMode`,
`responseWeights` and `switchAfter`) instead of silently dropping all but the single
`getHttpResponse()` — required because consolidation can emit sequenced responses that later pass
through the config-driven `redactSecretsInRecordedExpectations` step on the retrieve path.

## Persistence System

### Disk Capture for Recorded Requests (NDJSON)

When `persistRecordedRequestsToDisk` is `true`, every recorded exchange — both `FORWARDED_REQUEST` (proxied) and `EXPECTATION_RESPONSE` (mocked) log entries — is appended to an NDJSON file (one compact JSON object per line) by `RecordedRequestsFileSystemPersistence`, wired in as a per-entry hook on the Disruptor consumer thread plus a flush hook the consumer runs at the end of each batch.

```mermaid
sequenceDiagram
    participant CT as Consumer Thread
    participant FP as RecordedRequestsFileSystemPersistence
    participant FS as NDJSON file
    participant EL as Event Log (in-memory)

    CT->>CT: processLogEntry(logEntry)
    Note over CT: 1. disk capture runs FIRST (full bodies)
    CT->>FP: recordedRequestConsumer.accept(logEntry)
    FP->>FP: serialize to compact NDJSON line
    FP->>FS: buffered write(line + "\n")
    Note over CT: 2. optional in-memory truncation
    CT->>CT: truncateBodiesForLog(logEntry) [if maxLoggedBodyBytes > 0]
    Note over CT: 3. add to bounded in-memory log
    CT->>EL: eventLog.add(logEntry)
    Note over CT: 4. at end of batch
    CT->>FP: flush()
    FP->>FS: buffered lines to the OS
```

**Key design points:**

- **Disk-before-truncation ordering.** The disk write runs in `processLogEntry` before `truncateBodiesForLog()`, so the NDJSON archive always receives full-fidelity bodies even when `maxLoggedBodyBytes` clips the in-memory copy.
- **Drain before close.** `HttpState.stop()` closes the NDJSON file only after `mockServerLog.stop()` has drained the event ring (bounded by its 2-second drain timeout), so an exchange still queued for the consumer thread when stop begins is written before the file closes.
- **Append-only, flushed per batch.** The file is opened with `StandardOpenOption.CREATE | APPEND` behind an 8 KB `BufferedOutputStream`. Lines are flushed when the Disruptor consumer reaches the end of a batch (the ring is momentarily drained), when `stop()` closes the file, and before a `?source=disk` import reads it; with synchronous event processing every recorded entry is flushed as it is written. A line of 8 KB or more bypasses the buffer and reaches the OS as it is written; the buffer otherwise spills whenever it fills. So a crash or OOM-kill loses at most the unflushed buffer (under 8 KB of complete lines) plus a line being written, not the whole session. A hard kill can therefore leave a **truncated mid-JSON final line**, and `RecordedTrafficImporter` **skips (and counts) that malformed line rather than aborting**, so `?format=recording&source=disk` recovers every intact exchange.
- **Write path is a side-channel; reload it explicitly.** Live reads (retrieve, verify, dashboard) query the in-memory `CircularConcurrentLinkedDeque` only, so entries evicted from memory under the byte budget are on disk but not visible until the archive is reloaded. **Re-import** the archive with `PUT /mockserver/import?format=recording` — supply the NDJSON in the request body, or add `?source=disk` (or send an empty body) to read the configured `persistedRecordedRequestsPath`. `RecordedTrafficImporter` parses each line and `MockServerEventLog.importRecordedRequestResponse(...)` re-injects each pair as a `FORWARDED_REQUEST` entry, so it becomes retrievable exactly like an in-memory recording. (A reloaded originally-mocked exchange therefore counts as forwarded under verify-by-disposition — an accepted v1 boundary.)
- **Malformed/truncated lines are skipped, not fatal.** A single unparseable line (the classic crash-truncated last line, or any corruption) is skipped and counted. A disk-full episode can leave malformed lines too — a buffer spill or flush that fails part-way writes part of a line — and these are skipped and counted the same way; the skipped count is returned in the `x-mockserver-recorded-requests-skipped` response header and logged at WARN. The importer only fails (`400`) when the body has non-blank lines but **none** parse (i.e. it is not a recorded-traffic archive at all). An empty/whitespace archive imports **0** exchanges (`201`), not an error.
- **Re-import is idempotent.** Re-injected entries carry `LogEntry.skipRecordedRequestPersistence = true`, so `processLogEntry` does not hand them back to the disk consumer — reloading an archive never appends the reloaded exchanges back to the (possibly same) file.
- **Inert when disabled.** When `persistRecordedRequestsToDisk` is `false`, the `RecordedRequestsFileSystemPersistence` instance has all fields `null` and `append()` / `flush()` / `stop()` are no-ops. The hook (`recordedRequestConsumer`) is not set on `MockServerEventLog`. (Re-import via `PUT /mockserver/import?format=recording` still works with an archive supplied in the request body.)
- **Both mocked and forwarded entries.** The hook is guarded by `logEntry.getType() == FORWARDED_REQUEST || logEntry.getType() == EXPECTATION_RESPONSE` in `processLogEntry`, so the archive is a complete record of served traffic (proxied and mocked). Other event types (RECEIVED_REQUEST, NO_MATCH_RESPONSE, etc.) are not written.

**Format.** Each line is a serialized `HttpRequestAndHttpResponse`, written by the compact (non-pretty) writer of the same `ObjectMapperFactory` configuration `HttpRequestAndHttpResponseSerializer` uses, so a line parses to the same JSON that `PUT /mockserver/retrieve?type=REQUEST_RESPONSES` returns for a single entry, and is exactly what `RecordedTrafficImporter` reads back on re-import. The one place compact output can contain a raw newline is a scalar JSON body written verbatim (`JsonBodyDTOSerializer` uses `writeRawValue`); any whitespace run containing a newline is collapsed to a single space in a linear pass, so every exchange stays one line.

**Redaction.** The persisted archive honours `mockserver.redactSecretsInLog` exactly like the in-memory retrieval/export path — `append()` uses the redaction-aware `LogEntry.getRedactedHttpRequest()` / `getRedactedHttpResponse()` accessors, so secrets are masked on disk by default when redaction is on. Re-import re-masks via `ImportRedaction` (on by default) as a defence-in-depth step, consistent with HAR/Postman import. A `FILE` body in the archive is read for that re-mask only up to `maxRequestBodySize` bytes per file and per import; a larger one, or one that is not a regular file, is replaced by the redaction placeholder, with a WARN naming the exchange.

**Recommended combo.** Pair disk capture with `maxEventLogSizeInBytes` to get bounded memory and complete session history on disk:

```
persistRecordedRequestsToDisk=true      # full bodies to disk
maxEventLogSizeInBytes=268435456        # 256 MB in-memory byte budget
maxLoggedBodyBytes=0                    # keep in-memory bodies untruncated (budget evicts instead)
```

The launcher `mockserver-ui/scripts/launch-with-llm-capture.sh` uses exactly this combination by default.

**Throughput trade-off.** With `persistRecordedRequestsToDisk` enabled, every recorded exchange — including each mocked `EXPECTATION_RESPONSE`, of which a single streaming LLM/SSE/gRPC request can emit several — is serialised on the single Disruptor consumer thread, the same thread that retains every log entry, so capture cost is paid in ring-drain rate (and, once the ring fills, in dropped log entries, `mock_server_dropped_log_events{reason="ring_full"}`). The line is serialised compactly straight into a reused byte buffer (no pretty-printing, no regex, no `String`), and the flush — one syscall — is paid once per batch rather than per line; under load a batch holds many entries. The price is the durability window above: up to 8 KB of recent complete lines rather than none. `RecordedRequestsPersistenceBenchmark` (in `mockserver-benchmark`) measures the per-exchange cost.

### File Persistence for Expectations

When `configuration.persistExpectations()` is true, `ExpectationFileSystemPersistence` implements `MockServerMatcherListener` and writes all active expectations to a JSON file whenever they change. It also **reads that document back once, on startup**, when the configured blob store is a cloud one — so cloud persistence is symmetric rather than write-only.

```mermaid
sequenceDiagram
    participant AH as HttpActionHandler
    participant RM as RequestMatchers
    participant FP as ExpectationFileSystemPersistence
    participant FS as File System

    AH->>RM: add/remove expectation
    RM->>FP: updated(matchers, cause)
    Note over FP: Skip if cause is FILE_INITIALISER and path matches persistence path
    FP->>FP: Acquire ReentrantLock + FileLock
    FP->>FS: Write JSON array of active expectations
    FP->>FP: Release locks
```

#### Startup restore (cloud blob stores only)

The constructor calls `reloadPersistedExpectations()` **before** `registerListener(this)`, so the restore cannot trigger a redundant write-back of what it just read.

- **Skipped for `FilesystemBlobStore`.** The filesystem case already reloads through the `initializationJsonPath` mechanism (users point `initializationJsonPath` at `persistedExpectationsPath`); restoring here too would load the same local file twice. Every other `BlobStore` — S3, GCS, Azure — has no local-file reload path, so without this read the persisted document is write-only.
- **Bounded by `blobStoreRestoreTimeoutSeconds` (default 10s).** This constructor runs inside `HttpState`, which the netty `LifeCycle` constructor builds **before any listening port is bound**. An unbounded read against an endpoint that drops packets delays startup for the cloud SDK's entire retry budget — measured at ~120s for AWS SDK v2 defaults (4 attempts x a 30s socket timeout) — long enough to fail readiness probes and Testcontainers wait strategies. The read runs on a daemon thread with a `Future.get(timeout)`; on expiry MockServer logs a WARN and starts with no restored expectations. Setting the property to `0` skips the restore entirely.
- **The restore's `Cause` source is prefixed `blobstore:`.** `Cause` has value equality on `(source, type)` and `RequestMatchers.update(expectations, cause)` *removes* every matcher whose source equals the cause but which is absent from the incoming array. `ExpectationInitializerLoader` runs after the persistence (`HttpState` constructs it later) and calls `update(..., new Cause(initializationJsonPath, FILE_INITIALISER))` unconditionally — including with an empty array when the file is blank. Without the prefix, a user who points `initializationJsonPath` at the same absolute path as `persistedExpectationsPath` would have every restored expectation silently deleted. That combination also logs a WARN under a non-filesystem store, since the initializer reads a local file the bucket never populates.
- **The blob key is the FILE NAME of `persistedExpectationsPath`, never the local path.** `BlobKeys.forPersistedFile` keeps the absolute path only for `FilesystemBlobStore` (which interprets the key as a file path); every other store gets the bare file name. An absolute local path is a poor object-store key: it starts with `/`, so a `blobStoreKeyPrefix` ending in `/` (the documented shape, `blobStoreKeyPrefix="mockserver/"`) composed a `//` object name that MinIO rejects with HTTP 400, "Object name contains unsupported characters", and under that prefix shape every cloud write failed. Under the other prefix shapes the write succeeded — a leading `/` is a legal S3 key byte and `get` composed the same key back — but the object name embedded the writing container's local filesystem layout, so an instance started from a different directory silently restored nothing. **This is a BREAKING relocation for existing data:** the old key always embedded the absolute path and the new one never does, so on upgrade the restore misses under every configuration and the next write orphans the old object (see the upgrade note in `persisting_expectations.html`). Restore therefore requires the same bucket, the same `blobStoreKeyPrefix` and the same `persistedExpectationsPath` *file name* — the containing directory no longer matters, so instances started from different working directories now agree. A key miss logs at INFO with the key and that requirement, rather than passing silently.
- **Prefix and key are joined by `BlobKeys.join`, shared by the S3, GCS and Azure stores.** It drops any leading separator, collapses repeated separators, and inserts exactly one separator between prefix and key, so every prefix shape a user can configure (empty, `mockserver`, `mockserver/`, `/mockserver/`) yields the same valid object name.

### File Watcher

When `configuration.watchInitializationJson()` is true, `ExpectationFileWatcher` monitors the initialization JSON and OpenAPI files for changes:

- Uses `FileWatcher` which polls every 5 seconds using a `ScheduledExecutorService`
- Detects changes by comparing file content hashes (`Arrays.hashCode(Files.readAllBytes(path))`)
- On change, reloads expectations via `ExpectationInitializerLoader`

## Observer Pattern

Two observer interfaces drive real-time updates:

```mermaid
classDiagram
    class MockServerLogListener {
        <<interface>>
        +updated(MockServerEventLog)
    }

    class MockServerMatcherListener {
        <<interface>>
        +updated(RequestMatchers, Cause)
    }

    class DashboardWebSocketHandler {
        +updated(MockServerEventLog)
        +updated(RequestMatchers, Cause)
    }

    class ExpectationFileSystemPersistence {
        +updated(RequestMatchers, Cause)
    }

    MockServerLogListener <|.. DashboardWebSocketHandler
    MockServerMatcherListener <|.. DashboardWebSocketHandler
    MockServerMatcherListener <|.. ExpectationFileSystemPersistence
```

### Notification Flow

- `MockServerEventLogNotifier` (base of `MockServerEventLog`): Notifies `MockServerLogListener` instances when log entries are added
- `MockServerMatcherNotifier` (base of `RequestMatchers`): Notifies `MockServerMatcherListener` instances when expectations change

Notifications are dispatched asynchronously via the `Scheduler` to avoid blocking the Disruptor consumer thread.

#### Coalesced (debounced) asynchronous notifications

`MockServerEventLogNotifier.notifyListeners(notifier, synchronous)` is called on **every** log add
(`processLogEntry`) as well as on stop, reset, and clear. Firing a listener `updated(...)` per add is
expensive: each of the three listeners — `DashboardWebSocketHandler` (WebSocket push),
`MemoryMonitoring` (CSV), and `RecordedExpectationFileSystemPersistence` — does a full retrieve and
re-serialize of state, and the listeners only ever need the *latest* snapshot.

So the **asynchronous** path (`synchronous=false`, the per-add case) is **coalesced**: each call sets a
`dirty` flag and a single scheduled task fires at most one `updated(...)` per **250 ms** debounce window.
A rapid burst of adds therefore collapses into one retrieve+serialize per window instead of one per add.
The task re-arms itself only if more adds arrived while it was running.

```mermaid
flowchart LR
    A["processLogEntry (per add)"] --> B["notifyListeners(false)"]
    B --> C{"dirty flag set\ntask already scheduled?"}
    C -->|"no task"| D["schedule one task\n(+250ms)"]
    C -->|"task pending"| E["just set dirty,\ncoalesce"]
    D --> F["fire ONE updated()\nper window, re-arm if dirty"]
```

The **synchronous** path (`synchronous=true`, used by stop/clear/reset where ordering and a final flush
matter) stays **immediate** and is never debounced. The debounce uses the `Scheduler`'s
`ScheduledExecutorService` (`scheduler.getExecutorService()`). When that is `null` (a synchronous
`Scheduler`, used only by benchmarks and tests), the notifier fires immediately. When it has been shut down,
the notifier drops the notification, because the stop that follows writes and notifies once more
synchronously. Firing it instead would run the listener on the log's consumer thread, which is the caller
here, so a listener that reads the log (the recorded-expectations file) would wait on itself. The WAR
servlets stop the scheduler before `HttpState`, so this case is reached on every stop that still has
entries to process.

**Correctness:** debouncing the listener path cannot affect verification or retrieval. Those operations
drain the disruptor (`drainDisruptor()`) and then query the event log directly via a `RUNNABLE` on the
consumer thread; they never wait on `notifyListeners`. On `stop()`, the log fires a final synchronous
notification (flushing latest state) and then calls `stopNotifications()`, which cancels any pending
coalesced task so it cannot leak past shutdown. `HttpState.stop()` stops `RecordedExpectationFileSystemPersistence`
before the log, so that final notification never reaches it: its `stop()` therefore writes the file once more
itself, synchronously, before unregistering, so a recording made inside the last 250 ms window is written before
the stop returns. `updated()` holds its write lock from the read of the log to the write, so a write from an older
read cannot land after one from a newer read. It checks the stopped flag under that lock, so a coalesced notification
already dispatched, and waiting on the lock while the final write runs, does nothing afterwards rather than rewrite the
file from a log the stop is clearing. The log itself clears its entries last: after the ring drains it shuts down the
`EventLog-Query` pool and waits (up to 2 seconds) for scans still reading its entries, because `clear()` empties each
`LogEntry` they hold.

A `reset()`, or a `clear()` below `INFO` (which removes entries rather than marking them deleted), can run while a
scan, such as this file's write, still reads its snapshot. Neither empties the entries it removes while such a scan
runs. Each snapshot scan counts itself, on the consumer thread, in the current scan generation (`ScanGeneration`).
A removal hands the removed entries to that generation and starts a new one. The generations are chained: each new
one also holds a count for its predecessor. So a generation's entries are emptied only when its own scans and every
older generation have finished, and a second removal during one long scan cannot empty entries that scan holds. With
no scan running they are emptied at once, as before. Nothing waits for this, so a reset or clear takes no longer.

A reader that keeps the `LogEntry` objects after its query returns them, to format its reply, counts itself in the
same generations with `MockServerEventLog.openRead()`, closing the `LogRead` when the reply is built. `HttpState`
opens one around `retrieve` (`type=LOGS`, every `format=LOG_ENTRIES`), `explain`, `explainForwardFailures` and
`/logEntryBody`; the dashboard's live walks (`retrieveLogEntriesInReverseForUI`, `retrieveLogEntryById`) open one
for the walk. `openRead` joins the current generation from the caller's thread with a compare-and-set that refuses
a generation already released, so it never waits and needs no ring event; every query started after it is covered,
because later generations are chained behind the one it joined. Readers that map entries to other objects inside
the scan (verification, `REQUESTS`/`REQUEST_RESPONSES`/`RECORDED_EXPECTATIONS` in the other formats, HAR and the
other exports) need no read: `LogEntry.clear()` drops the entry's references but never changes the requests,
responses or expectations they point to. Nothing changes on the write path.

The cost is retention: while a scan or read is open, every entry removed after it began stays reachable until it
finishes. Removed entries are hidden from every later query and walk at once, but may hold credentials, so this is
bounded. When a removal leaves its generation still held, it schedules a deadline on the `Scheduler`,
`maxFutureTimeoutInMillis` after the removal (cancelled when the generation is released normally). At the deadline
the generation is released whatever is still open: its entries are emptied and its hold on its successor is dropped,
so a successor that nothing else holds is emptied too, while one that a newer scan or read still holds keeps its
entries until that finishes. A stuck reader, or one whose client went away, keeps at most an empty generation. So
entries removed by a reset during a long read stay in memory until that read closes or the deadline passes. A reader still formatting then can see
emptied entries, as before this change. A synchronous (test) `Scheduler` has no executor, so there is no deadline.
A released generation drops its entry list and successor, so a read closed late holds nothing else. Head eviction (a
full log) still empties an entry at once, and `stop()` empties every retained entry after its bounded wait.

Every stop path waits for the requests still being served before `HttpState.stop()`, because an exchange answered
after the final write is never recorded. The Netty `LifeCycle`, the WAR servlets (`MockServerServlet`,
`ProxyServlet`) and `InProcessMockServer.close()` share `org.mockserver.stop.InFlightRequests.drain`, bounded by
`stopDrainMillis`. A servlet counts each `service()` call. `InProcessMockServer` counts each request from before its
closed check until its response future (`ResponseFuture`) completes; the future leaves the count before it runs any
dependent, so a callback on the response that calls `close()` does not wait for its own request. The count reference
doubles as the once-only flag, so the future is no larger than a plain `CompletableFuture`. A servlet container normally waits for running `service()` calls
before `destroy()`, so this drain matters there only when the container's own wait runs out.

## Scheduler

The `Scheduler` manages async task execution with a `ScheduledThreadPoolExecutor`:

| Method | Purpose |
|--------|---------|
| `schedule(Runnable, Delay...)` | Execute after delay |
| `submit(Runnable)` | Execute immediately |
| `submit(HttpForwardActionResult, Runnable)` | Execute when forward result completes |
| `submit(CompletableFuture<BinaryMessage>, Runnable)` | Execute when binary result completes |

Thread names follow the pattern `MockServer-<name><N>`. The pool uses `CallerRunsPolicy` as a backpressure mechanism when saturated.

## Memory Monitoring

`MemoryMonitoring` implements both `MockServerLogListener` and `MockServerMatcherListener` to track JVM memory usage. When `outputMemoryUsageCsv` is enabled, it writes memory statistics to a CSV file every 50 updates. See [Metrics & Monitoring](metrics.md) for full details.

## Control-Plane Audit Log

**TL;DR:** an off-by-default, append-only, bounded, in-memory log of control-plane *mutations* (who/what/when/where/outcome), so MockServer can run as shared infrastructure with accountability. It is **not** data-plane traffic logging and stores **no request headers or bodies** — only redacted, structural metadata.

```mermaid
flowchart LR
    A["Control-plane request\n(PUT /expectation, /clear, ...)"] --> B["controlPlaneRequestAuthenticated()\n(single post-auth choke point)"]
    B -->|authorised| C["recordAudit()\nfail-soft, off by default"]
    C --> D["AuditStore\nbounded ring (newest-first)"]
    D --> E["GET /mockserver/audit\n?limit=<n> (default 200, cap 1000)"]
```

- **Why a separate store.** The audit log is a security/accountability record of *who changed mock state*, with a different lifetime, redaction policy, and retrieval surface from the data-plane event log. It deliberately reuses the proven `DriftStore` shape (a `java.util.concurrent`-locked `ArrayDeque` ring) rather than the Disruptor event log.
- **Fire point.** `HttpState.controlPlaneRequestAuthenticated` is the single choke point every control-plane operation passes through after authentication. It now calls `handler.authenticate(request)` and passes the resulting `AuthenticationResult` into `recordAudit(request, result)` in the success branch, *before* the handler executes (when auth is disabled it synthesises an authenticated-anonymous result). It is wrapped in `try/catch` and swallows all errors (TRACE-logged) so it can never throw into the request path.
- **Off by default.** When `controlPlaneAuditEnabled` is false, `recordAudit` returns immediately and the operation behaves byte-for-byte identically. Reads (GET requests and known read PUTs such as `/retrieve`, `/verify`, `/diff`) are skipped unless `controlPlaneAuditReads` is enabled — by default only mutations (and `reset`) are recorded.
- **Entry schema** (`AuditEntry`, immutable): `epochTimeMs`, `method`, `path` (control-plane path with the **query string dropped**), `operation` (logical name from the path suffix, e.g. `expectation`/`clear`/`reset`/`chaosExperiment`/`loadScenario`), `sourceAddress` (`request.getRemoteAddress()`, `"unknown"` if null), `principal`, `principalSource` (`verified-oidc`/`verified-mtls`/`verified-jwt` when an enriched handler supplied a verified principal, else the best-effort `jwt`/`mtls`/`none`), `outcome` (`AUTHORIZED` for a permitted operation, or `FORBIDDEN` when control-plane authorization — `controlPlaneAuthorizationEnabled` — denied an authenticated principal), `summary` (a fixed description chosen by `HttpState.auditSummary` from the method and operation alone — e.g. `Created or updated expectations`, else `Changed <operation>` / `Read <operation>` / `Deleted <operation>` — never a header, query value, or body).
- **Verified principal preferred; best-effort fallback.** When the configured `AuthenticationHandler` returns an `AuthenticationResult` carrying a verified principal (e.g. `OidcAuthenticationHandler` → `principalSource=verified-oidc`, principal = the signature-verified `sub`), that principal/source is recorded. Otherwise — auth disabled, or a legacy boolean-only handler — audit falls back to the **UNVERIFIED** best-effort extraction: from `Authorization: Bearer <jwt>` the payload segment is base64url-decoded and `sub` is read with **no signature verification** (`principalSource=jwt`); else the mTLS client-certificate subject CN (`principalSource=mtls`); else `anonymous`/`none`. The raw token is never stored, and any parse failure yields `anonymous`/`none`.
- **Redaction (by omission).** Entries carry no headers and no body, and the path has its query string stripped — so there is no credential-bearing free text to scrub. The `summary` is a fixed description chosen from the method and operation alone (`HttpState.auditSummary`), so safety is still by omission rather than active redaction. If a `summary` derived from a header, query value or body is ever added, scrub it through `FixtureRedactor.defaultSensitiveHeaders()` + `REDACTED_PLACEHOLDER` at that point.
- **Reset clears the audit log but keeps its own `reset` entry.** A `PUT /mockserver/reset` records its `reset` audit entry, `reset()` clears the store, and the route then re-adds that entry (handed over from `recordAudit` through a thread-local, as the route runs on the same thread), so the emptied log still shows who reset it and when. It is still an off-by-default, best-effort, in-memory log, not a tamper-evident compliance log: a reset erases every earlier entry. `HttpState.reset()` called directly (tests, the MCP `reset` tool) clears without re-adding.
- **Capacity.** The `AuditStore` singleton reads `controlPlaneAuditMaxEntries` (default 1000) **once at construction** — a fixed-capacity ring, like `DriftStore`. `HttpState.reset()` clears it alongside `DriftStore`.
- **Durable NDJSON file sink (optional).** Because the in-memory ring is bounded and is wiped by the very `reset` it records, an optional durable sink can persist the trail. Set `auditLogFile` to a path and every recorded `AuditEntry` is *also* appended — as one compact JSON object per line (newline-delimited JSON) — by `AuditFileSink`, a **separate writer** that only *observes* the same entry `recordAudit` hands the ring. The ring is unchanged: `AuditFileSink` never reads or mutates it, honouring the `AuditEntry` contract that the in-memory store must never "become a sink". The path is resolved once, on the first entry written (fixed thereafter, like the ring's capacity), and missing parent directories are created; the file is opened append-only (survives restart and `reset`). It flushes per line and is thread-safe. All open/write failures are fail-soft: a single WARN is logged and the sink self-disables — request handling and the in-memory ring are never affected. Rotation is out of scope (append-only growth); use external log rotation. Empty default = off, behaviour unchanged.

**Deferred (not in v1):** tamper-evidence; process-signal control of auditing. (Verified-principal / external-IdP integration shipped in Tier 1.5-A via `OidcAuthenticationHandler` — an OIDC-verified `sub` is recorded with `principalSource=verified-oidc`. Coarse control-plane authorization — Tier 1.5-A Wave 2 — now populates `outcome=FORBIDDEN` for denied operations; FORBIDDEN denials are always recorded when auditing is enabled, even for reads, whereas AUTHORIZED reads honour `controlPlaneAuditReads`.)

## Class Reference

| Class | File | Role |
|-------|------|------|
| `MockServerEventLog` | `mockserver-core/.../log/MockServerEventLog.java` | Central event log with Disruptor ring buffer |
| `AuditStore` | `mockserver-core/.../mock/audit/AuditStore.java` | Bounded, append-only ring of control-plane audit entries (singleton; off by default) |
| `AuditEntry` | `mockserver-core/.../mock/audit/AuditEntry.java` | Immutable, redacted control-plane mutation record (no headers/bodies) |
| `LogEntry` | `mockserver-core/.../log/model/LogEntry.java` | Event data object, implements `EventTranslator` |
| `MockServerLogger` | `mockserver-core/.../logging/MockServerLogger.java` | Logging facade, routes to event log |
| `Scheduler` | `mockserver-core/.../scheduler/Scheduler.java` | Async task execution |
| `CircularConcurrentLinkedDeque` | `mockserver-core/.../collections/CircularConcurrentLinkedDeque.java` | Bounded event store |
| `CircularPriorityQueue` | `mockserver-core/.../collections/CircularPriorityQueue.java` | Priority-sorted expectation store |
| `Verification` | `mockserver-core/.../verify/Verification.java` | Request count verification |
| `VerificationSequence` | `mockserver-core/.../verify/VerificationSequence.java` | Ordered sequence verification |
| `VerificationTimes` | `mockserver-core/.../verify/VerificationTimes.java` | Expected count constraints |
| `HttpResponseMatcher` | `mockserver-core/.../matchers/HttpResponseMatcher.java` | Response matcher for response verification (status, headers, body) |
| `BodyMatcherBuilder` | `mockserver-core/.../matchers/BodyMatcherBuilder.java` | Factory for body matchers, shared by request and response matching |
| `ExpectationFileSystemPersistence` | `mockserver-core/.../persistence/ExpectationFileSystemPersistence.java` | Write expectations to disk |
| `RecordedRequestsFileSystemPersistence` | `mockserver-core/.../persistence/RecordedRequestsFileSystemPersistence.java` | Append-only NDJSON disk capture for recorded exchanges (forwarded + mocked) |
| `RecordedTrafficImporter` | `mockserver-core/.../imports/RecordedTrafficImporter.java` | Parse a persisted NDJSON archive back into `HttpRequestAndHttpResponse` pairs for re-import (`PUT /mockserver/import?format=recording`) |
| `ExpectationFileWatcher` | `mockserver-core/.../persistence/ExpectationFileWatcher.java` | Monitor initialization files |
| `FileWatcher` | `mockserver-core/.../persistence/FileWatcher.java` | Low-level file polling |
| `MockServerEventLogNotifier` | `mockserver-core/.../mock/listeners/MockServerEventLogNotifier.java` | Observer pattern base for log |
| `MockServerMatcherNotifier` | `mockserver-core/.../mock/listeners/MockServerMatcherNotifier.java` | Observer pattern base for matchers |

## LLM Action Types and Event Logging

LLM action types (`LLM_RESPONSE`) participate in the standard expectation matching and event logging pipeline. When an `httpLlmResponse` expectation matches, the handler produces the response and the event is logged as `EXPECTATION_RESPONSE` through the Disruptor ring buffer, exactly like any other response action.

The streaming path for LLM responses delegates to `HttpSseResponseActionHandler`, which emits events through the existing SSE handler infrastructure. SSE events are logged and streamed to the dashboard via the WebSocket observer, enabling real-time visibility of LLM mock responses.

Conversation-aware matchers (`LlmConversationMatcher`) evaluate during the normal matching pipeline in `HttpRequestPropertiesMatcher`. Parse failures on the request body are fail-closed (no match) and logged at DEBUG level. Oversize bodies exceeding `maxLlmConversationBodySize` are also fail-closed and logged at INFO level.

See [LLM Mocking](llm-mocking.md) for the complete architecture.

## Custom Log Event Listener

A programmatic callback can be registered to receive every log event processed by MockServer. This is useful for integrating MockServer logging into custom monitoring, alerting, or debugging systems.

The listener is set via `Configuration.logEventListener(Consumer<LogEntry> listener)` or the convenience method `ClientAndServer.setLogEventListener(Consumer<LogEntry> listener)`.

Implementation details:
- The listener reference is stored as a `volatile Consumer<LogEntry>` on `MockServerLogger`
- It is invoked synchronously on the Disruptor consumer thread (the same thread that processes all log events)
- A slow listener will slow down all log event processing — keep the callback fast
- The listener receives the full `LogEntry` object including type, timestamp, message, and associated HTTP objects
- Setting the listener to `null` removes it
- The listener is wired in `LifeCycle` constructor, which passes the `Configuration.logEventListener()` to `MockServerLogger`

## Traffic Diff

The traffic diff feature provides field-by-field comparison of two `HttpRequest` objects, enabling regression testing by comparing recorded HTTP sessions.

### Components

- **`FieldDiff`** (`org.mockserver.mock.diff.FieldDiff`) -- a data class representing a single field-level difference. Each diff has a `field` name, optional `expectedValue` and `actualValue`, and a `DiffType` (`ADDED`, `REMOVED`, `CHANGED`, `EQUAL`). Extends `ObjectWithReflectiveEqualsHashCodeToString` for standard equals/hashCode/toString support.

- **`TrafficDiffEngine`** (`org.mockserver.mock.diff.TrafficDiffEngine`) -- compares two `HttpRequest` objects and returns `List<FieldDiff>`. Diffed fields include:
  - `method` -- HTTP method comparison
  - `path` -- request path comparison
  - `body` -- body string comparison
  - `header.<key>` -- per-header comparison (case-insensitive keys, multi-value joined with commas)
  - `queryParam.<key>` -- per-query-parameter comparison (case-insensitive keys)
  - `cookie.<key>` -- per-cookie comparison (case-insensitive keys)

### API Endpoint

`PUT /mockserver/diff` accepts a JSON body with `expected` and `actual` fields, each containing a serialized `HttpRequest`. Returns a JSON response with `diffCount`, `identical` (boolean), and a `diffs` array of `FieldDiff` objects.

Example request:
```json
{
  "expected": { "method": "GET", "path": "/api/users" },
  "actual": { "method": "POST", "path": "/api/users" }
}
```

Example response:
```json
{
  "diffCount": 1,
  "identical": false,
  "diffs": [
    { "field": "method", "expectedValue": "GET", "actualValue": "POST", "diffType": "CHANGED" }
  ]
}
```
