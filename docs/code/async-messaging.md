# Async Messaging Module (`mockserver-async`)

## Overview

The `mockserver-async` module provides **AsyncAPI-driven message-broker mocking** for Kafka, MQTT, and AMQP 0.9.1 (RabbitMQ). Given an AsyncAPI 2.x or 3.x specification document, it parses the channels and message definitions, generates schema-validated example payloads, publishes them to a message broker, and can subscribe to channels to record incoming messages for verification.

> **Publish + subscribe on all three brokers:** Kafka, MQTT, and AMQP/RabbitMQ each support both publishing example messages **and** subscribing to record incoming messages for verification.
>
> **Kafka value formats:** JSON (default) and **Avro in the Confluent Schema Registry wire format** (magic byte + schema id + Avro binary), with a registry-backed mode (schemas registered/resolved against a configured Schema Registry URL) and a registry-less mode (fixed schema id + inline schema). Protobuf is deferred.
>
> **MQTT protocol versions:** MQTT 3.1.1 (default) and **MQTT 5** (`mqttProtocolVersion: 5`), the latter adding user-property (header) delivery that v3 cannot carry.

## Architecture

```mermaid
flowchart LR
    A["AsyncAPI Spec\n(JSON / YAML)"] --> B["AsyncApiParser"]
    B --> C["AsyncApiSpec\n(channels + messages)"]
    C --> D["MessageExampleGenerator"]
    D --> E["Example payloads\n(schema-aware)"]
    E --> F["AsyncApiMockOrchestrator"]
    F --> G["MessagePublisher"]
    G --> H["Kafka / MQTT / AMQP broker"]
    H --> I["MessageSubscriber"]
    I --> J["RecordedMessages"]
```

### Control-Plane Integration

```mermaid
flowchart TD
    Client["HTTP Client"] -->|PUT /mockserver/asyncapi| HS["HttpState\n(mockserver-core)"]
    Client -->|GET /mockserver/asyncapi| HS
    Client -->|PUT /mockserver/asyncapi/verify| HS
    HS --> REG["AsyncApiControlPlaneRegistry\n(SPI holder in core)"]
    REG --> IMPL["AsyncApiControlPlaneImpl\n(mockserver-async)"]
    IMPL --> Parser["AsyncApiParser"]
    IMPL --> Pub["Publishers"]
    IMPL --> Sub["Subscribers"]
    IMPL --> Val["Schema Validator"]
```

The control-plane uses an **SPI/registry pattern** (Option A from the design spec): a lightweight `AsyncApiControlPlane` interface and `AsyncApiControlPlaneRegistry` holder live in `mockserver-core`, keeping core free of async module dependencies. The actual implementation (`AsyncApiControlPlaneImpl`) lives in `mockserver-async` and self-registers at server startup via reflection from `MockServer.createServerBootstrap()`. This mirrors the pattern established by `GrpcHealthRegistry`, `WasmStore`, `DriftStore`, and other optional subsystem registries in core.

### Key Classes

| Class | Package | Responsibility |
|-------|---------|----------------|
| `AsyncApiControlPlane` | `o.m.async` (core) | SPI interface for the control-plane |
| `AsyncApiControlPlaneRegistry` | `o.m.async` (core) | Singleton holder; routes HttpState calls to the implementation |
| `AsyncApiControlPlaneImpl` | `o.m.async.controlplane` | Full implementation: load, status, reset, verify, broker lifecycle |
| `AsyncApiParser` | `o.m.async.asyncapi` | Parses AsyncAPI 2.x/3.x JSON or YAML into an `AsyncApiSpec` model |
| `AsyncApiSpec` | `o.m.async.asyncapi` | Immutable model: version, title, list of `AsyncApiChannel` |
| `AsyncApiChannel` | `o.m.async.asyncapi` | A channel name, payload examples, optional JSON Schema, parsed bindings (MQTT qos/retain, Kafka key), and optional multi-message list |
| `AsyncApiMessage` | `o.m.async.asyncapi` | A single message definition: name, payload schema, payload examples, Kafka key binding, correlation ID location |
| `MessageExampleGenerator` | `o.m.async` | Schema-aware example generation (enum, default, const, numeric bounds, string and array lengths, format, pattern hints, local `$ref`s), bounded by the [synthesis limits](#limits); per-channel and per-message |
| `AsyncApiSchemaValidator` | `o.m.async.validation` | Validates payloads against channel JSON Schemas using core's `JsonSchemaValidator` |
| `PublishOptions` | `o.m.async.publish` | Immutable carrier for per-message publish-time options: Kafka key, MQTT qos, MQTT retain, message headers (e.g. correlation ID) |
| `MessagePublisher` | `o.m.async.publish` | Interface: `publish(channel, payload)`, `publish(channel, key, payload, headers)`, `publish(channel, payload, options)`, `flush()`, `close()`. `flush()` blocks until the broker has acknowledged every send and rethrows the first delivery failure — a caller reporting publish success must call it first, since Kafka sends asynchronously |
| `KafkaMessagePublisher` | `o.m.async.publish` | Wraps `KafkaProducer`; supports keys and headers |
| `MqttMessagePublisher` | `o.m.async.publish` | Wraps Paho **v3** `MqttClient`; supports configurable QoS (0/1/2) and binary payloads |
| `Mqtt5MessagePublisher` | `o.m.async.publish` | Wraps Paho **v5** `MqttClient`; QoS/retain/binary as v3 plus MQTT 5 user properties (headers) from `PublishOptions.getHeaders()` |
| `KafkaAvroMessagePublisher` | `o.m.async.publish` | Wraps `KafkaProducer<String,byte[]>`; encodes JSON payloads to Confluent-wire-format Avro (magic byte + schema id + Avro binary); registry-backed or registry-less schema id |
| `AmqpMessagePublisher` | `o.m.async.publish` | Wraps the RabbitMQ `com.rabbitmq.client.Channel`; derives the exchange + routing key from each channel's `AmqpBinding`, declares the exchange/queue idempotently, and emits headers (e.g. correlation IDs) as AMQP message properties |
| `AmqpBinding` | `o.m.async.asyncapi` | Immutable model of the AsyncAPI AMQP channel binding (`is`, exchange name/type/durable, queue name/durable, routing key) |
| `MessageSubscriber` | `o.m.async.subscribe` | Interface: `subscribe(channel)`, `unsubscribe(channel)`, `getRecordedMessages()`, `close()` |
| `MqttTopicFilter` | `o.m.async.subscribe` | MQTT 3.1.1 §4.7 topic-filter matching (`+`, `#`, reserved `$` topics), so wildcard subscriptions are retrievable by the filter they were subscribed with |
| `KafkaMessageSubscriber` | `o.m.async.subscribe` | Wraps `KafkaConsumer` with background poll loop; all consumer access confined to the poll thread via a queued-ops pattern; records messages in bounded stores |
| `KafkaAvroMessageSubscriber` | `o.m.async.subscribe` | Wraps `KafkaConsumer<String,byte[]>`; strips the Confluent wire-format header, resolves the schema (registry by id, or inline), and decodes Avro binary to JSON before recording; falls back to raw string for non-Avro bytes |
| `MqttMessageSubscriber` | `o.m.async.subscribe` | Wraps Paho **v3** `MqttClient` callback; records messages in bounded stores |
| `Mqtt5MessageSubscriber` | `o.m.async.subscribe` | Wraps Paho **v5** `MqttClient` callback; records MQTT 5 user properties as message headers |
| `AmqpMessageSubscriber` | `o.m.async.subscribe` | Consumes from RabbitMQ; resolves the queue from the channel's `AmqpBinding` (queue-based: the named queue; routingKey-based: declares the exchange + a private queue bound on the routing key); records message-property headers |
| `ConfluentWireFormat` | `o.m.async.serde` | Encodes/decodes the Confluent wire-format header (magic byte `0x00` + 4-byte big-endian schema id + payload); codec-agnostic and broker-free |
| `AvroPayloadCodec` | `o.m.async.serde` | Converts payloads between JSON text and Avro binary via Apache Avro `GenericDatum` reader/writer (no code generation, no Confluent serde stack) |
| `SchemaRegistryClient` | `o.m.async.serde` | Minimal Confluent Schema Registry REST client over the JDK `HttpClient`: `getSchemaById(id)` and `register(subject, schema)`, both cached |
| `Mqtt5SecurityOptions` | `o.m.async.security` | Builds an MQTT v5 `MqttConnectionOptions` from `MqttSecurity` (username/password/SSL) — the v5 counterpart of `MqttSecurityOptions` |
| `BoundedMessageStore` | `o.m.async.subscribe` | Thread-safe, bounded FIFO store for `RecordedMessage` instances (default 1000 per channel); evicts oldest when full |
| `RecordedMessage` | `o.m.async.subscribe` | Immutable record: channel, key, payload, headers, timestamp |
| `AsyncApiMockOrchestrator` | `o.m.async` | Publishes examples once (`publishAll()`) or on a schedule (`startPublishing(interval)` / `stop()`) |

## REST Control-Plane

### `PUT /mockserver/asyncapi`

Load an AsyncAPI spec and start mocking. The request body can be either:

1. **Plain spec**: the AsyncAPI document as JSON or YAML
2. **Wrapped body**: `{"spec": <spec>, "brokerConfig": {...}}`

Broker configuration options (`brokerConfig`):

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `kafkaBootstrapServers` | string | null | Kafka bootstrap servers (e.g. `localhost:9092`) |
| `kafkaGroupId` | string | `mockserver-async-consumer` | Consumer group ID for Kafka subscribers |
| `mqttBrokerUrl` | string | null | MQTT broker URL (e.g. `tcp://localhost:1883`) |
| `mqttClientId` | string | `mockserver-mqtt-pub/sub` | MQTT client ID prefix |
| `mqttQos` | int | 1 | MQTT QoS level (0, 1, or 2) |
| `mqttProtocolVersion` | int | 3 | MQTT protocol version: `3` (3.1.1) or `5` (adds user-property/header delivery) |
| `amqpUri` | string | null | AMQP (RabbitMQ) connection URI (e.g. `amqp://guest:guest@localhost:5672/`) |
| `kafkaValueFormat` | string | `json` | Kafka value serialization: `json` or `avro` (Confluent wire format) |
| `kafkaSchemaRegistryUrl` | string | null | Confluent Schema Registry URL (Avro only); when present, schema ids are registered on publish and resolved by id on consume |
| `avroSchema` | string \| object | null | Inline Avro schema (Avro only): the schema used to encode published payloads and to decode consumed payloads in registry-less mode. May be a JSON string or an inline JSON object |
| `avroSchemaId` | int | 1 | Fixed schema id embedded in published messages in registry-less mode (ignored when a registry URL is set) |
| `publishOnLoad` | boolean | true | Publish examples immediately on load |
| `publishIntervalMillis` | long | 0 | Schedule periodic publishing (0 = disabled); any other value must be at least 100 (`MIN_PUBLISH_INTERVAL_MILLIS`), or the load is refused with a `400` |
| `consume` | boolean | false | Enable consumer/subscriber for each channel (Kafka, MQTT, and AMQP) |
| `kafkaSecurity` | object | null | Kafka SASL/SSL security config (see [Broker Security](#broker-security)) |
| `mqttSecurity` | object | null | MQTT username/password (the SSL settings are startup-only; see [Broker Security](#broker-security)) |

**Response** (201 Created):
```json
{
  "loaded": true,
  "specTitle": "My API",
  "specVersion": "2.6.0",
  "channelCount": 2,
  "channels": [{"name": "orders", "hasSchema": true}],
  "publishers": 1,
  "subscribers": 1
}
```

### `GET /mockserver/asyncapi`

Returns current status including loaded spec info, active channels, and recorded messages from subscribers.

**Response** (200 OK):
```json
{
  "loaded": true,
  "specTitle": "My API",
  "specVersion": "2.6.0",
  "channels": [{"name": "orders", "hasSchema": true, "exampleCount": 1}],
  "publishers": 1,
  "subscribers": 1,
  "recordedMessages": [
    {
      "channel": "orders",
      "key": "order-123",
      "payload": "{\"orderId\":42}",
      "headers": {"trace-id": "abc"},
      "timestamp": "2024-01-01T00:00:00Z",
      "schemaValid": true
    }
  ]
}
```

### `PUT /mockserver/asyncapi/verify`

Verify that recorded messages match the given criteria. Mirrors the semantics of `PUT /mockserver/verify` for HTTP requests.

**Request body** (JSON):

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `channel` | string | yes | The channel/topic to check |
| `payloadSubstring` | string | no | Payload must contain this substring |
| `payloadJsonPath` | string | no | Dot-notation JSON path to extract from the payload (e.g. `user.name`) |
| `expectedValue` | string | no | Expected value at the JSON path (used with `payloadJsonPath`) |
| `count` | object | no | Count constraints: `{atLeast, atMost, exactly}`, each a whole number of at least 0. Default: `{atLeast: 1}` |

Any other field is refused with a 400 rather than ignored (`rejectUnknownFields` in `AsyncApiControlPlaneImpl`): an ignored `atMost` at the top level, for example, would leave the check at the default "at least 1". A count field at the top level gets a message saying it belongs under `count`.

**Responses:**

| Status | Meaning |
|--------|---------|
| 202 Accepted | Verification passed |
| 406 Not Acceptable | Verification failed (body contains human-readable failure reason) |
| 400 Bad Request | Malformed request (missing channel, invalid JSON, an unknown field, a count that is not a whole number of at least 0); the body is `{"error": "..."}` |
| 501 Not Implemented | mockserver-async module is not on the classpath; the response body names the artifact, where its version comes from, and the container mount point, so a caller can act on it without leaving the error |

**Example — verify at least 1 message on "orders" with a specific user name:**
```json
{
  "channel": "orders",
  "payloadJsonPath": "user.name",
  "expectedValue": "Alice",
  "count": { "atLeast": 1 }
}
```

**Example — verify exactly 0 messages on a channel (negative assertion):**
```json
{
  "channel": "errors",
  "count": { "exactly": 0 }
}
```

### `PUT /mockserver/asyncapi/http`

Import an AsyncAPI spec as **HTTP mock expectations** instead of loading it into the broker-publishing mock. One `GET` expectation is created per channel, returning that channel's schema-aware example payload (the same payload `MessageExampleGenerator` produces for broker publishing). This lets a consumer poll example messages over plain HTTP with no live Kafka/MQTT/AMQP broker.

It reuses the same `AsyncApiParser` and `MessageExampleGenerator` as the broker path (in `AsyncApiHttpExpectationGenerator`); the generated expectations are serialized with core's `ExpectationSerializer` and returned across the SPI as a JSON array so `HttpState` can deserialize and add them without a compile-time dependency on the parser.

**Request body:** a plain AsyncAPI spec (JSON/YAML), or a wrapper `{"spec": "...", "channelPathPrefix": "/events"}`. Channel names are mapped to URL paths (dots become slashes; collisions get a numeric suffix); `channelPathPrefix` is prepended when supplied.

**Responses:**

| Status | Meaning |
|--------|---------|
| 201 Created | One GET expectation created per channel (body is the upserted expectation array) |
| 400 Bad Request | Missing or unparseable spec, or a spec with no channels |
| 501 Not Implemented | mockserver-async module is not on the classpath; the response body names the artifact, where its version comes from, and the container mount point, so a caller can act on it without leaving the error |

### Reset

All async mocking state (publishers, subscribers, recorded messages) is cleared on `PUT /mockserver/reset`.

Server `stop()` resets the control plane too, and returns within a few seconds even when a broker is slow to close.

```mermaid
sequenceDiagram
    participant Caller as stop() or PUT /mockserver/reset
    participant CP as control plane monitor
    participant Closer as daemon closer thread
    participant Load as a later load()
    Caller->>CP: detach brokers, register the close
    Caller->>Closer: start closing (orchestrators, publishers, subscribers)
    Caller->>Caller: wait up to 5 s
    Caller-->>Caller: still closing, so WARN once from its own thread and return
    Load->>CP: detach the replaced brokers, register their close
    Load->>Closer: wait up to 30 s for every registered close, without the monitor
    Closer-->>Load: closed
    Load->>CP: retake the monitor, no reset meanwhile, so connect the new brokers
```

- `reset()` takes the orchestrators, publishers and subscribers out of the control plane under its monitor, registers their close in a JVM-wide set, and closes them on a daemon thread (`MockServer-AsyncAPI-broker-close`) after releasing the monitor. It waits up to `CLOSE_WAIT` (5 s, the budget the orchestrator and the Kafka subscribers already give their own shutdown, well inside the 30 s after which `stop()` gives up) and then returns. Closes still running finish in the background, and the thread ends when they do.
- When it stops waiting, `reset()` logs one WARN saying the brokers are still closing. A separate short-lived daemon thread writes that line: console logging is synchronous, and closing brokers can log (the orchestrator does, and so can the broker client libraries), so a line written on the caller's thread would make `stop()` wait for a blocked console after all.
- `load()` takes the brokers of the spec it replaces out under the monitor and closes them on a daemon thread too. It then waits, up to `EARLIER_CLOSE_WAIT` (30 s) in all and without holding the monitor, for every registered close on any control plane in the JVM, and connects only once it retakes the monitor and finds nothing loaded and nothing still closing: a restarted server registers a new control plane, and its brokers can reuse the client ids of ones still closing (an MQTT broker disconnects the older session of a client id). A close still running at the deadline is logged once at WARN and the load connects anyway: broker connections are clients and bind nothing an old one still holds, and failing would leave every later load in the JVM failing behind one stuck close. Because the monitor is free while it waits, a `reset()` (so `stop()`), `status` or `verify` meanwhile is not held up; a reset or stop meanwhile cancels the load, which fails rather than connect brokers to a stopped server. A load that fails part-way closes the brokers it had connected the same way, so nothing closes on a caller's thread while it holds the monitor.
- A console that drains slowly therefore no longer holds `load`, `status` or `verify` behind a reset, a reset closes only the brokers it took out, never ones a concurrent `load` has just created, and `reset()` writes nothing else of its own.

`AsyncApiControlPlaneResetConsoleTest` (mockserver-async) guards the monitor and the hand-over; `AsyncApiControlPlaneBoundedCloseTest` (mockserver-async) guards the bound, the daemon thread ending, a load (also on a second control plane, as after a restart) waiting for an earlier close or, once that outlasts its wait, connecting anyway, a reset and a status during a waiting load returning promptly and cancelling it, and a load closing the brokers it replaces without holding the monitor. `StopWithBlockedConsoleIntegrationTest` (mockserver-netty) stops an INFO-level server with no spec loaded and a client still connected while every line reaching the root console blocks its writer (MockServer's own loggers at every `java.util.logging` level), and fails if `stop()` does not finish; `StopWithSlowAsyncApiBrokerCloseIntegrationTest` (mockserver-netty) does the same with a broker whose close logs to that console and then blocks, and checks the notice and that the closer thread ends. The TRACE variant in `StopWithBlockedConsoleIntegrationTest` covers the per-connection wire trace, which logs on the event loops: `stop()` waits for them to terminate at most `LifeCycle.EVENT_LOOP_TERMINATION_WAIT_MILLIS` (5 s), then writes a WARN notice from a short-lived daemon thread straight to the console (the event log has stopped by then) and returns, the listening sockets already closed; each loop ends when its blocked task returns. The test checks the notice once the console drains.

## AsyncAPI Parsing

The parser auto-detects JSON vs YAML (by leading `{` character) and supports:

- **AsyncAPI 2.x**: `channels.<name>.publish|subscribe.message.payload` for schema; `.payload.example` for inline examples; `.message.examples[].payload` for the examples array; **`message.oneOf`** for multi-message channels (each variant becomes a separate `AsyncApiMessage`)
- **AsyncAPI 3.x**: `channels.<name>.messages.<msgName>.payload` for schema; `.examples[].payload` for examples; **all messages** under `channels.<name>.messages` are parsed (not just the first)
- **`$ref` (both versions)**: a local reference (`#/...`, a JSON Pointer with `~0`/`~1` escapes) is resolved wherever a channel, message, `oneOf` variant, payload or correlation ID may be one, following a reference to a reference for up to `MAX_REF_HOPS` (32) hops. A loop, an over-long chain or an unresolvable pointer is logged at WARN and left unresolved, as before. References to other documents are not fetched.
- **Self-contained payload schemas**: when a payload schema refers into the document (`#/components/schemas/Order`, including from nested properties), the parser returns a shallow copy of it with every definition it reaches grafted on at its original path (only under `components`, `channels`, `operations` or `servers`, never over a key the schema already has). The generator and `AsyncApiSchemaValidator` then resolve the same pointers against the payload alone. A payload with no local reference is returned unchanged. Within one parse, each payload node is made self-contained once and each referenced definition is scanned once, so messages that share a payload, or a definition, do not repeat the work; on `load` and in each status response, every example or recorded message is checked in one `AsyncApiSchemaValidator.validateAll` batch, grouped by schema identity: each distinct payload schema is compiled once and dropped when its group is done, so at most one compiled schema is held at a time, and a payload repeated against one schema is checked once. Issues are still reported in message order. In the generator, each distinct `$ref` is resolved once per example and counts its length toward the character limits.

Missing or incomplete structures are tolerated gracefully (channels appear with empty examples).

### Multi-Message Channels

A channel may define multiple message types:

- **AsyncAPI 3.x**: multiple entries under `channels.<name>.messages` (e.g. `userCreated`, `orderPlaced`)
- **AsyncAPI 2.x**: `message.oneOf` array in the operation (e.g. `publish.message.oneOf: [{...}, {...}]`)

When a channel has multiple messages:

1. Each message is parsed into an `AsyncApiMessage` with its own payload schema, examples, and Kafka key binding
2. The channel's `getMessages()` method returns the full list of `AsyncApiMessage` instances
3. The orchestrator publishes **one example per message** (not just one per channel)
4. Per-message `PublishOptions` combine the message's Kafka key with the channel-level MQTT qos/retain
5. Legacy single-message accessors (`getPayloadExamples()`, `getPayloadSchema()`, `getKafkaKey()`) continue to return the **first** message's values for backward compatibility

For single-message channels, `getMessages()` synthesizes a single-element list from the channel's existing fields, so all callers can use the uniform per-message API without conditional logic.

## Example Generation (Schema-Aware)

The `MessageExampleGenerator` follows this precedence per message (a channel uses its first message):

1. First explicit example from the spec. Messages that share one example node, as messages that `$ref` one message do, share one serialised string among the examples built with one `Budget`, so a load holds each explicit example once however many messages use it. Each use after the first counts its length toward `MAX_SPEC_SYNTHESIZED_CHARACTERS`, because each is published every cycle (or returned again by `PUT /mockserver/asyncapi/http`): the characters a spec's examples publish per cycle, or the expectations it returns, are at most that limit plus each distinct explicit example once
2. Schema-aware synthesis from JSON Schema, respecting:
   - `default` values
   - `enum` (uses first value)
   - `const` values
   - local `$ref`s, resolved against the (self-contained) payload schema; a reference back to a schema already being synthesized is left out, so a recursive `children` array comes out empty and a recursive property is omitted
   - `minimum`/`maximum` and `exclusiveMinimum`/`exclusiveMaximum`, in both the draft-04 boolean and the later numeric form; the tightest bound wins, and an integer bound is rounded inwards (`minimum: 1.5` gives `2`)
   - `minLength`/`maxLength` (pads or truncates the string)
   - `minItems`/`maxItems` (pads the array, at most `maxItems`)
   - `format` (generates format-appropriate values: date-time, date, time, email, uuid, uri, ipv4, ipv6)
   - `pattern`: only a heuristic hint, as before (`user@example.com` for a pattern containing `@`, `12345` for a digit pattern, otherwise the usual string), cut or padded to `minLength`/`maxLength`. The generator never runs the pattern, so a hint the pattern rejects is kept and shows up in load-time validation.
3. Fallback: `{}`

Not honoured: `pattern` (beyond the hint), `multipleOf`, `uniqueItems`, `required` names missing from `properties`, `type` arrays, `allOf`/`oneOf`/`anyOf` and tuple `items`. `MessageExampleGeneratorSchemaConformanceTest` checks one schema per honoured keyword, then runs a seeded property test over random combinations of them: every synthesized example must validate against its schema.

### Limits

Synthesis runs on the `PUT /mockserver/asyncapi` and `PUT /mockserver/asyncapi/http` request threads, so a schema must not be able to make it build an unbounded example. All the examples built for one request share a `MessageExampleGenerator.Budget`, so the spec-wide limits below bound the whole spec, not each channel or message. A loaded spec's examples are built once, when it loads, and every publish cycle reuses them: synthesis does not run per cycle. Each limit refuses the request with a `400` whose message names the channel, the JSON path (truncated to 200 characters) and the limit constant. An explicit spec example is never subject to them.

| Limit | Value | Refuses |
|-------|-------|---------|
| `MessageExampleGenerator.MAX_SYNTHESIZED_ARRAY_ITEMS` | 1,000 | a `minItems` above it |
| `MessageExampleGenerator.MAX_SYNTHESIZED_STRING_LENGTH` | 65,536 | a `minLength` above it |
| `MessageExampleGenerator.MAX_SYNTHESIZED_NODES` | 100,000 | an example with more JSON values in all, e.g. from nested arrays or `$ref` fan-out |
| `MessageExampleGenerator.MAX_SYNTHESIZED_CHARACTERS` | 1,000,000 | an example with more characters in strings and property names, counting `default`/`enum`/`const` values each time they are copied |
| `MessageExampleGenerator.MAX_SCHEMA_DEPTH` | 64 | schemas nested deeper, counting each `$ref` followed |
| `MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_NODES` | 1,000,000 | examples for one spec with more JSON values in all |
| `MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS` | 10,000,000 | examples for one spec with more characters in all |
| `AsyncApiParser.MAX_CHANNELS` | 1,000 | a document with more channels |
| `AsyncApiParser.MAX_REF_POINTER_SEGMENTS` | 64 | a document with a local `$ref`, or a `correlationId` location, of more path segments |
| `AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH` | 1,000 characters | a document with a longer `correlationId` location; the location is walked into every message published |
| `AsyncApiParser.MAX_REFERENCED_SCHEMA_SIZE` | 20,000,000 units | a document whose payload schemas need more work to become self-contained. Scanning a referenced definition costs one unit per JSON value plus one per character of each key and string, once per parse; grafting it into a payload costs that size again for each distinct payload, plus one unit per path segment walked or container created. A payload's own nodes are not counted. A unit measures work, not memory: grafted definitions are shared, not copied, so the heap a parse adds is the containers and entries below |
| `AsyncApiParser.MAX_GRAFTED_CONTAINERS` | 100,000 | a document whose payload schemas need more new containers and entries to become self-contained. Each counts: the copy of a payload that refers into the document and each of the copy's entries; each object created on the way to a grafted definition, twice (it and the entry that holds it); and each entry that holds a grafted definition. An entry is about 50 bytes and an object with the entry that holds it about 200, so at the limit grafting adds about 5 to 10 MB to the heap, and never more than about 20 MB |
| `AsyncApiParser.MAX_MESSAGES` | 5,000 | a document with more messages across all channels (each is published every scheduled cycle) |
| `AsyncApiControlPlaneImpl.MIN_PUBLISH_INTERVAL_MILLIS` | 100 | a non-zero `publishIntervalMillis` below it, or a negative one |
| `MqttRecordedTopics.MAX_RECORDED_TOPICS` | 1,000 | nothing: it caps recording instead, see [Consumer/Subscriber Mocking](#consumersubscriber-mocking) |

The parser relies on Jackson's defaults, which `AsyncApiParserBoundsTest` pins: JSON or YAML nested more than 1,000 levels deep is refused (`StreamReadConstraints` maximum nesting depth), and a YAML alias is not expanded (it reaches the model as its anchor name), so a document built from nested aliases stays small.

## Schema Validation

The `AsyncApiSchemaValidator` reuses core's `JsonSchemaValidator` (backed by `com.networknt:json-schema-validator`) to validate:

- **Generated examples** at load time: the example the orchestrator will publish for **every** message of every channel, validated against that message's schema (warnings logged for non-conforming examples). The first message of a channel reports context `generated_example`; a later message of a multi-message channel reports `generated_example:<messageName>`, or `generated_example:message[<index>]` when unnamed. A later message with an explicit example is reported once, as its `first_message_example` issue
- **First spec-provided message example per channel** at load time (see below)
- **Consumed/recorded messages** from broker subscriptions (validation result included in status response)

### First-Message Example Validation (Load-Time)

When an AsyncAPI spec is loaded via `PUT /mockserver/asyncapi`, the control plane validates the **first payload example** of each message in each channel against that message's declared payload schema. This catches malformed spec examples early, before any broker interaction.

- **Scope**: only the first example per message is validated (not all examples).
- **Skip conditions**: messages with no payload schema or no explicit examples are skipped cleanly.
- **Multi-message channels** (v3 multiple messages, v2 `oneOf`): each message's first example is validated independently.
- **Surfacing**: non-conforming examples are surfaced as:
  - A `WARN`-level log line (matching the existing generated-example warning pattern)
  - A `validationIssues` entry in the load response and status response, with context `first_message_example` (or `first_message_example:<messageName>` when the message has a name)
- **No hard failure**: the load succeeds even when examples fail validation, matching the existing convention for generated-example validation.
- **Bounded reports**: spec text is cut where each report string is built, not only when the report is written, so nothing is held once per message at full length:
  - `AsyncApiSchemaValidator.validateAll` cuts each result's errors to `MAX_ERRORS_LENGTH` (4,000) characters, followed by `...(<N> chars)`, as the result is produced. Once one call's results hold `MAX_ERRORS_CHARACTERS` (1,000,000) characters, later results keep only `...(<N> chars)`. Errors repeat schema text (a `const`, `enum`, `pattern` or `required` list) once per failing payload, so this applies to both the load-time checks and the status response's recorded messages. Groups are checked in the order their schemas first appear.
  - The message name in an issue `context` (`first_message_example:<name>`, `generated_example:<name>`) and in the generator's error subject (`message '<name>'`) is cut to `ReportedText.MAX_NAME_LENGTH` (200) when the string is built, so the issue still reports the name's real length. `addValidationIssue` cuts `channel` to 200 and `context` to `ReportedText.MAX_CONTEXT_LENGTH` (300).
  - The retained issues hold at most `AsyncApiControlPlaneImpl.MAX_VALIDATION_ERRORS_CHARACTERS` (1,000,000) characters of channel, context and errors together, beside the `MAX_VALIDATION_ISSUES` (1,000) count cap; the oldest are dropped first.
  - The status response applies the same two error limits to its recorded messages' `schemaErrors`, and cuts each recorded message's `channel` to 200 characters.
  - So the issues add at most about 1,000,000 characters to the load and status responses, and recorded-message errors as much again to the status response, however many messages fail or however long their names are. What still grows with the spec is its list of channels (each name once, in both responses) and, in the status response, the recorded messages' payloads, keys and headers, which are broker content.
- **Bounded logs and publish failures**:
  - The load-time WARN for a non-conforming example cuts the channel and message names and the errors to 100 characters. One load logs at most `AsyncApiControlPlaneImpl.MAX_LOGGED_EXAMPLE_FAILURES` (10) of them, then counts the rest in one line; all of them are in `validationIssues`.
  - The parser warns about an unresolvable `$ref` once per distinct reference, for at most `AsyncApiParser.MAX_LOGGED_REF_WARNINGS` (10) references, then counts the rest in one line, and cuts each reference to `MAX_LOGGED_TEXT_LENGTH` (100) characters. Its binding and correlationId parse warnings cut the error to 100 characters.
  - `MessageExampleGenerator` logs at most `MAX_LOGGED_SERIALISATION_FAILURES` (10) examples that fail to serialize per `Budget` (one load), each error cut to 100 characters, then one line saying the rest are not logged.
  - The publishers and subscribers cut channel, topic, queue, exchange and routing-key names in their log lines and exceptions to 200 characters, and payloads in DEBUG lines to 100.
  - A publish cycle lists and logs at most `ReportedText.MAX_REPORTED_FAILURES` (10) failed publishes by name, each name cut to 200 characters and each broker error to 1,000, and counts the rest (`...; and <N> more`). So `lastPublishFailure` and the `publish_on_load` issue stay small too.
  - The Kafka producer reports a failed delivery once per message from its I/O thread, with the whole topic name in the error text. `DeliveryFailureLog` logs at most `ReportedText.MAX_REPORTED_FAILURES` of them between two flushes, the count line written even when the flush itself fails, the topic cut to 200 characters and the error to `DeliveryFailureLog.MAX_DETAIL_LENGTH` (100), then one line counting the rest. The failure `flush()` throws is cut the same way.
  - The per-channel publish and consume metrics carry the channel name as a label, once per channel, uncut; `Metrics` is in `mockserver-core`.
- **No publish-time impact**: this validation is purely at load time and does not affect publish-time behaviour.
- **Channels Kafka cannot use as topics**: the channel name is the Kafka topic. When a Kafka broker is configured, `AsyncApiControlPlaneImpl.withKafkaTopicChannels` drops every channel whose name `KafkaTopics.problem` rejects, using Kafka's rule (1 to 249 characters of `[a-zA-Z0-9._-]`, not `.` or `..`, then the client's own `Topic.validate`). Each dropped channel gets a `kafka_topic` validation issue naming it and the reason. The Kafka orchestrator and subscriber get only the remaining channels, so publish-on-load, scheduled cycles and consuming never touch a dropped one; AMQP and MQTT still get every channel, and the channel is still loaded and listed. Without this, every send to such a topic fails at publish time, and the load waits on those sends.
- **Channels whose topics collide**: Kafka treats `.` and `_` in topic names as the same character, so a broker cannot hold both `orders.created` and `orders_created`, and a subscriber asked for both stops. `withKafkaTopicChannels` keeps the first channel of each `KafkaTopics.collisionKey` and drops later ones with a `kafka_topic` issue naming the channel kept.
- **Topics the broker cannot use**: when the Kafka broker will be used (`publishOnLoad`, `publishIntervalMillis` or `consume`), `topicsOnBroker` asks it about the remaining topics through `KafkaTopicCheck`, a short-lived consumer, in about `KafkaTopicCheck.MAX_CHECK_TIME` (5 s) in all, plus up to 1 s to close the consumer. `load()` parses the request and runs the check before it takes the control plane's monitor, so `status()`, `verify()`, `reset()` and stop are not held up by a slow or unreachable broker. Only the load's own thread waits, since the load response carries the issues. That thread is not a Netty event loop: `HttpState.handle` dispatches `PUT /mockserver/asyncapi` on the scheduler (`loadsAsyncApiSpec`, beside the OpenAPI spec loads), which writes the response, so other connections served by the loop that received the load are not held up. With a synchronous scheduler, or in a servlet container, the request thread waits instead. Requests pipelined on the same HTTP/1.1 connection after the load are still answered after it, in order. Under the monitor, `splitByBroker` then applies the result and reports the issues in spec order. The check result belongs to the request, not to the control plane, so overlapping loads need no guard: the load whose check finishes last takes the monitor last and wins, which need not be the load that arrived last; a reset or stop during the check is caught by the `resets` counter, read before the check, and cancels the load as it does a load waiting for earlier closes. One `listTopics` call finds the topics that exist; a missing topic that collides with an existing one is reported without asking; each other missing topic gets a `partitionsFor` call, which creates it where the broker creates topics on first use. The `KafkaTopicCheck.Result` keeps two sets apart:
  - `getProblems()`: a collision with a topic on the broker, a name the broker refuses (`InvalidTopicException`) or a topic the principal may not use (`TopicAuthorizationException`). These are dropped from both the publisher and the subscriber, with a "not published to or consumed from" `kafka_topic` issue.
  - `getMissing()`: a topic the broker neither has nor creates. It is dropped only from the orchestrator's spec (`publishOnLoad` and `publishIntervalMillis`), with a "not published to" `kafka_topic` issue, and only when the load publishes. The subscriber still subscribes to it, because an application often creates its own topics after MockServer loads (common on MSK and Confluent Cloud), and the subscriber's `auto.offset.reset=earliest` picks up its messages once it exists.

  Without this, each send to a topic the broker does not have waits the producer's `max.block.ms` (60 s). Only a definite answer drops a topic: when the check times out or fails (broker not reachable yet, unexpected error), the unsettled topics are used as before and one WARN is logged.
- **Kafka client log output**: MockServer's default `java.util.logging` configuration (`MockServerLogger.javaLoggingConfiguration`) sets the Kafka client's loggers (`org.apache.kafka` and the relocated `shaded_package.org.apache.kafka`) to `WARNING`, or `INFO` at MockServer level `DEBUG`/`TRACE`. `StandardOutConsoleHandler` passes their records through `KafkaClientLogLimit`, which cuts each to 1,000 characters and writes at most 20 a minute, then one line saying the rest are counted and, with the next Kafka line after that minute, one line with the count. A user's own `java.util.logging.config.file` replaces all of this.

## Consumer/Subscriber Mocking

MockServer can **subscribe** to Kafka topics, MQTT topics, and AMQP queues/exchanges to record incoming messages, mirroring how HTTP requests are recorded for verification. Subscribers are created when `consume: true` is set in the broker config.

**AMQP subscribe:** the queue to consume from is derived from the channel's `AmqpBinding`, mirroring the publisher's destination resolution: a queue-based channel (or a channel with no binding) consumes the named queue directly; a routingKey-based channel declares the exchange, declares a private (server-named, exclusive, auto-delete) queue, and binds it to the exchange on the routing key. AMQP message-property headers are recorded as the `RecordedMessage` headers.

Recorded messages include:
- Channel/topic name
- Message key (Kafka) or null (MQTT)
- Payload (string)
- Headers (Kafka) or empty map (MQTT)
- Timestamp
- Schema validation result (when a schema is defined)

Recorded messages are stored in a **bounded** `BoundedMessageStore` per channel (default 1000 messages). When the cap is reached, the oldest message is evicted (FIFO). Each store is bounded by message count, not bytes.

An MQTT subscriber also records at most `MqttRecordedTopics.MAX_RECORDED_TOPICS` (1,000) distinct topics, subscribed channels included. A wildcard subscription receives every topic matching its filter, and each new topic would otherwise get its own store and its own `topic` label on the consumed-messages metric. Once the limit is reached, a message on a topic with no store yet is neither recorded nor counted, and one WARN per subscriber names the limit. Subscribed concrete channels already have their stores, so their messages are still recorded.

**MQTT wildcard subscriptions.** A broker delivers each message on a **concrete** topic, so messages are recorded under that topic — but a subscription may have been made with a wildcard **filter**, and verification asks for the filter. `MqttTopicFilter` reconciles the two by matching concrete topics against the filter per MQTT 3.1.1 §4.7 (`+` matches exactly one level; `#` must be the last level and matches that level and everything beneath it, so `sport/#` also matches `sport`; a leading wildcard does not match reserved `$` topics). Both the MQTT 3.1.1 and MQTT 5 subscribers apply it in `getRecordedMessages(channel)`, and the recorded `channel` remains the concrete topic. Without this a wildcard subscription records messages that can never be retrieved and every verification against it silently reports zero matches.

## Message Keys, QoS, and Headers

- **Kafka**: `KafkaMessagePublisher.publish(channel, key, payload, headers)` supports configurable record keys and arbitrary headers
- **MQTT**: `MqttMessagePublisher` supports configurable QoS (0, 1, or 2) and binary payloads via `publishBytes()`
- **Kafka Consumer**: `KafkaMessageSubscriber` records message keys and headers from consumed records

## Kafka Avro / Confluent Schema Registry

Set `kafkaValueFormat: "avro"` to have MockServer publish and consume Kafka messages in the **Confluent Schema Registry wire format** (`[0x00][schemaId:4][Avro binary]`) so real Confluent Avro producers/consumers interoperate with the mock.

```mermaid
flowchart LR
    J["JSON example\n(from spec)"] --> C["AvroPayloadCodec\njsonToAvro"]
    C --> W["ConfluentWireFormat\nencode(schemaId, avro)"]
    W --> K["Kafka topic\n(byte[] value)"]
    K --> D["ConfluentWireFormat\ndecode"]
    D --> R["resolve schema\n(registry by id / inline)"]
    R --> A["AvroPayloadCodec\navroToJson"]
    A --> M["RecordedMessage\n(JSON payload)"]
```

**Design decision — Apache Avro, not the Confluent serde stack.** The Confluent `kafka-avro-serializer`/`kafka-schema-registry-client` artifacts are under the Confluent Community License and pull in a heavy dependency tree. MockServer instead uses **Apache Avro** (Apache 2.0) for the JSON&lt;-&gt;binary codec (`AvroPayloadCodec`), a hand-rolled 5-byte framing (`ConfluentWireFormat`), and a minimal JDK-`HttpClient` Schema Registry REST client (`SchemaRegistryClient`). This keeps licensing clean and dependencies small while remaining byte-compatible with Confluent producers/consumers.

**Two modes:**

| Mode | Trigger | Publish schema id | Consume schema resolution |
|------|---------|-------------------|---------------------------|
| Registry-backed | `kafkaSchemaRegistryUrl` set | schema registered under `<topic>-value`, returned id embedded | fetched by embedded id via `GET /schemas/ids/{id}` (cached) |
| Registry-less | no `kafkaSchemaRegistryUrl` | fixed `avroSchemaId` (default 1) embedded | the inline `avroSchema`, **only for messages carrying `avroSchemaId`** |

Both modes require an `avroSchema` (inline) for the **publish** path (encoding needs a schema) and for **registry-less consume** (decoding without a registry needs the inline schema). Consumed bytes that are not wire-format-framed, or that fail to decode, are recorded as their raw UTF-8 string rather than dropped.

In registry-less mode the inline schema describes exactly one writer schema id, so the embedded id **must** match `avroSchemaId`. Avro binary carries no field names or types — only values in schema order — so decoding a message written with a different schema of the same shape succeeds and yields **silently transposed values**. A message framed with any other id is therefore recorded undecoded (raw UTF-8) with a warning, rather than decoded incorrectly; configure a Schema Registry, or align `avroSchemaId` with the producer, to decode it. Because the recorded payload is JSON, the existing `PUT /mockserver/asyncapi/verify` substring / JSON-path checks work unchanged against Avro messages.

**JSON encoding note:** Avro's JSON representation is stricter than plain JSON for union-typed (nullable/optional) fields, which need the `{"fieldType": value}` form. Flat records of primitive fields — the common case for AsyncAPI example payloads — map straight across.

## MQTT Protocol Version (3.1.1 and 5)

`mqttProtocolVersion` selects the Paho client: `3` (default, `MqttMessagePublisher`/`MqttMessageSubscriber`, Paho `mqttv3`) or `5` (`Mqtt5MessagePublisher`/`Mqtt5MessageSubscriber`, Paho `mqttv5`). QoS, retain, and binary payloads behave identically across versions. The v5 advantage is **user properties**: `PublishOptions.getHeaders()` (e.g. header-location correlation IDs) are delivered as MQTT 5 user properties on publish and recorded as `RecordedMessage` headers on consume — neither of which MQTT 3 can carry. Security (`mqttSecurity` username/password, and the startup-only `asyncMqttSsl*` keystore and truststore) applies to both versions via `MqttSecurityOptions` (v3) / `Mqtt5SecurityOptions` (v5).

> **Paho v5 subscribe caveat:** Paho `mqttv5` 1.2.5's `MqttClient.subscribe(topic, qos, listener)` overload self-recurses (StackOverflow). `Mqtt5MessageSubscriber` deliberately uses the safe 2-arg `subscribe(topic, qos)` together with a `setCallback(...)` message callback, and the live tests observe messages through that subscriber rather than a per-subscription listener.

## AsyncAPI Channel Bindings

The parser extracts publish-time bindings from the AsyncAPI spec and threads them through to the publishers via an immutable `PublishOptions` carrier. The following bindings are supported:

### Supported Bindings

| Binding | AsyncAPI Location | Applies To | Effect |
|---------|-------------------|------------|--------|
| MQTT QoS | `publish.bindings.mqtt.qos` (v2), `channels.<n>.bindings.mqtt.qos` (v3 best-effort) | `MqttMessagePublisher` | Overrides the instance-level QoS for the message |
| MQTT retain | `publish.bindings.mqtt.retain` (v2), `channels.<n>.bindings.mqtt.retain` (v3 best-effort) | `MqttMessagePublisher` | Sets `MqttMessage.setRetained()` |
| Kafka message key | `publish.message.bindings.kafka.key` (v2), `messages.<n>.bindings.kafka.key` (v3) | `KafkaMessagePublisher` | Sets the `ProducerRecord` key |

### AMQP Channel Bindings

For AMQP, the destination is **not** the channel name directly — it is derived from the channel's `bindings.amqp` definition. The parser reads `channels.<name>.bindings.amqp` (channel-level in both v2 and v3) into an `AmqpBinding`, and `AmqpMessagePublisher` resolves it to an (exchange, routing-key) pair:

| `is` value | Exchange | Routing key | Notes |
|------------|----------|-------------|-------|
| `routingKey` (default) | `exchange.name` (or the default exchange `""` when absent) | the binding's `routingKey`, else the channel name | Exchange is declared idempotently using `exchange.type` (default `direct`) and `exchange.durable` (default `true`) before the first publish |
| `queue` | default exchange (`""`) | `queue.name` (or the channel name) | The named queue is declared (durable per `queue.durable`) so the message is not dropped against a fresh broker |

When a channel has **no** `bindings.amqp`, the publisher falls back to the default exchange with the channel name as the routing key — mirroring the topic-name-as-destination convention of the Kafka/MQTT publishers.

**Supported binding fields:** `is`, `exchange.name`, `exchange.type`, `exchange.durable`, `queue.name`, `queue.durable`, and an explicit `routingKey` extension. Correlation-ID/`PublishOptions` headers are emitted as AMQP message properties.

**Unroutable messages.** Declaring an exchange does not bind any queue to it, so an exchange-routed publish can still reach no consumer — and per AMQP 0-9-1 §3.1.3 the broker discards such a message *silently* unless `mandatory` is set. Every publish is therefore sent with `mandatory=true` on a channel in publisher-confirm mode: the publish blocks for the confirm, and a `basic.return` (nothing bound for the routing key) raises an error rather than being reported as a successful publish.

**Publisher confirms are a RabbitMQ extension**, not part of AMQP 0-9-1. A broker that does not implement `confirm.select` answers `540 NOT_IMPLEMENTED`, which is a **channel-level** error — the broker closes the channel, and a closed AMQP channel can never be reopened, only replaced. The publisher therefore records `confirmsEnabled = false` *and* replaces the dead channel from the connection (`replaceClosedChannel()`, clearing `declaredExchanges`/`declaredQueues` since topology does not carry over), then publishes without `mandatory` and without waiting for a confirm. Both the flag and the wait are guarded by `confirmsEnabled`; waiting for a confirm that was never selected would otherwise throw `IllegalStateException("Confirms not selected")` on *every* publish. If the channel cannot be replaced the constructor fails loudly rather than returning a publisher that cannot publish.

> **Verification status:** this fallback is covered by a unit test that models the broker's response (`confirmSelect()` raising, channel reporting closed, replacement obtained from the connection). It is **not** exercised against a real confirm-less broker — there is no non-RabbitMQ AMQP 0-9-1 container in the test suite. Treat RabbitMQ as the supported broker and this path as best-effort degradation.

**Never `waitForConfirmsOrDie`.** In amqp-client 5.x that method calls `close(...)` on the channel for both a nack and a timeout, and an application-initiated close is not auto-recovered by `AutorecoveringChannel`. A single confirm timeout — RabbitMQ stalls confirms indefinitely under a memory or disk alarm — would therefore leave every subsequent publish throwing `AlreadyClosedException` for the lifetime of the mock, defeating the scheduled-cycle recovery described below. `waitForConfirms(timeout)` is used instead and the publish fails on `false` or `TimeoutException` without destroying the channel.

**Failure containment.** Because a publish can now throw, `publishAll()` contains failures **per message** — it records the failure, continues to the remaining channels, flushes, and then throws an aggregate naming every channel that failed. Without that, the first unroutable channel would abort the whole cycle, and since each cycle restarts at channel #1 a 10-channel spec whose first channel has no bound queue would publish nothing at all, on any channel, forever — strictly worse than the silent single-channel drop being fixed. Both callers of `publishAll()` are then guarded in turn. `startPublishing` wraps each cycle so a failure is logged and the schedule survives — `ScheduledExecutorService.scheduleAtFixedRate` cancels the task permanently once an execution throws, and the throwable is buried in a `ScheduledFuture` nobody reads, so an unguarded cycle would stop periodic publishing for good and stay stopped even after the cause cleared. The load-time `publishOnLoad` call is wrapped in `publishOnLoadSurvivingFailure`, which records a `validationIssue` instead of propagating: that call sits inside the `try` whose `catch` takes out and closes every broker, so an escaping exception would tear down every broker's publishers, subscribers and orchestrators and fail `PUT /mockserver/asyncapi` — and since `publishOnLoad` defaults to true, an exchange-routed AMQP channel with no queue yet bound would deadlock at bootstrap (the consumer that binds the queue cannot start until the mock is up).

**Deferred (not applied at publish time):** `exchange.autoDelete`, `exchange.vhost`, `queue.exclusive`, `queue.autoDelete`, `queue.vhost`, and operation/message-level AMQP bindings (`cc`, `bcc`, `deliveryMode`, `replyTo`, `priority`, `timestamp`, `expiration`).

### Kafka Key Extraction

The Kafka key binding (`bindings.kafka.key`) can be:

- A **scalar literal** (string or number) -- used directly
- A **schema with `const`** -- the const value is used
- A **schema with `example`** -- the example value is used
- A **schema with `examples[]`** -- the first example is used
- A **bare schema** (no literal derivable) -- key is null (not applied)

### PublishOptions Threading

The `AsyncApiMockOrchestrator` iterates each channel's messages via `channel.getMessages()`, generates an example for each message, and builds per-message `PublishOptions` combining the message's Kafka key with the channel-level MQTT qos/retain. Each message results in a separate `publisher.publish(channel, payload, options)` call. For single-message channels, this is equivalent to the previous one-publish-per-channel behavior. Publishers that do not override the `publish(channel, payload, options)` method fall back to the default implementation which ignores the options, preserving backward compatibility.

## Correlation IDs

AsyncAPI messages may define a `correlationId` with a `location` runtime expression that specifies where a correlation identifier should be placed in the published message. The orchestrator generates a unique correlation ID (UUID by default) at publish time and injects it at the specified location.

### Supported Location Expressions

| Expression Pattern | Example | Effect |
|-------------------|---------|--------|
| `$message.header#/<headerName>` | `$message.header#/correlationId` | Adds a header `{headerName: id}` to `PublishOptions.headers`; Kafka publishers emit it as a `RecordHeader` |
| `$message.payload#/<jsonPointer>` | `$message.payload#/metadata/id` | Injects the correlation ID into the JSON payload at the given JSON Pointer path (creates intermediate objects if needed) |

Unrecognised location prefixes are skipped with a DEBUG log (never throw).

### Parsing

The parser reads `message.correlationId` from each message definition (v2 single, v2 oneOf variant, v3 per-message). If it is a `$ref` (e.g. `$ref: "#/components/correlationIds/defaultId"`), it is resolved using the same `resolveRef` mechanism used for message references. The `location` string is stored as `AsyncApiMessage.correlationIdLocation`.

### Injection at Publish Time

In `AsyncApiMockOrchestrator.publishAll()`, for each message with a non-null `correlationIdLocation`:

1. A unique correlation ID is generated via an injectable `Supplier<String>` (defaults to `UUID.randomUUID().toString()`; tests can pin it to a fixed value for deterministic assertions).
2. **Header location** (`$message.header#/...`): the header name is extracted from the location suffix, and a `{headerName: correlationId}` entry is added to the `PublishOptions.headers` map. `KafkaMessagePublisher` passes these as Kafka `RecordHeader` values.
3. **Payload location** (`$message.payload#/...`): the JSON Pointer is extracted, the generated example payload is parsed as JSON (Jackson `ObjectMapper`), the value is set at the pointer path (creating intermediate `ObjectNode` containers as needed), and the payload is re-serialized. If the payload is not valid JSON, injection is skipped with a DEBUG log.
4. One correlation ID is generated per message-publish. The injection happens **before** `publisher.publish()` is called.

### MQTT Header Limitation

MQTT does not support message-level headers. When `PublishOptions.headers` is non-empty and the publisher is `MqttMessagePublisher`, a DEBUG log is emitted noting that header-location correlation IDs are not delivered over MQTT. **Payload-location** correlation IDs work with MQTT because they are injected into the payload JSON before publishing.

### Limitations

- **v3 MQTT operation bindings**: In AsyncAPI 3.x, MQTT QoS and retain are properly located in the top-level `operations` section's bindings, not on channels. The parser checks for channel-level `bindings.mqtt` as a best-effort fallback but does **not** navigate v3 operation-to-channel references. Full v3 operation-binding resolution is deferred.
- **Kafka topic-config bindings**: Kafka channel bindings for topic configuration (partitions, replicas, cleanup policy) are intentionally **not** applied at publish time -- they describe topic creation parameters, not message-level settings.

## Broker Security

The `brokerConfig` supports optional security configuration for connecting to enterprise brokers that require SASL authentication and/or TLS. When security is absent or empty, the adapters use plaintext connections (backward compatible).

### Kafka Security (`kafkaSecurity`)

| Field | Kafka Config Key | Description |
|-------|-----------------|-------------|
| `securityProtocol` | `security.protocol` | Protocol: `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT`, `SASL_SSL` (case-insensitive; anything else is a `400`) |
| `saslMechanism` | `sasl.mechanism` | SASL mechanism: `GSSAPI`, `PLAIN`, `SCRAM-SHA-256`, `SCRAM-SHA-512`, `OAUTHBEARER` (anything else is a `400`) |

The SSL settings are startup-only (see [The SSL keystore and truststore are startup-only](#the-ssl-keystore-and-truststore-are-startup-only)):

| Startup property | Kafka Config Key | Description |
|-------|-----------------|-------------|
| `asyncKafkaSslTruststoreLocation` | `ssl.truststore.location` | Path to the SSL truststore file |
| `asyncKafkaSslTruststorePassword` | `ssl.truststore.password` | Password for the SSL truststore |
| `asyncKafkaSslKeystoreLocation` | `ssl.keystore.location` | Path to the SSL keystore file (for mTLS) |
| `asyncKafkaSslKeystorePassword` | `ssl.keystore.password` | Password for the SSL keystore |
| `asyncKafkaSslKeyPassword` | `ssl.key.password` | Password for the private key in the keystore |

Example (the JAAS configuration comes from `mockserver.asyncKafkaSaslJaasConfig`, and the truststore from `mockserver.asyncKafkaSslTruststoreLocation`, both set at startup):
```json
{
  "kafkaBootstrapServers": "broker:9093",
  "kafkaSecurity": {
    "securityProtocol": "SASL_SSL",
    "saslMechanism": "PLAIN"
  }
}
```

#### The JAAS configuration is startup-only

A Kafka `sasl.jaas.config` names the JAAS login module **class** the Kafka client loads, so whoever sets it chooses
code to run in the MockServer JVM (for example `com.sun.security.auth.module.JndiLoginModule`, which performs a
JNDI/LDAP lookup). Control-plane authentication is off by default, so it must not be settable at runtime:

| Route | Behaviour |
|-------|-----------|
| `mockserver.asyncKafkaSaslJaasConfig` (system property, `MOCKSERVER_ASYNC_KAFKA_SASL_JAAS_CONFIG`, property file, `Configuration.asyncKafkaSaslJaasConfig(..)`) | **The only source.** Given to the Kafka client when a request's `securityProtocol` is `SASL_PLAINTEXT` or `SASL_SSL` (which may only use the startup `asyncKafkaBootstrapServers`, see below); never for `PLAINTEXT`/`SSL`. Masked as sensitive (`jaas` is a sensitive-name substring) in `--print-config` and `GET /mockserver/config`. |
| `PUT /mockserver/asyncapi` with `kafkaSecurity.saslJaasConfig` (or any `brokerConfig` field whose name contains `jaas`) | Refused with `400` naming the startup property, and logged at WARN. A JSON `null` counts as absent. |
| `PUT /mockserver/asyncapi` with any other `kafkaSecurity` field | Refused with `400` listing the valid fields, so a class-loading Kafka property (`sasl.login.class`, `sasl.*.callback.handler.class`, `interceptor.classes`, `security.providers`, `config.providers`, serializer/deserializer classes, `ssl.engine.factory.class`, ...) can never be smuggled in. |
| `PUT /mockserver/asyncapi` selecting `SASL_*` with a `kafkaBootstrapServers` that is not the startup `asyncKafkaBootstrapServers` | Refused with `400` before any Kafka client is built, so no credential is sent. Applies whether or not a startup JAAS is set. The two are compared as sets of `host:port` values (trimmed, case-insensitive, any order); omitting `kafkaBootstrapServers` uses the startup value. With no startup bootstrap servers, every `SASL_*` request is refused with a `400` saying one is needed. A `PLAINTEXT` request may still name any bootstrap, and so may an `SSL` request while no `asyncKafkaSsl*` setting is set (see [The SSL keystore and truststore are startup-only](#the-ssl-keystore-and-truststore-are-startup-only)). |
| `PUT /mockserver/configuration` with `asyncKafkaBootstrapServers` | Always startup-only: `applyTo` skips it and `applyConfigurationUpdate` WARNs. It stays settable at startup and through `Configuration.asyncKafkaBootstrapServers(..)`. |
| `PUT /mockserver/configuration` with `asyncKafkaSaslJaasConfig` | Startup-only pattern: `ConfigurationDTO.applyTo` skips it and `HttpState.applyConfigurationUpdate` WARNs whenever a PUT supplies it, whatever the value (not shown), so the warning cannot confirm a guess; `GET /mockserver/configuration` never returns it (`@JsonIgnore`). |

No other Kafka client property that loads a class is reachable from a request: the producer/consumer
serializers, deserializers, auto-offset-reset and auto-commit settings are hard-coded in the publisher and
subscriber classes, and `KafkaSecurityProperties.applySecurity` writes only the keys in the table above plus `sasl.jaas.config`.
If no JAAS configuration is set at startup, the Kafka client falls back to the JVM-wide
`-Djava.security.auth.login.config` file (also startup-only).

The destination binding follows the held-secret rule in [configuration-reference.md](configuration-reference.md).
A request can no longer carry its own JAAS, so every credential a `SASL_*` client can use is held by the server: the
startup JAAS (with `PLAIN`, the password itself) or the JVM's JAAS login configuration. The server cannot reliably tell
whether the JVM holds one (`-Djava.security.auth.login.config`, `login.config.url.N` in `java.security`, a Kerberos
ticket cache), so every `SASL_*` request is bound, and `asyncKafkaBootstrapServers` is always startup-only rather
than only while a JAAS is set.

#### The SSL keystore and truststore are startup-only

A request that could name the keystore or truststore file could make the Kafka client read any keystore-format file
the MockServer process can read, so the five SSL settings come only from the `asyncKafkaSsl*` startup properties:

| Route | Behaviour |
|-------|-----------|
| `mockserver.asyncKafkaSsl*` (system property, `MOCKSERVER_ASYNC_KAFKA_SSL_*`, property file, `Configuration.asyncKafkaSsl*(..)`) | **The only source.** Given to the Kafka client when a request's `securityProtocol` is `SSL` or `SASL_SSL`; never for `PLAINTEXT`/`SASL_PLAINTEXT`. Blank values are left unset. The two location setters (`Configuration` and `ConfigurationProperties`) throw for a file that does not exist, like the other path setters. The three passwords are masked in `--print-config` |
| `PUT /mockserver/asyncapi` with `kafkaSecurity.sslTruststoreLocation`, `sslTruststorePassword`, `sslKeystoreLocation`, `sslKeystorePassword` or `sslKeyPassword` (or any of those names, in any case or dotted form, at the top level of `brokerConfig`) | Refused with `400` naming the startup property and its environment variable (never echoing the value), and logged at WARN. A JSON `null` counts as absent |
| `PUT /mockserver/asyncapi` selecting `SSL` while any `asyncKafkaSsl*` setting is set, with a `kafkaBootstrapServers` that is not the startup `asyncKafkaBootstrapServers` | Refused with `400` before any Kafka client is built, exactly as a `SASL_*` request is (`SASL_SSL` is bound by its SASL rule). With no startup bootstrap servers, such a request is refused with a `400` saying one is needed |
| `PUT /mockserver/configuration` with an `asyncKafkaSsl*` property | Startup-only pattern: `ConfigurationDTO.applyTo` skips it and `HttpState.applyConfigurationUpdate` WARNs (a password whenever it is supplied, whatever its value, and never shown); `GET /mockserver/configuration` returns the two locations, as it returns `privateKeyPath`, but never a password (`@JsonIgnore`) |

The SSL settings are bound to the startup brokers whenever one is set: a request that could choose the broker could
make the server present its startup client certificate (mTLS) to a broker of the caller's choosing, and trust that
broker through the startup truststore, then publish to it or, with `consume: true`, read back what it sends. TLS
client authentication never sends the private key, and the passwords never leave the process, but the client
identity itself is the credential being protected. With no `asyncKafkaSsl*` setting set, an `SSL` request uses only
the JVM's default truststore and may still name any `kafkaBootstrapServers`.

### MQTT Security (`mqttSecurity`)

| Field | Description |
|-------|-------------|
| `username` | MQTT broker username |
| `password` | MQTT broker password |

The SSL settings are startup-only (see [The MQTT SSL keystore and truststore are startup-only](#the-mqtt-ssl-keystore-and-truststore-are-startup-only)).
They are passed to Paho `MqttConnectOptions.setSSLProperties()` (v5: `MqttConnectionOptions`) only when the broker
URL uses `ssl://` or `wss://`:

| Startup property | Paho key | Description |
|-------|-----------------|-------------|
| `asyncMqttSslKeystoreLocation` | `com.ibm.ssl.keyStore` | Path to the client keystore (for mTLS) |
| `asyncMqttSslKeystorePassword` | `com.ibm.ssl.keyStorePassword` | Keystore password |
| `asyncMqttSslKeystoreType` | `com.ibm.ssl.keyStoreType` | Keystore type, e.g. `PKCS12` or `JKS` |
| `asyncMqttSslTruststoreLocation` | `com.ibm.ssl.trustStore` | Path to the truststore |
| `asyncMqttSslTruststorePassword` | `com.ibm.ssl.trustStorePassword` | Truststore password |
| `asyncMqttSslTruststoreType` | `com.ibm.ssl.trustStoreType` | Truststore type |

Example (the truststore comes from `mockserver.asyncMqttSslTruststoreLocation`, and the broker from
`mockserver.asyncMqttBrokerUrl`, both set at startup):
```json
{
  "mqttSecurity": {
    "username": "user",
    "password": "pass"
  }
}
```

#### The MQTT SSL keystore and truststore are startup-only

A request that could name the keystore or truststore file could make the MQTT client read any keystore-format file
the MockServer process can read, and the other Paho `com.ibm.ssl.*` keys could weaken its TLS (an old protocol, a
null cipher suite, a JCA provider or trust manager of the caller's choosing). So no `mqttSecurity.sslProperties`
entry is taken from a request: the allow-list is empty.

| Route | Behaviour |
|-------|-----------|
| `mockserver.asyncMqttSsl*` (system property, `MOCKSERVER_ASYNC_MQTT_SSL_*`, property file, `Configuration.asyncMqttSsl*(..)`) | **The only source** of the six keystore and truststore keys. Given to the MQTT client (v3 and v5) when the broker URL uses `ssl://` or `wss://`; never for `tcp://`/`ws://`. Blank values are left unset. The two location setters (`Configuration` and `ConfigurationProperties`) throw for a file that does not exist, like the other path setters. Both must be file system paths: Paho opens them with `FileInputStream`, so a classpath resource passes the setter's `fileExists` check but fails at connect. The two passwords are masked in `--print-config`; Paho's own JUL trace at `FINE` can log the keystore password XOR-obfuscated (operator-enabled only) |
| `PUT /mockserver/asyncapi` with a `mqttSecurity.sslProperties` entry naming a keystore, truststore, password or type (in any case, dotted or underscored, or with a `javax.net.ssl.` prefix) | Refused with `400` naming the startup property and its environment variable (never echoing the value), and logged at WARN |
| `PUT /mockserver/asyncapi` with `com.ibm.ssl.protocol`, `enabledCipherSuites`, `contextProvider`, `keyStoreProvider`, `trustStoreProvider`, `keyManager` or `trustManager` | Refused with `400` naming the JVM setting the MQTT client uses instead (`jdk.tls.client.protocols`, `jdk.tls.client.cipherSuites`, the `security.provider.N` entries, `ssl.KeyManagerFactory.algorithm`, `ssl.TrustManagerFactory.algorithm`) |
| `PUT /mockserver/asyncapi` with `com.ibm.ssl.clientAuthentication`, any other key, a non-object `sslProperties`, a `com.ibm.ssl.*` key directly in `mqttSecurity`, or `sslProperties` / a `com.ibm.ssl.*` key at the top level of `brokerConfig` | Refused with `400`. `clientAuthentication` is read by Paho only for a TLS server socket, so it never affected the client. A JSON `null` (the whole `sslProperties`, or one entry) counts as absent, and an empty `sslProperties` object is accepted |
| `PUT /mockserver/asyncapi` with an `ssl://` or `wss://` broker URL (anything but `tcp://` and `ws://` counts) while any `asyncMqttSsl*` setting, or the JVM's `javax.net.ssl.keyStore`, is set | The URL must be omitted or match the startup `asyncMqttBrokerUrl` (trimmed and lowercased with `Locale.ROOT`; a non-ASCII request URL is refused, so Unicode case folding such as the Kelvin sign or dotless i cannot make another URL match), otherwise a `400` before any MQTT client is built. The client connects to the startup value, so the request's spelling never reaches Paho. With no startup broker URL, such a request is refused with a `400` saying one is needed |
| `PUT /mockserver/configuration` with an `asyncMqttSsl*` property, or with `asyncMqttBrokerUrl` while `AsyncMqttSsl.isConfigured` (any `asyncMqttSsl*` setting or the JVM keystore) | Startup-only pattern: `ConfigurationDTO.applyTo` skips it and `HttpState.applyConfigurationUpdate` WARNs (a password whenever it is supplied, whatever its value, and never shown); `GET /mockserver/configuration` returns the locations, types and broker URL, but never a password (`@JsonIgnore`) |

The binding follows the same held-secret reasoning as the [Kafka SSL settings](#the-ssl-keystore-and-truststore-are-startup-only):
a request that could choose the broker could make the server present its startup client certificate to a broker of
the caller's choosing, and trust that broker through the startup truststore. Paho falls back to the JVM's
`javax.net.ssl.keyStore` for an `ssl://` or `wss://` broker when no keystore is set, so that system property binds the
broker too. `asyncMqttBrokerUrl` is startup-only only while one of these is set (`AsyncMqttSsl.isConfigured`): every one of them
is itself fixed at startup or is a JVM system property, so the condition cannot change at runtime, unlike the Kafka SASL
case where the JVM's JAAS configuration cannot be detected. With none of them set, `asyncMqttBrokerUrl` stays
changeable at runtime, and an `ssl://` request uses the JVM's default truststore and may still name any broker.

### Implementation

Security configuration is applied through testable utility classes:

- `KafkaSecurityProperties.applySecurity(Properties, KafkaSecurity)` — sets the Kafka config keys on the client properties
- `MqttSecurityOptions.buildConnectOptions(MqttSecurity)` — builds `MqttConnectOptions` with username/password/SSL (returns `null` when empty, preserving the no-arg `connect()` path)

The security objects are parsed from the `brokerConfig` JSON in `AsyncApiControlPlaneImpl.parseBrokerConfig()` and threaded through to the publisher/subscriber constructors.

## Metrics

When the server is started with metrics enabled (`mockserver.metricsEnabled=true`), the async module emits two Prometheus counters labelled by `channel`:

| Metric | Incremented |
|--------|-------------|
| `mock_server_async_messages_published_total{channel}` | Once per message published to a broker (`AsyncApiMockOrchestrator.publishAll()` — both publish-on-load and scheduled publishing) |
| `mock_server_async_messages_consumed_total{channel}` | Once per message recorded from a broker subscription (`KafkaMessageSubscriber` / `MqttMessageSubscriber` record path) |

The module calls the static `Metrics.incrementAsyncMessagePublished(channel)` / `Metrics.incrementAsyncMessageConsumed(channel)` helpers in `mockserver-core`; they are null-safe no-ops when metrics are disabled, so the async hot paths pay nothing when metrics are off. The `optional` Maven scope on `mockserver-core` simply keeps it from being re-exported to downstream consumers of `mockserver-async` — the static import is still a compile-time dependency. The counters move only when a real broker is connected — a broker-less spec load (no `kafkaBootstrapServers`/`mqttBrokerUrl`) leaves them at zero. The dashboard Metrics view charts them on a dedicated "Async message activity" panel, separate from HTTP request activity. See [metrics.md](metrics.md#async-message-counters).

## Build/Docker Wiring

The `mockserver-async` module is wired into the running server:

- **mockserver-netty** declares `mockserver-async` as an optional dependency
- **mockserver-netty-no-dependencies** (the standalone/Docker jar) explicitly includes `mockserver-async` so it's bundled by the shade plugin
- **Registration**: `MockServer.createServerBootstrap()` uses reflection to call `AsyncApiControlPlaneImpl.registerIfAvailable()` at startup, avoiding a hard compile-time dependency
- When the module is absent from the classpath, the `/mockserver/asyncapi` endpoints respond with 501 (Not Implemented).
  All four routes, and the in-process `AsyncApiControlPlaneRegistry` methods, return the single
  `AsyncApiControlPlaneRegistry.NOT_AVAILABLE` text rather than their own copies — the message is the
  whole user experience of an opt-in feature, so it says how to enable the module and must not drift
  between surfaces. The reachable case is a build depending on `mockserver-netty`/`mockserver-core`
  directly (the optional dependency is not pulled in); the shaded jar and the Docker images bundle it already.

## Dependencies

| Dependency | Version | Purpose |
|------------|---------|---------|
| `jackson-databind` | (parent-managed) | JSON parsing and generation |
| `jackson-dataformat-yaml` | (parent-managed) | YAML parsing |
| `kafka-clients` | 3.9.2 | Kafka producer and consumer |
| `org.eclipse.paho.client.mqttv3` | 1.2.5 | MQTT 3.1.1 client (publish and subscribe) |
| `org.eclipse.paho.mqttv5.client` | 1.2.5 | MQTT 5 client (publish and subscribe) |
| `org.apache.avro:avro` | 1.12.0 | Avro JSON&lt;-&gt;binary codec for the Kafka Confluent wire format (Apache 2.0 — avoids the Confluent Community License serde stack) |
| `com.rabbitmq:amqp-client` | 5.28.0 | AMQP 0.9.1 (RabbitMQ) client (publish and subscribe) |
| `mockserver-core` | (optional) | SPI interface, JSON Schema validator, shared utilities |

## Tests

| Test Class | What it covers |
|------------|----------------|
| `AsyncApiParserTest` | AsyncAPI 2.x/3.x parsing (JSON, YAML, refs, edge cases, binding extraction) |
| `MessageExampleGeneratorTest` | Basic example generation (explicit, synthesized, fallback) |
| `MessageExampleGeneratorSchemaAwareTest` | Schema-aware synthesis (enum, default, format, min/max, const, minLength, minItems) |
| `MessageExampleGeneratorSchemaConformanceTest` | One schema per honoured keyword (bounds, lengths, items, the pattern hint fitted to the lengths) and a seeded property test: every synthesized example validates against its schema; a hint the pattern rejects is kept, not replaced by running the pattern |
| `MessageExampleGeneratorLimitsTest` | Each synthesis limit refuses with its name (single keyword, nested arrays, `$ref` fan-out, copied defaults, depth); a keyword past the int range is refused or read as unbounded rather than wrapped; the path in the message is truncated; a schema `pattern` that does not compile still gives the usual hint, from the generator and from `PUT /mockserver/asyncapi/http`; each `$ref` is resolved, and its length charged, once per example; a recursive `$ref` terminates with a conforming example; explicit examples are exempt from the per-example limits |
| `MessageExampleGeneratorSpecBudgetTest` | Examples that are each within the limits but together pass the spec-wide limit are refused by the generator, `PUT /mockserver/asyncapi/http` and `load`; an orchestrator builds each message example once and reuses it every publish cycle |
| `AsyncApiPayloadRefTest` | Payload `$ref` to `components/schemas` (v3, and v2 through a message `$ref`) with nested property references gives a conforming example; a referenced v2 payload's `example` is used; a schema with no references is unchanged |
| `AsyncApiParserBoundsTest` | `$ref` chains, `~0`/`~1` escapes, reference loops and the hop limit; YAML aliases not expanded; deep JSON/YAML nesting refused; channel and message limits; a `$ref` or `correlationId` location of 64 path segments kept, of 65 refused; a `correlationId` location of `MAX_CORRELATION_ID_LOCATION_LENGTH` characters kept, of one more refused; exactly `MAX_GRAFTED_CONTAINERS` grafted containers and entries accepted, one payload more refused, both for deep paths and for one definition that refers to many; 1,050 messages referring to 51 missing `$ref`s give 11 warnings, each under 300 characters |
| `AsyncApiControlPlaneBoundsTest` | Every message's generated example is validated at load, with its context name; a schema too large to synthesize is refused before any broker connects; the `publishIntervalMillis` floor; 1,000 messages sharing an example with 1,000 failing items keep the load response, and 1,000 failing recorded messages keep the status response, under a fixed size, with each error text cut; 1,000 v2 `oneOf` entries sharing a long-named message, and 1,000 messages on a long-named v3 channel, keep both responses under a fixed size; 1,000 recorded messages on a long-named channel show it cut; 1,000 `oneOf` entries with a long name and only a generated example report a cut `generated_example:` context |
| `AsyncApiSharedSchemaCostTest` | 5,000 messages sharing one `$ref` to a large component load within a time bound; 5,000 payloads that each wrap a large component, or one with a long string, are refused naming `MAX_REFERENCED_SCHEMA_SIZE`; the same shape with a small component parses; 5,000 messages with their own examples sharing one 2,500,000-character schema load within a time bound; 5,000 messages that `$ref` one message with a 300,000-character example share one serialised copy of it, as built for publishing and as validated at load; the same shape with a 300,000-character example is refused by `load` and, one message per channel, by `PUT /mockserver/asyncapi/http`, naming `MAX_SPEC_SYNTHESIZED_CHARACTERS` |
| `PublishOptionsTest` | PublishOptions construction, validation, isEmpty, qos range checking |
| `AsyncApiMockOrchestratorTest` | Orchestrator publish/schedule lifecycle, PublishOptions threading (mocked publisher); 1,000 failed publishes on a long-named channel give a short failure message listing the first `MAX_REPORTED_FAILURES` |
| `KafkaMessagePublisherTest` | Basic Kafka publishing (mocked producer) |
| `KafkaMessagePublisherDeliveryFailureTest` | `flush()` drains the producer and reports an async delivery failure to the caller rather than only logging it |
| `KafkaDeliveryFailureLogTest` | Both Kafka publishers log at most 10 failed deliveries per flush, each topic and error cut, then one count line, and count again after each flush (sink-based) |
| `KafkaTopicsTest` | Kafka's topic-name rule: length, characters, `.` and `..` |
| `AsyncApiControlPlaneKafkaTopicTest` | A channel whose name Kafka cannot use as a topic, or that collides with an earlier channel or a topic on the broker, gets a `kafka_topic` issue and is neither published to nor consumed from; a topic the broker neither has nor creates is not published to but is still subscribed to, for consume-only and publish-and-consume loads; a broker check that cannot connect keeps every channel; no check when nothing is published or consumed; `status()`, `verify()` and `reset()` answer within 200 ms while a fake broker holds the check, the load response still lists what it said, and a reset during the check cancels the load |
| `KafkaTopicCheckTest` | `KafkaTopicCheck` against a fake broker: existing and auto-created topics kept, missing topics in `getMissing()`, collisions, refused names and authorization denials in `getProblems()`, list failure, timeout part-way, an unexpected error, and the 5 s overall bound |
| `AsyncApiControlPlaneLiveBrokerIntegrationTest` | Docker-gated live cp-kafka broker, through `load()`: publish-on-load reaches the broker; channels Kafka cannot use as topics are skipped and the rest are published to within the test timeout; of two channels whose topics collide, the later is reported and the first is still published to and consumed from |
| `AsyncApiControlPlaneKafkaNoAutoCreateLiveBrokerIntegrationTest` | Docker-gated live cp-kafka broker with `KAFKA_AUTO_CREATE_TOPICS_ENABLE=false`: the load returns quickly, a missing topic is reported as not published to and a broker collision as neither, the existing topic is published and consumed, and a topic created after the load is consumed from |
| `KafkaClientLogLimitTest` (mockserver-core) | Kafka client console lines: per-minute cap and notice, the count line, cutting a line after its parameters are filled in, relocated logger names, the console handler limiting only Kafka lines, and the Kafka levels in the logging configuration |
| `KafkaMessagePublisherKeyHeadersTest` | Kafka keys, headers, and PublishOptions (key from bindings) (mocked producer) |
| `MqttMessagePublisherTest` | Basic MQTT publishing (mocked client) |
| `MqttMessagePublisherQosTest` | MQTT QoS, binary payloads, and PublishOptions (retain, qos override) (mocked client) |
| `BoundedMessageStoreTest` | Bounded FIFO store: capacity, eviction, snapshot isolation, edge cases |
| `KafkaMessageSubscriberTest` | Kafka subscribing, message recording, bounded eviction, queued-ops pattern (mocked consumer) |
| `MqttMessageSubscriberTest` | MQTT subscribing, message recording, bounded eviction (mocked client) |
| `MqttTopicFilterTest` | MQTT 3.1.1 §4.7 worked examples: `+`/`#` levels, `#` including the parent level, reserved `$` topics, malformed filters |
| `MqttWildcardSubscriptionTest` | Wildcard subscriptions are retrievable by filter for both MQTT 3.1.1 and MQTT 5, and record at most `MAX_RECORDED_TOPICS` distinct topics while subscribed channels keep recording (mocked clients) |
| `AsyncApiSchemaValidatorTest` | Schema validation (required, type, enum, min/max, pattern); `validateAll` compiles each distinct schema once and gives the same results, in order, as one call at a time; 1,000 messages sharing a schema with a 20,000-character `const` keep at most about 1,000,000 characters of errors |
| `AsyncApiFirstMessageExampleValidationTest` | Per-message first-example schema validation at load time: conforming, non-conforming, no-schema, no-example, multi-message, first-only scope, context naming |
| `AsyncApiControlPlaneImplTest` | Control-plane load/status/reset lifecycle (no real broker) |
| `AsyncApiControlPlaneResetConsoleTest` | `reset()` closes brokers outside the monitor (a blocked console does not hold `status()`), and only the brokers it took out |
| `AsyncApiControlPlaneBoundedCloseTest` | `reset()` waits for broker closes only up to its bound, on a daemon thread that ends; a later `load()`, also on a new control plane, waits for those closes without holding the monitor, or connects anyway once they outlast its wait; a reset during that wait returns promptly and cancels the load; replaced brokers close off the monitor |
| `AsyncApiControlPlaneSecurityTest` | Security scheme parsing from `brokerConfig` JSON (kafkaSecurity, mqttSecurity, edge cases) |
| `AsyncApiControlPlaneKafkaStartupOnlyTest` | `saslJaasConfig` and every class-loading Kafka property are refused; mechanism/protocol allow-lists; the startup JAAS reaches the Kafka client properties for `SASL_*` only; every `SASL_*` request, with or without a startup JAAS, must omit `kafkaBootstrapServers` or match the startup value, and needs one set (otherwise a `400`) |
| `AsyncApiControlPlaneKafkaSslStartupOnlyTest` | Each `kafkaSecurity` SSL field is refused naming its startup property and environment variable without echoing the value (also on `load`, before any broker connection), and so are case-variant, dotted and prefixed spellings, a nested object in place of a field, and the same keys at the top level of `brokerConfig`; a JSON `null` is absent; the startup SSL settings reach the Kafka client properties for `SSL`/`SASL_SSL` only; while any startup SSL setting is set (the truststore alone is enough), an `SSL` request must omit `kafkaBootstrapServers` or match the startup value, and needs one set; with none set, an `SSL` request may name any broker |
| `AsyncApiControlPlaneMqttSslStartupOnlyTest` | Every `mqttSecurity.sslProperties` entry is refused: the six keystore and truststore keys name their startup property and environment variable, the TLS-tuning keys name the JVM setting, `clientAuthentication` and unknown keys are refused, none echoing the value, in any spelling, as a nested value, a non-object `sslProperties`, or misplaced in `mqttSecurity` or at the top level (also on `load`, before any broker connection); JSON `null`s are absent; the startup settings reach the v3 and v5 Paho options for `ssl://`/`wss://` only; while one (or the JVM keystore) is set a TLS broker URL must match the startup `asyncMqttBrokerUrl` (a case variant connects to the startup value; dotless-i, dotted-I, Kelvin-sign and long-s variants are refused), and needs one set; `tcp://`/`ws://` may name any broker |
| `AsyncApiControlPlaneVerifyTest` | Message verification: count semantics (atLeast/atMost/exactly), payload substring, JSON path matching, error cases |
| `AsyncApiControlPlaneRegistryTest` | SPI holder delegation (including verify) and not-available responses (in core) |
| `KafkaSecurityPropertiesTest` | `KafkaSecurityProperties.applySecurity()`: all/partial/empty/null security, blank value skipping |
| `KafkaMessagePublisherSecurityTest` | `buildProducerProperties()` with SASL_SSL, null, empty, and partial security |
| `KafkaMessageSubscriberSecurityTest` | `buildConsumerProperties()` with SASL_SSL, SCRAM, null, empty security |
| `MqttSecurityOptionsTest` | `MqttSecurityOptions.buildConnectOptions()`: username/password, SSL properties, null/empty security |
| `AmqpBindingParserTest` | AsyncAPI AMQP `bindings.amqp` parsing (routingKey/queue, exchange/queue fields, defaults, no-binding, explicit routingKey, isolation from Kafka/MQTT) |
| `AmqpMessagePublisherTest` | AMQP destination derivation and publishing via a mocked RabbitMQ `Channel` (no broker): exchange/queue/routing-key resolution, idempotent declare, header properties, close, `mandatory` + publisher confirms, unroutable-return reporting, and the opened connection closed when the channel cannot be recovered |
| `KafkaLiveBrokerIntegrationTest` | Docker-gated (Testcontainers): publish/consume via real Kafka, subscriber recording, orchestrator end-to-end |
| `MqttLiveBrokerIntegrationTest` | Docker-gated (Testcontainers): publish/receive via real Mosquitto, subscriber recording, wildcard subscription recorded on concrete topics and retrieved by filter, orchestrator end-to-end, round-trip |
| `AmqpMessageSubscriberTest` | AMQP subscribe with a mocked RabbitMQ `Channel` (no broker): queue resolution (queue-based, exchange/routing-key, no-binding), `basicConsume` registration, DeliverCallback recording, header extraction, unsubscribe cancel, bounded eviction |
| `Mqtt5MessagePublisherTest` | MQTT 5 publish with a mocked v5 client: QoS/retain, binary payloads, user-property (header) delivery, invalid-QoS guard |
| `Mqtt5MessageSubscriberTest` | MQTT 5 subscribe with a mocked v5 client: recording, user-properties-as-headers, disconnect health, bounded eviction |
| `Mqtt5SecurityOptionsTest` | `Mqtt5SecurityOptions.buildConnectOptions()`: username/password, SSL properties, null/empty security, blank-field skipping |
| `ConfluentWireFormatTest` | Wire-format framing: encode/decode round-trip, magic-byte + big-endian schema id layout, detection, empty payload, error cases |
| `AvroPayloadCodecTest` | Avro JSON&lt;-&gt;binary round-trip, type preservation, distinct encodings, schema-mismatch error |
| `SchemaRegistryClientTest` | Schema Registry REST client with a stubbed `HttpClient`: get-by-id, register, caching, non-200 handling, blank-URL guard |
| `KafkaAvroMessagePublisherTest` | Confluent framing via a mocked producer: registry-less fixed id, registry id, key/headers, missing-schema and schema-mismatch errors |
| `AsyncApiControlPlaneParityConfigTest` | `parseBrokerConfig` of the parity fields: MQTT protocol version, Kafka Avro value format, Schema Registry URL, inline Avro schema (string or object) |
| `AmqpLiveBrokerIntegrationTest` | Docker-gated (Testcontainers): publish **and subscribe/record** against a real RabbitMQ broker — queue-bound channel, exchange + routing-key channel, orchestrator end-to-end from a parsed spec, and an **unbound** exchange asserting an unroutable publish fails rather than silently succeeding (the other exchange tests build their own topology, so they prove the broker routes, not that MockServer notices when it does not) |
| `Mqtt5LiveBrokerIntegrationTest` | Docker-gated (Testcontainers/Mosquitto): MQTT 5 publish/receive, user-property round-trip, subscriber recording, adapter round-trip |
| `KafkaAvroLiveBrokerIntegrationTest` | Docker-gated (Testcontainers/Kafka): registry-less Confluent-framed Avro publish readable by a plain byte[] consumer, end-to-end round-trip through the MockServer Avro publisher/subscriber, and a message written under a different schema id recorded undecoded rather than mis-decoded |
| `KafkaAvroSchemaIdMismatchTest` | Registry-less decode honours the embedded schema id: a same-shape schema under a different id is not decoded into transposed values |

## Configuration Properties (Async Defaults)

The following `ConfigurationProperties` provide server-wide defaults for async messaging. Values set via the request body's `brokerConfig` take precedence over these defaults.

| Property Key | Env Var | Type | Default | Description |
|-------------|---------|------|---------|-------------|
| `mockserver.asyncKafkaBootstrapServers` | `MOCKSERVER_ASYNC_KAFKA_BOOTSTRAP_SERVERS` | String | `""` (none) | Default Kafka bootstrap servers; used when `brokerConfig.kafkaBootstrapServers` is absent. Startup-only; the only brokers a `SASL_*` request may use |
| `mockserver.asyncKafkaSslTruststoreLocation` | `MOCKSERVER_ASYNC_KAFKA_SSL_TRUSTSTORE_LOCATION` | String | `""` (none) | Kafka `ssl.truststore.location` for `SSL`/`SASL_SSL` requests. Startup-only |
| `mockserver.asyncKafkaSslTruststorePassword` | `MOCKSERVER_ASYNC_KAFKA_SSL_TRUSTSTORE_PASSWORD` | String | `""` (none) | Kafka `ssl.truststore.password`. Startup-only, write-only |
| `mockserver.asyncKafkaSslKeystoreLocation` | `MOCKSERVER_ASYNC_KAFKA_SSL_KEYSTORE_LOCATION` | String | `""` (none) | Kafka `ssl.keystore.location` (client certificate for mTLS). Startup-only |
| `mockserver.asyncKafkaSslKeystorePassword` | `MOCKSERVER_ASYNC_KAFKA_SSL_KEYSTORE_PASSWORD` | String | `""` (none) | Kafka `ssl.keystore.password`. Startup-only, write-only |
| `mockserver.asyncKafkaSslKeyPassword` | `MOCKSERVER_ASYNC_KAFKA_SSL_KEY_PASSWORD` | String | `""` (none) | Kafka `ssl.key.password`. Startup-only, write-only |
| `mockserver.asyncMqttBrokerUrl` | `MOCKSERVER_ASYNC_MQTT_BROKER_URL` | String | `""` (none) | Default MQTT broker URL; used when `brokerConfig.mqttBrokerUrl` is absent. While an `asyncMqttSsl*` setting or the JVM keystore is set, startup-only and the only `ssl://`/`wss://` broker a request may use |
| `mockserver.asyncMqttSslKeystoreLocation` | `MOCKSERVER_ASYNC_MQTT_SSL_KEYSTORE_LOCATION` | String | `""` (none) | Paho `com.ibm.ssl.keyStore` (client certificate for mTLS) for `ssl://`/`wss://` brokers. Startup-only |
| `mockserver.asyncMqttSslKeystorePassword` | `MOCKSERVER_ASYNC_MQTT_SSL_KEYSTORE_PASSWORD` | String | `""` (none) | Paho `com.ibm.ssl.keyStorePassword`. Startup-only, write-only |
| `mockserver.asyncMqttSslKeystoreType` | `MOCKSERVER_ASYNC_MQTT_SSL_KEYSTORE_TYPE` | String | `""` (Paho default) | Paho `com.ibm.ssl.keyStoreType`. Startup-only |
| `mockserver.asyncMqttSslTruststoreLocation` | `MOCKSERVER_ASYNC_MQTT_SSL_TRUSTSTORE_LOCATION` | String | `""` (none) | Paho `com.ibm.ssl.trustStore`. Startup-only |
| `mockserver.asyncMqttSslTruststorePassword` | `MOCKSERVER_ASYNC_MQTT_SSL_TRUSTSTORE_PASSWORD` | String | `""` (none) | Paho `com.ibm.ssl.trustStorePassword`. Startup-only, write-only |
| `mockserver.asyncMqttSslTruststoreType` | `MOCKSERVER_ASYNC_MQTT_SSL_TRUSTSTORE_TYPE` | String | `""` (Paho default) | Paho `com.ibm.ssl.trustStoreType`. Startup-only |
| `mockserver.asyncAmqpUri` | `MOCKSERVER_ASYNC_AMQP_URI` | String | `""` (none) | Default AMQP (RabbitMQ) connection URI; used when `brokerConfig.amqpUri` is absent |
| `mockserver.asyncRecordedMessageMaxEntries` | `MOCKSERVER_ASYNC_RECORDED_MESSAGE_MAX_ENTRIES` | int | `1000` | Maximum recorded messages per channel in subscriber stores |

These properties follow the standard four-form pattern (system property, environment variable, property file, `Configuration` instance setter) used by all other MockServer configuration properties.

## Java Client Helpers

`MockServerClient` provides fluent helpers for the asyncapi control-plane:

| Method | HTTP Call | Return / Throw |
|--------|-----------|---------------|
| `loadAsyncApi(String specOrWrappedJson)` | `PUT /mockserver/asyncapi` | JSON response string (spec info) |
| `asyncApiStatus()` | `GET /mockserver/asyncapi` | JSON status string |
| `verifyAsyncMessage(String verificationJson)` | `PUT /mockserver/asyncapi/verify` | Returns `this` on 202; throws `AssertionError` on 406 with the failure description |

Example usage:
```java
MockServerClient client = new MockServerClient("localhost", 1080);
client.loadAsyncApi("{\"spec\":{...}, \"brokerConfig\":{\"kafkaBootstrapServers\":\"localhost:9092\"}}");
String status = client.asyncApiStatus();
client.verifyAsyncMessage("{\"channel\":\"orders\",\"count\":{\"atLeast\":1}}");
```

## Deferred (Honest List)

The following items are **not yet implemented**:

- **Advanced AsyncAPI bindings (remaining)**: Kafka topic-config bindings (partitions, replicas) and v3 operation-level MQTT binding navigation are not yet implemented. MQTT qos/retain, Kafka message key, and AMQP exchange/queue/routing-key bindings are supported (see [AsyncAPI Channel Bindings](#asyncapi-channel-bindings))
- **Kafka Protobuf value format**: the Confluent wire-format framing ([`ConfluentWireFormat`](#kafka-avro--confluent-schema-registry)) is codec-agnostic, but only the **Avro** codec is wired up. Protobuf (which needs a `.proto`/descriptor to build `DynamicMessage`) is deferred. Avro (registry-backed and registry-less) is fully supported for publish and subscribe/verify
- **AMQP binding edge cases**: operation/message-level AMQP bindings (`cc`, `deliveryMode`, etc.) and queue/exchange lifecycle hints (`autoDelete`, `exclusive`, `vhost`) are deferred (see [AMQP Channel Bindings](#amqp-channel-bindings)). AMQP publish **and** subscribe/verify are both supported
- **Schema Registry authentication (basic auth / API keys)**: not yet supported — registry-backed mode works against unauthenticated registries only
- **Cross-protocol correlation linking (F15)**: correlating messages across protocols (e.g. HTTP request to Kafka response) is out of scope; each message's correlation ID is self-contained
