# Domain Model, Matchers & Serialization

## Domain Model Hierarchy

All domain objects descend from a common base providing reflection-based equality, JSON serialization, and a NOT operator:

```mermaid
classDiagram
    class ObjectWithReflectiveEqualsHashCodeToString {
        <<base>>
    }
    class ObjectWithJsonToString {
        +toString(): JSON
    }
    class Not {
        +not: Boolean
    }

    ObjectWithReflectiveEqualsHashCodeToString <|-- ObjectWithJsonToString
    ObjectWithJsonToString <|-- Not

    class RequestDefinition {
        <<abstract>>
        +logCorrelationId: String
    }
    class HttpRequest {
        +method: NottableString
        +path: NottableString
        +pathParameters: Parameters
        +queryStringParameters: Parameters
        +body: Body
        +headers: Headers
        +cookies: Cookies
        +keepAlive: Boolean
        +secure: Boolean
        +protocol: Protocol
        +socketAddress: SocketAddress
        +clientCertificateChain: List~X509Certificate~
        +clientCertificate: ClientCertificate
        +jwt: Jwt
        +clientIp: NottableString
    }
    class OpenAPIDefinition {
        +specUrlOrPayload: String
        +operationId: String
    }
    class BinaryRequestDefinition {
        +binaryData: byte[]
    }
    class DnsRequestDefinition {
        +dnsName: String
        +dnsType: DnsRecordType
        +dnsClass: DnsRecordClass
    }
    class ConditionalRequestDefinition {
        +if: RequestDefinition
        +then: RequestDefinition
        +else: RequestDefinition
    }
    class AnyOfRequestDefinition {
        +anyOf: List~RequestDefinition~
    }
    Not <|-- RequestDefinition
    RequestDefinition <|-- HttpRequest
    RequestDefinition <|-- OpenAPIDefinition
    RequestDefinition <|-- BinaryRequestDefinition
    RequestDefinition <|-- DnsRequestDefinition
    RequestDefinition <|-- ConditionalRequestDefinition
    RequestDefinition <|-- AnyOfRequestDefinition
```

`BinaryRequestDefinition` matches raw binary connections by byte content. `DnsRequestDefinition` matches DNS queries by name, record type, and record class.

`ConditionalRequestDefinition` (if/then/else) and `AnyOfRequestDefinition` (logical OR) compose other request
definitions. Both serialise as an `httpRequest` holding their own keys (`if`/`then`/`else`, or an `anyOf` array), and
`RequestDefinitionDTODeserializer` dispatches on those keys before any other shape. Their branches are limited to
`HttpRequest`, `OpenAPIDefinition`, a conditional or an anyOf (`AnyOfRequestDefinitionDTO.branchDTO`, shared by both
DTOs), matching the `anyOfBranch` and `conditionalBranch` JSON schema definitions; `anyOf` needs at least one branch.

- **Matching.** `AnyOfRequestMatcher` compiles each branch once to its own matcher via `MatcherBuilder`, in the same
  plane (data-plane branches through a throwaway `Expectation`, as `ConditionalRequestMatcher` does), into an array
  published through one `volatile` holder. A match walks the array with an indexed loop, passing the caller's
  `MatchDifference` through, and stops at the first branch that matches, so the composition allocates nothing beyond
  what its branches allocate (`AnyOfRequestMatcherCostTest`, in the `allocation-tests-without-c2` execution). `not`
  inverts the result. As with conditional branches, each data-plane branch writes its own `EXPECTATION_NOT_MATCHED`
  entry at INFO, under the shared `maxLoggedMatchFailures` budget.
- **Diagnostics.** Only a context that is both detailed and log-suppressed (`MatchDifference.isDiagnosticOnly()`: the
  explain, closest-match and debug-mismatch re-evaluations; the serving scan never creates one) evaluates every branch
  in its own context and keeps the closest branch's differences rather than the union. `RequestMatchExplainer`
  then adds an `anyOf` object (`closestBranch`, 0-based, and each branch's differing fields) to the per-expectation
  node of `explain`, `explainUnmatched` and `debugMismatch`. The 404 closest-match INFO line is ranked on the serving
  scan, where an anyOf's branches share one context, so an anyOf counts the union of its branches' differing fields
  and can lose to a plain expectation that its closest branch beats; it is ranked that way to keep the
  per-branch comparison off the serving path. The explain endpoints rank by the closest branch.
- **Filters.** An HTTP-shaped filter cannot describe an anyOf (or a conditional), so retrieving active expectations
  with one always lists an anyOf expectation, and clearing with one never removes it; clear it by id.
- **Indexing.** `CandidateIndex` buckets only `HttpRequestPropertiesMatcher`, so an anyOf (like a conditional) goes to
  the fallthrough and is evaluated for every request in global priority order; expectations without one are indexed
  exactly as before. The closest-match memo reuses only exact-class `HttpRequestPropertiesMatcher` non-matches, so it
  re-evaluates an anyOf. `BinaryExpectationIndex` treats an anyOf as able to match any binary message, since a negated
  one does.
- **Clients.** Python, Ruby and PHP model it as its own class (`AnyOfRequestDefinition`, PHP `HttpRequest::anyOf`); Go
  and .NET as an `AnyOf` list on `HttpRequest`; Rust in `HttpRequest.extra` (`HttpRequest::any_of`,
  `any_of_value`), so no public field changed; Node types it in `mockServer.d.ts`.

`HttpRequest` carries two distinct client-certificate fields that must not be confused:

- **`clientCertificateChain`** (`List<X509Certificate>`) is the **actual** mTLS chain a request was
  received with, captured from the TLS/QUIC handshake (see [tls-and-security.md](tls-and-security.md)).
  It is populated on incoming requests and serialized on recorded requests; it is *not* a matcher.
- **`clientCertificate`** (`ClientCertificate`) is the **expectation matching criteria** for that chain.
  `ClientCertificateMatcher` (`org.mockserver.matchers`) matches it against the **leaf certificate**
  (index `0` — the client's own certificate, per RFC 5246 / RFC 8446) of the request's
  `clientCertificateChain`:

  | Criterion | Nottable | Matched against (leaf certificate) |
  |-----------|----------|-------------------------------------|
  | `subject` | yes | Common Name, full subject Distinguished Name, or any Subject Alternative Name (DNS / IP / email / URI) — a match against any is a match |
  | `issuer` | yes | issuer Common Name or full issuer Distinguished Name |
  | `fingerprintSha256` | yes | SHA-256 fingerprint of the leaf's DER encoding; colons/whitespace stripped and compared case-insensitively so `AB:CD:...` == `abcd...` |

  Each criterion is a `NottableString` (regex / `!` negation / optional). A blank criterion (no
  `clientCertificate`, or every field blank) matches every request. A non-blank criterion never matches a
  request that presents no certificate chain. Mismatches are reported through `MatchDifference` under the
  `clientCertificate` field so `explainUnmatched`, `explain` and `debugMismatch` explain them. This is **matching only**
  and does not change mTLS authentication (`MTLSAuthenticationHandler`).

`HttpRequest` also carries a **`jwt`** (`Jwt`) matcher — expectation criteria for a JSON Web Token
carried in a request header:

- **`jwt`** (`Jwt`, `org.mockserver.model`) matches a request by the claims inside a JWT read from a
  header (default `authorization`, `Bearer ` prefix). `JwtMatcher` (`org.mockserver.matchers`) reads the
  header named by `Jwt.header`, strips the `Jwt.scheme` prefix (case-insensitive), base64url + JSON
  decodes the token's `header.payload` segments, and matches:

  | Criterion | Type | Matched against |
  |-----------|------|-----------------|
  | `claims` | `Map<String, NottableString>` | each entry asserts a payload claim's value (exact / regex / `!` negation); an array claim matches if any element matches; an absent claim never matches a positive criterion but matches a negated one vacuously (same De Morgan semantics for `issuer` / `audience` / `algorithm`) |
  | `issuer` | `NottableString` | convenience for the `iss` claim |
  | `audience` | `NottableString` | convenience for the `aud` claim (string or array) |
  | `algorithm` | `NottableString` | convenience for the JOSE header `alg` field |
  | `header` | `String` | request header the token is read from (default `authorization`) |
  | `scheme` | `String` | prefix stripped before decoding (default `Bearer`; blank ⇒ raw token) |

  **No signature verification is performed** — this is request matching for test routing, not
  authentication (the control-plane JWT auth stack under `authentication/` is a separate concern and is
  untouched). A malformed or absent token never matches a non-blank criterion and never surfaces an
  exception. A blank `Jwt` matches every request. Mismatches are reported through `MatchDifference` under
  the `jwt` field; the diagnostic message can include decoded JWT payload claim values (`found:…`), which
  is consistent with the token-bearing `Authorization` header already appearing in request logs — the JWT
  is not treated as a secret by this matcher. Wired through `HttpRequest.jwt` → `HttpRequestDTO`/`RequestDefinitionDTODeserializer`
  → `JwtSerializer`/`JwtDeserializer` (registered in `ObjectMapperFactory`) and the `jwt` block of the
  `httpRequest` JSON schema.

`HttpRequest` also carries a **`clientIp`** (`NottableString`) matcher: an IP address or CIDR range, IPv4 or
IPv6, optionally `!`-negated, matched against the request's client address.

- **Compiled once.** `ClientIpMatcher.compile` (`org.mockserver.matchers`) parses the value into masked network
  bytes plus a prefix length when the expectation is applied, and `HttpRequest.withClientIp` runs the same parse
  to reject a host name or malformed range up front. Matching only compares bytes: no text parsing, no DNS.
- **Where the address comes from.** `HttpRequest.remoteAddress` is one slot holding either the text (a `String`)
  or an `HttpRequest.RemoteAddress` (the text plus the peer's `InetAddress`, with IP bytes derived and memoised on
  the first comparison), so `HttpRequest` gains no field. `FullHttpRequestToMockServerHttpRequest` sets the cached
  text, exactly as before, until `ClientIpMatcher.isInUse()` (a JVM-wide latch set the first time a `clientIp` is
  compiled for matching, never cleared); from then on it builds one holder per connection. So requests allocate
  nothing new until some expectation or filter uses `clientIp`; the only standing cost is 8 B on each connection's
  mapper (64 B to 72 B: the cached holder and the test seam for the latch). Retention per connection is listed in
  [memory-management.md](memory-management.md#httprequest-35-5-kb-typical). The address is
  `SocketAddresses.clientAddress` (the TCP peer, a PROXY protocol header's source, or on a CONNECT/SOCKS tunnel's
  relay loopback the tunnel client's address, in both the normal decoder and `EarlyMatchingHandler`); never
  `X-Forwarded-For`. When transparent proxying is on, the PROXY header is accepted from any client unless
  `proxyProtocolTrustedSources` is set, so `clientIp` is not access control. A request without a holder (mapped before the
  latch, deserialised, or from the servlet) parses its `remoteAddress` text once, with `NetUtil` (no lookup), and
  keeps the result. HTTP/3 requests carry no address, so never match.
- **Cost when unused.** `HttpRequestPropertiesMatcher.Compiled.clientIpMatcher` is null unless the expectation
  declares a `clientIp`, so every other expectation pays one null test. It is not indexed by `CandidateIndex`
  and does not mark a mismatch as decided by method or path, so the closest-match memo never reuses it.
- **Semantics.** IPv4-mapped IPv6 addresses (`::ffff:a.b.c.d`) are treated as IPv4; an IPv4 client checked
  against an IPv6 range is compared as its mapped form. An unknown client address never matches, even negated.
  Mismatches are reported under the `clientIp` `MatchDifference` field.

### Action Types

```mermaid
classDiagram
    class Action~T~ {
        <<abstract>>
        +type: Type
        +delay: Delay
        +expectationId: String
    }
    class Delay {
        +timeUnit: TimeUnit
        +value: long
        +distribution: DelayDistribution
    }
    class DelayDistribution {
        +type: UNIFORM/LOG_NORMAL/GAUSSIAN
        +min/max: Long
        +median/p99: Long
        +mean/stdDev: Long
    }
    Delay --> DelayDistribution : optional
    class HttpResponse {
        +statusCode: Integer
        +reasonPhrase: String
        +body: Body
        +headers: Headers
        +cookies: Cookies
        +connectionOptions: ConnectionOptions
        +recoverAfter: RecoverAfter
        +timing: Timing
    }
    class RecoverAfter {
        +failTimes: Integer
        +failResponse: HttpResponse
        +idempotencyHeader: String
    }
    HttpResponse --> RecoverAfter : optional
    class HttpForward {
        +host: String
        +port: Integer
        +scheme: Scheme
    }
    class HttpTemplate {
        +template: String
        +templateType: TemplateType
        +parameters: Map
        +actionType: Type
    }
    class HttpClassCallback {
        +callbackClass: String
        +actionType: Type
    }
    class HttpObjectCallback {
        +clientId: String
        +responseCallback: Boolean
        +actionType: Type
    }
    class HttpOverrideForwardedRequest {
        +requestOverride: HttpRequest
        +requestModifier: HttpRequestModifier
        +responseOverride: HttpResponse
        +responseModifier: HttpResponseModifier
    }
    class HttpError {
        +dropConnection: Boolean
        +resetConnection: Boolean
        +responseBytes: byte[]
        +streamError: Long
    }

    Action <|-- HttpResponse
    Action <|-- HttpForward
    Action <|-- HttpTemplate
    Action <|-- HttpClassCallback
    Action <|-- HttpObjectCallback
    Action <|-- HttpOverrideForwardedRequest
    class GrpcStreamResponse {
        +statusCode: Integer
        +messages: List~GrpcStreamMessage~
    }
    class GrpcStreamMessage {
        +json: String
        +delay: Delay
    }
    GrpcStreamResponse --> GrpcStreamMessage : 0..*

    class HttpForwardValidateAction {
        +specUrlOrPayload: String
        +host: String
        +port: Integer
        +scheme: Scheme
        +validateRequest: Boolean
        +validateResponse: Boolean
        +validationMode: ValidationMode
    }
    class HttpForwardWithFallback {
        +httpForward: HttpForward
        +fallbackResponse: HttpResponse
        +fallbackOnStatusCodes: List~Integer~
        +fallbackOnTimeout: Boolean
    }
    class HttpSseResponse {
        +statusCode: Integer
        +headers: Headers
        +events: List~SseEvent~
        +closeConnection: Boolean
        +closeDelay: Delay
        +keepStreamOpen: Boolean
    }
    class HttpWebSocketResponse {
        +subprotocol: String
        +messages: List~WebSocketMessage~
        +matchers: List~WebSocketMessageMatcher~
        +closeConnection: Boolean
    }
    class WebSocketMessageMatcher {
        +frameType: WebSocketFrameType
        +textMatcher: NottableString
        +responses: List~WebSocketMessage~
    }

    class BinaryResponse {
        +binaryData: byte[]
        +upstream: Upstream
    }
    class DnsResponse {
        +answerRecords: List~DnsRecord~
        +authorityRecords: List~DnsRecord~
        +additionalRecords: List~DnsRecord~
        +responseCode: DnsResponseCode
    }

    class HttpLlmResponse {
        +provider: Provider
        +model: String
        +completion: Completion
        +embedding: EmbeddingResponse
        +conversationPredicates: ConversationPredicates
    }
    class Completion {
        +text: String
        +toolCalls: List~ToolUse~
        +stopReason: String
        +usage: Usage
        +streaming: Boolean
        +streamingPhysics: StreamingPhysics
    }
    class ToolUse {
        +id: String
        +name: String
        +arguments: String
    }
    class Usage {
        +inputTokens: Integer
        +outputTokens: Integer
    }
    class StreamingPhysics {
        +timeToFirstToken: Delay
        +tokensPerSecond: Integer
        +jitter: Double
        +seed: Long
    }
    class EmbeddingResponse {
        +dimensions: Integer
        +deterministicFromInput: Boolean
        +seed: Integer
    }
    class ConversationPredicates {
        +turnIndex: Integer
        +latestMessageContains: String
        +latestMessageMatches: String
        +latestMessageRole: Role
        +containsToolResultFor: String
    }
    class ParsedConversation {
        +messages: List~ParsedMessage~
    }
    class ParsedMessage {
        +role: Role
        +textContent: String
        +toolName: String
        +toolCallId: String
    }
    class IsolationSource {
        +kind: Kind
        +name: String
    }

    HttpLlmResponse --> Completion
    HttpLlmResponse --> EmbeddingResponse
    HttpLlmResponse --> ConversationPredicates
    Completion --> ToolUse : 0..*
    Completion --> Usage
    Completion --> StreamingPhysics

    Action <|-- HttpError
    Action <|-- HttpForwardValidateAction
    Action <|-- HttpForwardWithFallback
    Action <|-- HttpSseResponse
    Action <|-- HttpWebSocketResponse
    Action <|-- GrpcStreamResponse
    Action <|-- BinaryResponse
    Action <|-- DnsResponse
    Action <|-- HttpLlmResponse
```

### HttpTemplate Engine Notes

`HttpTemplate.templateType` is one of `VELOCITY`, `MUSTACHE`, or `JAVASCRIPT`. Velocity and Mustache are always available. The `JAVASCRIPT` engine requires the GraalVM Polyglot JARs (`org.graalvm.polyglot:polyglot` + `js`), which are declared `<optional>true</optional>` in `mockserver-core/pom.xml` and are absent from the standard netty jar-with-dependencies and default Docker image. Invoking a `JAVASCRIPT` template without GraalJS on the classpath causes `JavaScriptTemplateEngine` to throw a `RuntimeException` with an actionable error message rather than degrading silently. See [request-processing.md — Template Engines](request-processing.md#template-engines) for full behaviour.

Scenario and capture state is accessed via a different syntax per engine because jmustache cannot call a helper method with an argument:

| Engine | Scenario state accessor | Example |
|--------|------------------------|---------|
| Velocity | Method call on `$scenario` helper | `$scenario.get('key')` |
| JavaScript | Method call on `scenario` helper | `scenario.get('key')` |
| Mustache | Section `Mustache.Lambda` (in `MustacheTemplateEngine`) | `{{#scenario.get}}key{{/scenario.get}}` |

All three engines delegate to the same `ScenarioTemplateHelper.get(...)` call; only the invocation form differs.

**Derived request fields are lazy.** `HttpRequestTemplateObject` keeps a reference to the source `HttpRequest` and computes `formData`, `parts`, `host`, `port`, `scheme`, `baseUrl`, `bodyAsBase64` and `id` (the log correlation id) on first read, memoised per render. They are `@JsonIgnore`, so `toString()` — which the JavaScript engine `JSON.parse`s into its `request` object — neither computes them nor changes shape; `PolyglotRunner` instead adds each one to the parsed object as a non-enumerable getter that calls `derivedFieldAsJson(name)` on first read. For `parts` that JSON carries no content (`MultipartPartTemplateObject.describeWithoutBody`); each part's `body` and `bodyAsBase64` are further getters calling `partField(name, index, field)`, which returns the Java string directly, so in every engine a part's content is copied only when read. Multipart decoding reuses `MultipartFormDataDecoder.decodeParts` (Netty's decoder, capped at 100 parts; about 3x the body in transient copies) and is skipped for bodies over 10 MiB, a segmented body's size being checked before its segments are joined; form decoding uses Netty's `QueryStringDecoder` capped at 1,000 fields. Hitting a cap logs a WARN entry through the engine's `MockServerLogger`, which `TemplateDryRun` reports as a template warning; any other decoding failure yields an empty map, logged at DEBUG. Do not add these fields to `equals`/`hashCode` or the JSON form: either would compute them on every render.

### Body Types

```mermaid
classDiagram
    class Body~T~ {
        <<abstract>>
        +type: Type
        +optional: Boolean
        +getValue(): T
    }
    class BodyWithContentType~T~ {
        <<abstract>>
        +mediaType: MediaType
    }

    Body <|-- BodyWithContentType
    Body <|-- RegexBody
    Body <|-- JsonSchemaBody
    Body <|-- JsonPathBody
    Body <|-- XmlSchemaBody
    Body <|-- XPathBody
    Body <|-- ParameterBody
    Body <|-- GraphQLBody
    Body <|-- AllOfBody

    BodyWithContentType <|-- StringBody
    BodyWithContentType <|-- JsonBody
    BodyWithContentType <|-- XmlBody
    BodyWithContentType <|-- BinaryBody
    BodyWithContentType <|-- FileBody
```

Body `Type` enum: `BINARY`, `FILE`, `JSON`, `JSON_SCHEMA`, `JSON_PATH`, `PARAMETERS`, `REGEX`, `STRING`, `XML`, `XML_SCHEMA`, `XPATH`, `JSON_RPC`, `GRAPHQL`, `LOG_EVENT`, `WASM`, `MULTIPART`, `ALL_OF`

A body decoded from the wire with no `Content-Type` is a `StringBody` when its bytes are valid UTF-8
and a `BinaryBody` (no content type) otherwise, so the raw bytes always survive a forward; string
matchers read the latter through `BinaryBody.matchableString`. See
[request-processing.md](request-processing.md#bodies-with-no-content-type).

#### AllOfBody (Composite Body Matcher)

`AllOfBody` (`org.mockserver.model`, type `ALL_OF`) is a composite request-body matcher that matches only when **all** of its component body matchers match the *same* request body — e.g. a body required to satisfy a `jsonPath`, a `jsonSchema` and a `regex` matcher at once. It composes the existing matcher implementations without changing any of their individual semantics.

| Field | Type | Description |
|-------|------|-------------|
| `bodyAllOf` | `List<Body>` | the component body matchers; every one must match. An empty list matches any body |

Static factories: `AllOfBody.allOf(Body...)`, `AllOfBody.allOf(List<Body>)`. Each component keeps its own `not` flag; the composite honours its own `not` (negate the whole conjunction) and `optional` (an absent body matches) flags. `BodyMatcherBuilder` builds an `AllOfBodyMatcher` holding the component `BodyMatcher`s, and `BodyMatching` performs the per-component dispatch (so each component sees the body representation and JSON decoder it needs). Serialised via `AllOfBodyDTO` / `AllOfBodySerializer` / `AllOfBodyDTOSerializer` and the `ALL_OF` alternative of the `body` JSON schema; the wire form is `{"type":"ALL_OF","bodyAllOf":[ ... ]}`.

#### FileBody

`FileBody` (`org.mockserver.model.FileBody`) loads response content from a file path at response time, rather than embedding the content in the expectation JSON. This keeps expectations clean when response bodies are large or shared across expectations.

| Field | Type | Description |
|-------|------|-------------|
| `filePath` | `String` | Path to the file to load (absolute or relative to working directory) |
| `contentType` | `String` | MIME type of the file content (optional) |
| `templateType` | `TemplateType` | `VELOCITY` or `MUSTACHE` renders the file contents against the request (optional) |
| `templatedFilePath` | `Boolean` | With a supported `templateType`, also renders `filePath` against the request before reading; the result is confined by `TemplatedFilePathGuard` (optional, default off) |

Static factory: `FileBody.file(filePath)`, `FileBody.file(filePath, contentType)`. Convenience: `HttpResponse.withBodyFromFile(filePath)`.

#### GraphQL Body Matcher

`GraphQLBody` (`org.mockserver.model.GraphQLBody`) enables matching GraphQL requests by query structure, operation name, and variables schema. The matcher normalizes whitespace and comments before comparison, so formatting differences between the expected and actual queries are ignored.

| Field | Type | Description |
|-------|------|-------------|
| `query` | `String` | GraphQL query string, normalized before comparison (whitespace collapsed, comments stripped) |
| `operationName` | `String` | Optional operation name filter; supports exact match or regex |
| `variablesSchema` | `String` | Optional JSON Schema that the request's `variables` object must validate against |
| `selectionSetMatchType` | `SelectionSetMatchType` | Controls how the selection set is compared (default: `NORMALISED_STRING`) |
| `fields` | `List<String>` | Explicit list of top-level field names to match (optional; extracted from `query` if not set) |

`GraphQLMatcher` (`org.mockserver.matchers.GraphQLMatcher`) parses the incoming request body as JSON, extracts the `query`, `operationName`, and `variables` fields, and matches each against the expectation. The `GraphQLBodyDTO` handles serialization. Static factory: `GraphQLBody.graphQL(query)`, `GraphQLBody.graphQL(query, operationName)`, `GraphQLBody.graphQL(query, operationName, variablesSchema)`.

##### SelectionSetMatchType

The `SelectionSetMatchType` enum (`org.mockserver.model.SelectionSetMatchType`) controls how GraphQL body matching compares the selection set:

| Value | Behaviour |
|-------|-----------|
| `NORMALISED_STRING` | Default. Whitespace-normalised string comparison of the full query (existing behaviour). |
| `AST_EXACT` | Extracts operation type, operation name, and top-level field names; all must match exactly. Whitespace and nested field details are ignored. |
| `AST_SUBSET` | Like `AST_EXACT`, but the expected fields only need to be a *subset* of the actual request's top-level fields. Useful for matching requests that contain additional fields beyond what the test cares about. |

AST modes use a lightweight parser (`GraphQLAstMatcher`) that extracts operation type/name and top-level fields without a full GraphQL grammar dependency. It handles comments, string literals, argument lists, and nested braces.

**Example -- AST_SUBSET matching:**

```java
GraphQLBody.graphQL("query { users { id } }")
    .withSelectionSetMatchType(SelectionSetMatchType.AST_SUBSET)
    .withFields("users");
// Matches any query with operation type "query" that includes a top-level "users" field,
// regardless of what other fields are present.
```

**Example -- AST_EXACT matching:**

```java
GraphQLBody.graphQL("query GetUser { user profile }")
    .withSelectionSetMatchType(SelectionSetMatchType.AST_EXACT);
// Matches only queries with operation type "query", name "GetUser", and exactly
// the top-level fields "user" and "profile" (in any order, with any sub-selections).
```

### ConnectionOptions

`ConnectionOptions` on `HttpResponse` provides low-level control over the HTTP connection:

| Field | Type | Description |
|-------|------|-------------|
| `suppressContentLengthHeader` | Boolean | Prevent `Content-Length` header from being added |
| `contentLengthHeaderOverride` | Integer | Override `Content-Length` with a specific value |
| `suppressConnectionHeader` | Boolean | Prevent `Connection` header from being added |
| `chunkSize` | Integer | Unset: not chunked. Positive: sent with `Transfer-Encoding: chunked`, cut into chunks of this many bytes, except that a body needing more than `BodyDecoderEncoder.MAX_CHUNKS` (16,384) chunks is cut into `ceil(length / 16,384)`-byte chunks with a `WARN`. `0` or less: still `Transfer-Encoding: chunked` with no computed `Content-Length` (unless `contentLengthHeaderOverride` or an explicit `Content-Length` header is set), but the whole body goes as one chunk and `chunkDelay` is ignored. The schema accepts any integer |
| `chunkDelay` | Delay | Delay between each chunk when `chunkSize` is set. Uses Netty `EventLoop.schedule()` (non-blocking). Supports all delay distributions (fixed, uniform, lognormal, Gaussian). The head is written immediately; then `NettyResponseWriter.scheduleChunk` schedules one chunk at a time, each due one sampled delay after the previous one was due. The delay applies per chunk actually sent, so a body clamped by `MAX_CHUNKS` finishes sooner |
| `keepAliveOverride` | Boolean | If true, `Connection: keep-alive`; if false, `Connection: close`. Unset: `keep-alive` only for a keep-alive request whose `closeSocket` is not true |
| `closeSocket` | Boolean | Force close (true) or keep open (false) the socket after responding. True also makes the default `Connection` header `close` |
| `closeSocketDelay` | Delay | Delay before closing the socket (ignored if socket is not being closed) |

### RecoverAfter (Retry/Backoff Recovery)

`RecoverAfter` is an optional, nullable field on `HttpResponse` (`org.mockserver.model.RecoverAfter`) that makes a mocked response "fail N times then succeed" — a deterministic recovery primitive for testing a client's retry/backoff logic against a transiently-failing dependency. It is a response-level value object (not a chaos field and not a new action type), so a response without a `recoverAfter` clause behaves and serializes byte-for-byte as before.

| Field | Type | Description |
|-------|------|-------------|
| `failTimes` | Integer | K — the number of leading attempts that serve the failure response. `null` or `<= 0` makes the primitive inert (the configured response is served unchanged) |
| `failResponse` | HttpResponse | Optional failure response. When omitted, a default `503 Service Unavailable` is served for the failing attempts |
| `idempotencyHeader` | String | Optional request header whose value scopes an independent failure window (see below) |

Counting is 1-based over attempt `n`: attempts `1..failTimes` serve the failure response; attempt `failTimes + 1` and beyond serve the configured success response. So `failTimes = K` yields exactly K failures followed by success.

**Counter source.** By default the counter is per-expectation, taken from the expectation's match count (`capturedMatchCount`) — so no extra state is held. When `idempotencyHeader` is set and present on the request, the counter is instead keyed per `(expectationId, header-value)` in the node-local `RecoveryAttemptRegistry` (`org.mockserver.mock.action.http.RecoveryAttemptRegistry`), so each distinct idempotency key gets its own `1..K` window while requests sharing a key share one window. If the header is configured but absent on a request, that request falls back to the per-expectation count. The keyed registry is touched only on the keyed path; the default path adds zero new state or overhead. The registry is **bounded** (a synchronized access-ordered `LinkedHashMap` capped at 10,000 keys, mirroring `DnsIntentRegistry`) so client-supplied idempotency keys — typically fresh UUIDs — cannot exhaust the heap; once full, the least-recently-used key is evicted and a subsequent request under that key restarts its failure window at attempt 1 (matching `reset()` semantics). The composite key uses a NUL separator (`expectationId + NUL + keyValue`) so a client-settable expectation id containing a space cannot collide with another `(id, key)` pair. The registry is node-local in v1 (clustering deferred) and is cleared by `HttpState.reset()`.

**Independence from `Times`.** Recovery counting is independent of `Times`: a failing attempt still matches the expectation but does not consume an extra `Times` use, so the expectation keeps matching across the whole failure window. For example `Times.exactly(5)` with `failTimes = 2` yields `503, 503, 200, 200, 200` over five matches.

**Relationship to chaos `succeedFirst`/`failRequestCount`.** `HttpChaosProfile`'s `succeedFirst`/`failRequestCount` define a count-window over which *probabilistic* faults are injected. `RecoverAfter` is the simpler, deterministic, response-level "fail-then-succeed" with optional idempotency-key scoping, expressed directly on the response action. v1 covers RESPONSE actions only (FORWARD-action support is deferred).

Example JSON (default 503 for the first 3 attempts, then the configured 200):

```json
{ "httpResponse": { "statusCode": 200, "body": "ok", "recoverAfter": { "failTimes": 3 } } }
```

Example with an explicit failure response and idempotency-key scoping:

```json
{ "httpResponse": { "statusCode": 200, "body": "ok",
  "recoverAfter": {
    "failTimes": 3,
    "failResponse": { "statusCode": 503, "headers": { "Retry-After": ["1"] } },
    "idempotencyHeader": "Idempotency-Key"
  } } }
```

### Timing (Forward Response Metadata)

`Timing` captures latency metrics when MockServer forwards a request:

| Field | Type | Description |
|-------|------|-------------|
| `connectTimeInMillis` | `Long` | Time to establish the TCP connection |
| `totalTimeInMillis` | `Long` | Total round-trip time including connect, send, and receive |

Timing is automatically populated by `NettyHttpClient.sendRequest()` and included in forwarded response objects. It appears in retrieved request-response pairs via the retrieve API.

### Request & Response Modifiers

Used by `HttpOverrideForwardedRequest` to modify forwarded requests and responses:

**`HttpRequestModifier`** fields:

| Field | Type | Description |
|-------|------|-------------|
| `path` | `PathModifier` | Regex-based path rewriting (`regex` + `substitution`) |
| `queryStringParameters` | `QueryParametersModifier` | Add, replace, or remove query parameters |
| `headers` | `HeadersModifier` | Add, replace, or remove headers |
| `cookies` | `CookiesModifier` | Add, replace, or remove cookies |

**`HttpResponseModifier`** fields:

| Field | Type | Description |
|-------|------|-------------|
| `headers` | `HeadersModifier` | Add, replace, or remove response headers |
| `cookies` | `CookiesModifier` | Add, replace, or remove response cookies |

Each modifier type (`HeadersModifier`, `CookiesModifier`, `QueryParametersModifier`) supports three operations: `add`, `replace`, and `remove`.

### Deep Copies for the Data-Plane Hooks (`deepCopy`, `Body.copy`)

**Outcome.** `HttpRequest.deepCopy()`, `HttpResponse.deepCopy()` and `Body.copy()` give a copy that shares no mutable state with the original, for the data-plane request filter and response transformer. Nothing on today's request path calls them; they run only when such a hook is loaded.

| Copied | Shared (immutable) | Not carried over |
|---|---|---|
| headers, trailers, cookies, path and query parameters (with their key match style and raw query string); the body; byte arrays (`originalBody`, a body's bytes, a certificate's bytes); `SegmentedBytes` segments; lists and maps (certificate chain, JWT claims, path groups, masked credential values, a GraphQL body's fields, an XPath body's namespaces); `ConnectionOptions`, `Delay` and its `DelayDistribution`, `RecoverAfter` and its response, `Timing`, `SocketAddress`, `ClientCertificate`, `Jwt`, `X509Certificate`; a log entry body's JSON tree | `String`s, boxed values and enums, `NottableString`s, `MediaType`, `java.security.cert.Certificate`, `InetAddress` | cached hashes; the transient parse and conversion caches; a text body's decoded view when its bytes give it back; the derived bytes of a `RemoteAddress` that has an `InetAddress`; a response's `streamingBody` (a transformer sees `null`) |

**Body.copy().** Every built-in body overrides it; `Body`'s own version throws `UnsupportedOperationException` naming the subclass, so a custom subclass must override it to be used with a data-plane hook. Every body is copied, even one whose value is immutable, because the `not` and `optional` flags are mutable on all of them. A text body (`StringBody`, `JsonBody`, `XmlBody`) keeps its cached text only when the bytes cannot give it back (a blank `StringBody` kept as `""`, or text the charset cannot encode); otherwise the copy decodes the bytes afresh, so text cached before the bytes were edited in place is dropped.

**Result rules.** The package-private `DataPlaneCopies` holds them, for the chain runner to use:
- `copyForFilter` and `copyForTransformer` hand a hook a deep copy, so its input stays pristine for `proceed()` and fail-open.
- `acceptFilteredRequest(result, input, received)` takes a deep copy of the result, so no hash cached before an in-place edit survives and the server holds nothing the extension can still reach. It then re-stamps every field the transport owns from the received request: `streamId`, `keepAlive`, `secure`, `protocol`, `clientCertificateChain`, `clientCertificate`, `jwt`, `clientIp`, `remoteAddress`, `localAddress`, the log correlation id and received timestamp, `respondBeforeBody`, `undecodableQueryString`, `loadGenerated`, `controlPlaneRequest` and the masked credential values. `socketAddress` stays writable, so a filter can steer a forward's host and port, but not whether it uses TLS: `secure` records how the client connected, which matching, the event log, `verify` and recordings report, so a socket address the filter changed takes the received connection's scheme. Finally it settles the body provenance: when the body equals the input's by value it takes the input's `originalBody` and Content-Encoding record, so a forward still sends the client's bytes; otherwise it clears them, so a forward sends the new body encoded again in its coding. A framed Snappy `originalBody` is kept even then, as an override keeps it, so the changed body is framed again.
- `acceptTransformedResponse(result, original)` takes a deep copy and restores the original `streamingBody`.
- `changed(accepted, input)` is `!accepted.equals(input)`, so an identity hook is never a change.

`DeepCopyCompletenessTest` walks a fixture with every field set, for every concrete body in `org.mockserver.model` and every remote-address shape (text, a received `RemoteAddress`, and bytes only), through every reachable field, without reflecting into `java.*`. Each mutable object must be a different instance with the same values, and each primitive the same value. A fixture may hold no null reference, no primitive at its type's default, and no value a newly built instance of the class also has (an initializer's enum, string, number or empty collection), cached `hashCode` fields aside, which a copy recomputes, and two named fields every instance shares (`Body.type`, `BinaryBody.base64Converter`). The fixtures give any primitive left at its default another value reflectively. So a new model field of any kind fails it until the copy carries it; a new body fails it until a fixture covers it.

### NottableString

The fundamental primitive throughout the model. A string value that can be negated (`!value`) or made optional (`?value`):

| Variant | Class | Purpose |
|---------|-------|---------|
| Standard | `NottableString` | Exact or regex string matching with NOT operator |
| Optional | `NottableOptionalString` | Matches if present; absence also matches |
| Schema | `NottableSchemaString` | Validates against a JSON Schema (a `NottableMatcherString`) |
| Date-time | `NottableDateTimeString` | `before` / `after` / `equalToDateTime` comparison (a `NottableMatcherString`) |

A schema can also be optional (`schemaString(value, not, optional)`, JSON `{"optional": true, "schema": {...}}`); only a header, query, path or cookie name uses it. A schema or date-time name has no plain-string form, so `KeysToMultiValuesSerializer` and `CookiesSerializer` write any collection that has one in the `[{"name": ..., ...}]` form. The JSON object form with nothing to match on, such as `{"not": true}`, reads as `null`. `RequestDefinitionDTODeserializer` sets the `VALUELESS_VALUES` context attribute while it reads a request matcher. `KeysToMultiValuesDeserializer` then replaces each such header, query or path-parameter value with `"!"`, which matches no value, and records it. Once the whole matcher is read, the request-matcher deserializer refuses the value where no request could match it: a name that is neither optional nor negated, unless `MATCHING_KEY` gives it another value; a path parameter the path declares; and not under a negated matcher, and only in the outermost request matcher: the deserializer sets `NESTED_REQUEST_MATCHER` while it reads an `anyOf` member or an `if`, `then` or `else`, and there nothing is refused. `BodyDTODeserializer` reads form parameters with these attributes, so they follow the same rule. Elsewhere it logs a `WARN`. Outside a request matcher, for example in response headers or cookies, such a value is refused outright. A name with nothing to match on, and the `path`, are refused in the outermost request matcher; nested, the path is kept as `"!"` and the name as the schema `{"type": "string", "minLength": 1, "maxLength": 0}`, which matches no name. A `method` or request cookie value left `null` matches any. A refusal is a `NothingToMatchOn.RefusedException` carrying a problem located as `ExpectationSchemaCheck` locates one, such as `$.httpRequest.headers["X"][0]`, with a hint; `RejectedBodyProblems` passes it into the house error format.

### Expectation

The `Expectation` class binds a `RequestDefinition` (matcher) to an `Action`, with `Times` and `TimeToLive` constraints:

```java
Expectation.when(request)      // RequestDefinition
    .thenRespond(response)     // Action (only one allowed)
    .withTimes(Times.exactly(3))
    .withTimeToLive(TimeToLive.exactly(TimeUnit.MINUTES, 5))
    .withPriority(10)
    .withId("unique-id")
    .withScenarioName("MyScenario")
    .withScenarioState("Started")
    .withNewScenarioState("Step2")
```

Scenario fields are optional. When `scenarioName` and `scenarioState` are set, the expectation only matches when the named scenario is in the required state. After matching, the scenario transitions to `newScenarioState` (if set). All scenarios start in the `"Started"` state. State is managed by `ScenarioManager` in `RequestMatchers`.

**Expiry (`timeToLive.endDate`).** `TimeToLive` computes its absolute expiry, `endDate` in epoch milliseconds, when it is built, from `timeUnit` and `timeToLive`. `TimeToLiveDTO` writes `endDate` only once it is fixed, so a model built in a client sends no expiry and the server computes one when it reads the expectation. It is fixed by `setEndDate` (an `endDate` given in the JSON, which wins over the duration) or by `fixEndDate`, which `RequestMatchers.add` and `update(Expectation[])` call as they store an expectation. So `retrieve`, persistence and the clustered `ExpectationEntry` all write it, and re-sending a retrieved expectation keeps its original expiry. An upsert by id that changes nothing else and gives no `endDate` keeps the stored expiry (see [Updating a matcher (upsert)](#updating-a-matcher-upsert)).

`ExpectationLinter` checks expectations for combinations of these fields that can never match (for example `times` of 0, or a path without a leading slash) and for expectations shadowed by an earlier one; it is advisory and never rejects an expectation. See [Expectation Lint](request-processing.md#expectation-lint).

#### Metadata (`metadata`) and control-plane housekeeping filters

`Expectation.metadata` is an optional `Map<String, Object>` of arbitrary labels (string keys, any JSON value). It is set at creation (`withMetadata(key, value)`, `withMetadata(Map)`, `withMetadataJson(key, json)`), returned on retrieve, and used **only** by control-plane filters. Matching never reads it.

- **Storage.** The field is `null` or an unmodifiable `LinkedHashMap`. `clone()`/`cloneWith()` share the reference, so cloning allocates nothing for it. `getMetadataJson()` serialises it once per change (cached, reset by `withMetadata`). `ExpectationDTO` writes that cached text through a `NON_EMPTY` `@JsonRawValue` `String` getter (so metadata appears compact inside otherwise pretty-printed JSON), so the serving-triggered persistence rewrite (`persistExpectations`, after a limited-`Times` match) copies it rather than re-serialising the map. All conversion goes through `MetadataJson`: values are written with MockServer's mapper (Java time module) keeping null values, and read with a plain mapper, because MockServer's `ObjectMapper` reads arrays as `Object[]`, which has identity equality. The copy in `withMetadata` is shallow; a nested value must not be changed after it is set, as the serialised form is cached.
- **Equality.** `metadata` is part of `equals`/`hashCode`. The upsert decision in `AbstractHttpRequestMatcher.prepareUpdate` also compares the written JSON (see [Updating a matcher (upsert)](#updating-a-matcher-upsert)), so it no longer depends on this, but other callers of `equals` do. `update` runs from the control-plane `add`/upsert and from the clustered `reconcileClusteredScan`; `AbstractHttpRequestMatcher` and `LogEntry` equality also delegate to it. None of these is on the per-request path. The hash is cached, and the match loop and `CandidateIndex` use identity or ids, never `Expectation.hashCode`. An upsert or clustered update that replaces the expectation resets its `matchCount`.
- **Per-request cost.** Zero for an expectation without metadata. With metadata, the per-request match log entries (matched, not matched, closest match) take `cloneWithoutMetadata()`, so neither the INFO log line nor the dashboard event payload serialises it. Retrieve, `retrieve?type=logs&format=log_entries` (whose entries' `expectation` field is the live expectation, serialised on that control-plane call), the dashboard's active-expectation list (rebuilt only when the expectation or its remaining `Times` changes) and persistence carry it. `estimatedHeapSize()` counts it as its JSON length × 20 for the `maxExpectations` byte budget.
- **Clustered state.** `ExpectationEntry` marshals the expectation as `ExpectationDTO` JSON, so metadata survives replication and file/blob persistence with no extra code.

`ExpectationFilter` (`org.mockserver.mock`) is the query-string filter for `PUT /mockserver/retrieve` and `PUT /mockserver/clear`. It sits alongside the `namespace` filter and the request-matcher or expectation-id body, and every filter present must hold.

| Parameter | Applies to | Selects |
|-----------|-----------|---------|
| `metadataKey` (+ optional `metadataValue`) | retrieve `active_expectations`; clear `expectations`/`all` | the metadata has the key. A string value is compared as text; anything else as JSON, with numbers compared by value |
| `metadataJsonPath` | same | the JSONPath, read against the metadata object serialised as JSON, selects a non-empty result |
| `unmatched=true` | same | `Expectation.getMatchCount() == 0`. This reads the existing counter, which is node-local and resets when an upsert replaces the expectation |
| `offset`, `limit` | retrieve `active_expectations` and `recorded_expectations` | a page taken after every other filter (and, for recorded, after consolidation, deduplication and redaction). Active expectations come in `CircularPriorityQueue` order (priority desc, created asc, id), recorded expectations in log order |

Each selection is a linear scan when the control-plane call is made. Nothing is indexed and nothing is maintained on mutation (see [optimisation-safety.md](optimisation-safety.md#the-data-plane-wins-ties)). Clearing goes through `RequestMatchers.clear(RequestDefinition, ExpectationId, Predicate, ...)`. Like `clearByNamespace`, a metadata or unmatched clear removes expectations only and never touches the event log. Invalid values, selections on types they do not apply to, and paging on clear are rejected with `400`. `ExpectationFilter.fromControlPlaneRequest` is the one gate both `clear` and `retrieve` use, and it decides from the RAW query, not the decoded parameters. The server's decoder drops every parameter when any part of the query cannot be decoded, so the transport mappers record that raw query on the request (`HttpRequest.undecodableQueryString`, transient, set only on a decode failure), and the gate refuses it. A decodable raw query is decoded again strictly (a `%` must be followed by two hex digits, percent-encoded bytes must be valid UTF-8, `+` is a space, `;` is ordinary, `#` ends the query). Both mappers decode the query the same way: the servlet mapper passes `getQueryString()` as `"?" + query` with a path, so a literal `?` inside the query is data, exactly as in Netty's request URI, so a value the server would silently replace is refused too. A request that names any filter must then pass `requireComplete`: on clear a selection with no paging, on retrieve a selection or paging; a clear with a blank `namespace` is refused; and a filtered clear whose body is neither a request matcher nor an id is refused. Only a query with no filter names takes the unfiltered path, unchanged. Filter names are matched ignoring case, like every other control-plane parameter, through one lookup that both the presence checks and the values come from. A filter given twice, or a name that looks like a filter but is not one (`metadata_key`, `unmatchedOnly`), is rejected. Other unknown names are ignored, as on every endpoint. Names and values are literal: the Java client adds them as `string(x, false)` (the `String` overloads would parse a leading `!` or `?` as a not or optional marker, which the encoder drops), the server's query decoder builds literal strings, and an in-process not, optional or schema `NottableString` is refused. So is a selection parameter that is present but blank (`metadataKey=`, `metadataJsonPath=`, `unmatched=`), and `unmatched=false` on its own on clear: on clear, "no selection" would mean clearing everything, so a filter that selects nothing fails closed. The Java client's `ExpectationFilter` rejects blank keys and JSONPaths and a null value (`withMetadataKey` is the explicit "any value" form, and resets any value set before), and `MockServerClient.clear(request, filter)` refuses a filter with no selection before sending anything. `clearByMetadataKey`, `clear(expectationId)` and `clearByNamespace` refuse null or blank arguments.

#### Rate Limit (`rateLimit`)

`Expectation.rateLimit` (a `RateLimit`, `org.mockserver.model`) is an optional, nullable clause — a sibling of `chaos` — that declaratively rate-limits the matched expectation. It follows the same model field / `withX` / getter convention as `HttpChaosProfile` (plain Jackson bean, no custom serializer) and round-trips through `RateLimitDTO` (`org.mockserver.serialization.model`), wired into `ExpectationDTO` exactly like `chaos` (nullable field, null-guarded copy in the constructor, `withRateLimit(...)` in `buildObject()`). An expectation **without** a `rateLimit` clause serializes and behaves byte-for-byte identically to before (the field is omitted from JSON, the response is untouched).

`RateLimit` fields: `name` (shared counter key; `null` ⇒ the expectation id is used), `algorithm` (`FIXED_WINDOW` default, or `TOKEN_BUCKET`; serialized as a lowercase string), `limit` + `windowMillis` (fixed-window, each `>= 1`), `burst` + `refillPerSecond` (token-bucket, `>= 1` and `> 0`), `errorStatus` (default `429`), and `retryAfter` (literal `Retry-After` override, else computed). The `withX` setters carry the same `>= 1` / range guards as `HttpChaosProfile.withQuotaLimit`. Counting is backed by the node-local `RateLimitRegistry` (`org.mockserver.ratelimit`) and the over-limit response is produced in the write path — see [docs/code/request-processing.md](request-processing.md).

#### Timed and Triggered Scenario Flows

Beyond expectation-driven transitions, scenarios support timed auto-transitions and external triggers via REST endpoints:

**Timed auto-transitions** (`TimedScenarioTransition` model): A scenario can be configured to automatically advance from one state to another after a delay. The `ScenarioManager.scheduleTransition()` method accepts a `TimedScenarioTransition` and a `Scheduler`, using generation-based cancellation to ensure only the latest scheduled transition for a given scenario fires. The transition only fires if the scenario is still in the expected `currentState`.

**REST endpoints for external control:**

| Method | Path | Body | Description |
|--------|------|------|-------------|
| `GET` | `/mockserver/scenario` | — | Lists all known scenarios: `{"scenarios": [{"scenarioName": "...", "currentState": "..."}, ...]}` |
| `GET` | `/mockserver/scenario/{name}` | — | Returns `{"scenarioName": "...", "currentState": "..."}` |
| `PUT` | `/mockserver/scenario/{name}` | `{"state": "Running"}` | Sets state immediately |
| `PUT` | `/mockserver/scenario/{name}` | `{"state": "Running", "transitionAfterMs": 5000, "nextState": "Finished"}` | Sets state and schedules timed transition |
| `PUT` | `/mockserver/scenario/{name}/trigger` | `{"newState": "Step3"}` | Sets state to `newState` immediately (external trigger) |

These endpoints are handled in `HttpState.handleScenarioPut()`, `HttpState.handleScenarioGet()`, and `HttpState.handleScenarioList()` (the no-name `GET /mockserver/scenario` form, used by the dashboard's Scenarios panel to list existing scenarios), authenticated via the control plane authentication handler.

#### Sequential/Cycling Responses (`httpResponses`)

An expectation can return multiple responses by setting `httpResponses` (a `List<HttpResponse>`) instead of `httpResponse`. Each match returns the next response, cycling back to the first after the last. The `responseMode` field (`ResponseMode.SEQUENTIAL`, `ResponseMode.RANDOM`, or `ResponseMode.WEIGHTED`) controls selection. Sequential mode uses `(matchCount - 1) % size` because `matchCount` is incremented in `consumeMatch()` before `getPrimaryAction()` is called. `WEIGHTED` mode selects probabilistically using the index-aligned `responseWeights` list (`List<Integer>`); a missing or non-positive weight defaults to `1`, and a non-positive total falls back to uniform random.

#### Before & After Actions (`beforeActions` / `afterActions`)

An expectation can carry two optional ordered side-effect lists, both `List<AfterAction>`: `beforeActions` run before the primary response (and can gate it), `afterActions` run after it (fire-and-forget). Each `AfterAction` fires one of four mutually-exclusive targets, with an optional delay:

| Field | Type | Description |
|-------|------|-------------|
| `httpRequest` | `HttpRequest` | An HTTP request (webhook) to send |
| `httpRequestTemplate` | `HttpTemplate` | A webhook whose request a Velocity / Mustache / JavaScript template renders from the triggering request |
| `httpClassCallback` | `HttpClassCallback` | A Java class callback to invoke |
| `httpObjectCallback` | `HttpObjectCallback` | A WebSocket object callback to invoke |
| `delay` | `Delay` | Optional delay before executing the action |

Setting one target clears the others. `AfterAction` also carries three optional controls that are meaningful only for before-actions (after-actions ignore them):

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `blocking` | `Boolean` | `true` (when null) | Whether the response waits for the action to complete |
| `timeout` | `Delay` | `maxSocketTimeout` | Max wait for a blocking action; on expiry the action is treated as failed |
| `failurePolicy` | `FailurePolicy` | `BEST_EFFORT` | `FAIL_FAST` aborts with `502` (primary action skipped); `BEST_EFFORT` logs and continues |

In the Java API (`Expectation` and the client's `ForwardChainExpectation`) the singular `withBeforeAction` / `withAfterAction` append one action to the list, while the plural `withBeforeActions` / `withAfterActions` replace the whole list.

Both lists are additive and optional (an expectation without them is unchanged), serialised via `AfterActionDTO`/`ExpectationDTO`, and validated against the shared `afterAction` JSON schema definition. Dispatch is handled in `HttpActionHandler` (`runBeforeActions` / `dispatchSideAction`) — see [request-processing.md](request-processing.md) for the before/after dispatch flow.

#### Unified Ordered Steps (`steps`)

As an alternative to separate `beforeActions` + primary action + `afterActions`, an expectation can declare a `List<ExpectationStep>` in the `steps` field. Each `ExpectationStep` carries:

- Exactly one action target: `httpRequest` (webhook), `httpClassCallback`, `httpObjectCallback`, `httpForward`, `httpOverrideForwardedRequest`, `httpResponse`, or `httpError`.
- A `responder` boolean flag — exactly one step must be the responder (the action that produces the HTTP response).
- The same blocking/timeout/failurePolicy controls as before-actions, for pre-responder side-effect steps.

**Validation rules** (enforced in `Expectation.validateSteps()`, called at upsert time in `HttpState.add()`):
- Exactly one step must have `responder = true`.
- `httpError` cannot be combined with other steps (must be sole step).
- `httpRequest` (webhook) cannot be a responder (side-effect only).
- Each step must have exactly one action target.

**Dispatch order** (in `HttpActionHandler`):
1. Pre-responder steps (blocking/async side-effects, like beforeActions).
2. The responder step's action is dispatched via the normal `dispatchPrimaryAction` path.
3. Post-responder steps run as fire-and-forget side-effects (like afterActions).

Serialised via `ExpectationStepDTO`/`ExpectationDTO`, validated against `expectationStep.json` schema. Backward-compatible: when `steps` is null/empty, the existing beforeActions + primary action path is used unchanged.

#### Bidirectional WebSocket Matching (`WebSocketMessageMatcher`)

`HttpWebSocketResponse` supports bidirectional WebSocket mocking via `matchers` -- a list of `WebSocketMessageMatcher` objects that evaluate incoming WebSocket frames and send configured response messages when matched.

Each `WebSocketMessageMatcher` specifies:

| Field | Type | Description |
|-------|------|-------------|
| `frameType` | `WebSocketFrameType` | Frame type to match: `TEXT`, `BINARY`, `PING`, `PONG`, or `ANY` (default) |
| `textMatcher` | `NottableString` | Text pattern to match against text frame content (exact or regex) |
| `responses` | `List<WebSocketMessage>` | Response messages to send when the matcher matches |

Matchers are evaluated in order; the first match wins and sends its responses. If no matcher matches, the frame is passed through to the next pipeline handler. When matchers are present, the connection remains open after initial messages are sent, enabling request-response patterns over WebSocket.

The `BidirectionalWebSocketFrameHandler` (a Netty `SimpleChannelInboundHandler<WebSocketFrame>`) is installed in the pipeline after the WebSocket handshake completes, only when the `HttpWebSocketResponse` has matchers configured.

#### GraphQL Subscriptions over WebSocket (`GraphQLSubscriptionHandler`)

`HttpWebSocketResponse` supports GraphQL subscription mocking via the [graphql-transport-ws](https://github.com/enisdenjo/graphql-ws/blob/master/PROTOCOL.md) protocol. When the negotiated subprotocol is `graphql-transport-ws` (or the legacy `graphql-ws`) and a `graphqlSubscriptionFilter` is configured, the `GraphQLSubscriptionHandler` is installed in the pipeline instead of the `BidirectionalWebSocketFrameHandler`.

| Field | Type | Description |
|-------|------|-------------|
| `graphqlSubscriptionFilter` | `GraphQLBody` | Subscription query to match against incoming `subscribe` messages using `GraphQLAstMatcher` |

The handler implements the full graphql-transport-ws protocol state machine:

| Client Message | Server Response | Description |
|----------------|-----------------|-------------|
| `connection_init` | `connection_ack` | Connection handshake |
| `ping` | `pong` | Keepalive |
| `subscribe` (matching) | `next`... `complete` | Pushes configured `messages` as `next` payloads, then sends `complete` |
| `subscribe` (non-matching) | `error` | Sends error with diagnostic message |
| `complete` | (cancels stream) | Stops pending pushes for that subscription ID |

The `messages` from `HttpWebSocketResponse` are wrapped in the protocol envelope: each message's `text` is embedded as the `data` field inside `{"id":"...","type":"next","payload":{"data":...}}`. Per-message `delay` settings from `WebSocketMessage` are respected.

The `graphqlSubscriptionFilter` uses the existing `GraphQLAstMatcher` for query matching. If no `selectionSetMatchType` is set on the filter, it defaults to `AST_SUBSET` for forgiving matching. The filter supports all match types: `AST_EXACT`, `AST_SUBSET`, and `NORMALISED_STRING`.

Example expectation shape:

```json
{
    "httpRequest": {
        "method": "GET",
        "path": "/graphql"
    },
    "httpWebSocketResponse": {
        "subprotocol": "graphql-transport-ws",
        "graphqlSubscriptionFilter": {
            "query": "subscription { userUpdated { id name } }",
            "selectionSetMatchType": "AST_SUBSET"
        },
        "messages": [
            {"text": "{\"id\": \"1\", \"name\": \"Alice\"}"},
            {"text": "{\"id\": \"2\", \"name\": \"Bob\"}", "delay": {"timeUnit": "MILLISECONDS", "value": 500}}
        ]
    }
}
```

#### Forward Validate Action (`HttpForwardValidateAction`)

`HttpForwardValidateAction` forwards requests to a target server and validates the request and/or response against an OpenAPI specification. It combines forwarding with contract validation.

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `specUrlOrPayload` | `String` | — | OpenAPI spec URL or inline spec content |
| `host` | `String` | — | Target host to forward to |
| `port` | `Integer` | `80` | Target port |
| `scheme` | `HttpForward.Scheme` | `HTTP` | Target scheme (HTTP/HTTPS) |
| `validateRequest` | `Boolean` | `true` | Validate the outbound request against the spec |
| `validateResponse` | `Boolean` | `true` | Validate the response from the target against the spec |
| `validationMode` | `ValidationMode` | `STRICT` | `STRICT` fails the request on validation error; `LOG_ONLY` logs but still returns the response |

Static factory: `HttpForwardValidateAction.forwardValidate()`

#### Forward with Fallback (`HttpForwardWithFallback`)

`HttpForwardWithFallback` forwards requests to an upstream host but returns a pre-configured fallback mock response when the upstream returns an error status code (default 500-599) or the request times out / connection fails. This combines MockServer's proxy and mock capabilities for resilience testing scenarios.

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `httpForward` | `HttpForward` | — | The upstream target (host, port, scheme) |
| `fallbackResponse` | `HttpResponse` | — | The mock response to return when fallback triggers |
| `fallbackOnStatusCodes` | `List<Integer>` | `500-599` | HTTP status codes that trigger the fallback |
| `fallbackOnTimeout` | `Boolean` | `true` | Whether to fall back on connection errors/timeouts |

Static factory: `HttpForwardWithFallback.forwardWithFallback()`

#### Match Count

Each `Expectation` tracks how many times it has been matched via `matchCount` (an `AtomicInteger`). This is incremented in `consumeMatch()` and exposed via `getMatchCount()`. The match count is `@JsonIgnore` — it is runtime-only state, not serialized. The control plane exposes it only through the `unmatched=true` retrieve/clear filter (see [Metadata and control-plane housekeeping filters](#metadata-metadata-and-control-plane-housekeeping-filters)).

## Request Matching

### Matcher Hierarchy

```mermaid
classDiagram
    class Matcher~T~ {
        <<interface>>
        +matches(MatchDifference, T): boolean
        +isBlank(): boolean
    }
    class NotMatcher~T~ {
        <<abstract>>
        +not: boolean
    }
    class BodyMatcher~T~ {
        <<abstract>>
    }
    class AbstractHttpRequestMatcher {
        <<abstract>>
    }

    Matcher <|.. NotMatcher
    NotMatcher <|-- BodyMatcher
    NotMatcher <|-- AbstractHttpRequestMatcher

    BodyMatcher <|-- ExactStringMatcher
    BodyMatcher <|-- SubStringMatcher
    BodyMatcher <|-- RegexStringMatcher
    BodyMatcher <|-- JsonStringMatcher
    BodyMatcher <|-- JsonSchemaMatcher
    BodyMatcher <|-- JsonPathMatcher
    BodyMatcher <|-- XmlStringMatcher
    BodyMatcher <|-- XmlSchemaMatcher
    BodyMatcher <|-- XPathMatcher
    BodyMatcher <|-- BinaryMatcher
    BodyMatcher <|-- ParameterStringMatcher
    BodyMatcher <|-- GraphQLMatcher
    GraphQLMatcher --> GraphQLAstMatcher : delegates AST modes
    BodyMatcher <|-- MultiValueMapMatcher
    BodyMatcher <|-- HashMapMatcher
    BodyMatcher <|-- BooleanMatcher
    BodyMatcher <|-- AllOfBodyMatcher
    AllOfBodyMatcher --> BodyMatcher : composes (all must match)

    AbstractHttpRequestMatcher <|-- HttpRequestPropertiesMatcher
    AbstractHttpRequestMatcher <|-- HttpRequestsPropertiesMatcher
    AbstractHttpRequestMatcher <|-- BinaryRequestPropertiesMatcher
    AbstractHttpRequestMatcher <|-- DnsRequestPropertiesMatcher
    AbstractHttpRequestMatcher <|-- ConditionalRequestMatcher
    AbstractHttpRequestMatcher <|-- AnyOfRequestMatcher
    AnyOfRequestMatcher --> AbstractHttpRequestMatcher : composes (any must match)
```

### Updating a matcher (upsert)

An upsert by id builds the new matcher before it changes anything, so a rejected expectation (for example an OpenAPI spec that can't be read) leaves the existing one stored and served exactly as it was.

- **Build, then publish.** `HttpRequestMatcher.prepareUpdate(expectation)` calls the subclass's `compile(requestDefinition, expectation, controlPlane, rebuild)`, which builds the criterion into locals and returns the step that publishes it. It throws on a rejected definition, and returns `null` when the expectation is unchanged. `update(expectation)` is `prepareUpdate` followed by running the step. `HttpRequestPropertiesMatcher`, `ConditionalRequestMatcher` and `AnyOfRequestMatcher` publish one `volatile` `Compiled` holder. `HttpRequestsPropertiesMatcher` publishes immutable `List.copyOf` lists, so a concurrent `matches()` never sees a partly built list. Its `matches()` code is unchanged.
- **Unchanged means the same definition, not just equal.** `prepareUpdate` decides with `ExpectationDefinitionEquality.compare`, not `Expectation.equals`.
  - **The rule.** The two expectations must be `equals` and must also write the same JSON: `ExpectationDTO` through `ObjectMapperFactory.createObjectMapper()`, the mapper `retrieve` uses. Model equality is the matching equality, so `NottableString.equals` ignores `style` and `KeysToMultiValues.equals` ignores `keyMatchStyle`. Both stay as they are because they run per request. Comparing the JSON makes every field a user can set count, including fields added later, except in the skipped request types below, where a new field counts only once it is in that type's `equals`. One field is left out on purpose: when the update gives no `timeToLive.endDate`, the stored one is not compared, so an unchanged re-send keeps the stored expiry (and `RequestMatchers` copies it into the update, which the state backend stores). An update that gives an `endDate` compares it.
  - **The rebuild flag.** `compare` also reports whether the `httpRequest` JSON differs. `compile` then rebuilds even when the request definitions are `equals`; otherwise it would keep a criterion built with the old style.
  - **The cost.** Nothing is written when the requests are not `equals`. An OpenAPI, binary or DNS request (`EQUALS_COVERS_WRITTEN_REQUEST`) has no style or `keyMatchStyle`, and its `equals` covers every field it writes, so it is never written. Only the rest of the expectation is. Writing an OpenAPI request would re-parse its whole inline spec, which every operation's expectation carries, making an identical re-import quadratic in the spec size. For any other request, the cost is one serialisation of each expectation, a few microseconds for a plain one. The cost scales with the expectation's size: a 1 MB JSON request body is re-parsed, taking about 20 ms and 50 MB of short-lived allocation per identical upsert, inside the control-plane monitor. It runs only on the control plane: `add`, `update(Expectation[])` and the clustered reconcile.
  - **The tests.** `ExpectationDefinitionEqualityTest` changes and removes every leaf of the `test-fixtures/expectations` corpus and checks that every change written as different JSON is detected, and that every `ExpectationDTO` field is covered. It also checks two more things. For each skipped request type, a change to any field written under `httpRequest` breaks `equals`, and every declared field of its DTO, plus `not`, must be changed by at least one such leaf, so a field added to the DTO but not to `equals` fails the test. And comparing 200 OpenAPI expectations that share a 316 KB spec allocates less than a tenth of the spec per comparison.
- **Keep identity, unless the type changes.** `RequestMatchers.prepareUpsert` updates the existing matcher in place when `MatcherBuilder.canUpdateInPlace` says its class is the one built for the new request definition. Otherwise it builds a new matcher and swaps it into the same queue slot with `CircularPriorityQueue.replaceValue`. A matcher of the wrong class would compile the definition to nothing, and an `HttpRequestPropertiesMatcher` with no request matches everything.
- **Where it applies.** `add` (each `PUT /mockserver/expectation` entry), `update(Expectation[])` (initializer files, watched files, extensions and blob-store restores) and the clustered `reconcileClusteredScan`. A batch builds every entry before it applies any. An entry that can't be built is skipped with a `WARN`, keeps any stored expectation with its id (it is not removed as missing from its source), and is returned to the caller: `ExpectationFileSystemPersistence` then backs up the restored document before the first save, `ExpectationInitializerLoader` fails startup when `failOnInitializationError` is set, and `ExtensionRegistry` refuses startup. A clustered node that can't build a peer's version keeps its own, or skips a new id, logs a `WARN` and goes on with the rest of the reconcile. It records the id's backend version and expectation in `unbuildablePeerVersions` and rebuilds that same version only on a reconcile at least `unbuildablePeerRetryMillis` (10 s) later, doubling the wait after each failure up to 5 minutes, without warning again. A peer write that changes the version or the expectation is built on the next reconcile, and warned about again if it fails. `RequestMatchers` also records each source (`Cause.getSource()`) whose last batch skipped an entry; `ExpectationFileSystemPersistence` asks `takeSkippedUnbuildableExpectations(persistedExpectationsPath)` at a save, so it backs up the file even when the skipped entry's matcher could now be built, and rebuilds the stored matchers only as a fallback.
- **A stale removal removes nothing.** A lazy removal of a used-up matcher runs later on the scheduler. It removes the matcher only while it still holds the expectation it was found used up with, so an upsert in between keeps the new version, and `CircularPriorityQueue.remove` removes an element only while it, or an equal value, is the one stored under its key, so it never removes the matcher that replaced it.

### BinaryRequestPropertiesMatcher

Matches `BinaryRequestDefinition` against incoming binary data using exact byte comparison via `BinaryMatcher`.

### DnsRequestPropertiesMatcher

Matches `DnsRequestDefinition` against incoming DNS queries. Compares `dnsName` (case-insensitive, trailing-dot-normalized), `dnsType`, and `dnsClass` fields. Uses fail-fast matching order: name → type → class.

### HttpRequestPropertiesMatcher

The primary matcher decomposes an `HttpRequest` into individual property matchers using a fail-fast strategy:

```mermaid
flowchart TD
    REQ([Incoming HttpRequest]) --> M[method match?]
    M -->|fail| FAIL([No match])
    M -->|pass| P[path match?]
    P -->|fail| FAIL
    P -->|pass| PP[path parameters match?]
    PP -->|fail| FAIL
    PP -->|pass| QP[query parameters match?]
    QP -->|fail| FAIL
    QP -->|pass| H[headers match?]
    H -->|fail| FAIL
    H -->|pass| C[cookies match?]
    C -->|fail| FAIL
    C -->|pass| B[body match?]
    B -->|fail| FAIL
    B -->|pass| KA[keepAlive match?]
    KA -->|fail| FAIL
    KA -->|pass| S[secure/SSL match?]
    S -->|fail| FAIL
    S -->|pass| PR[protocol match?]
    PR -->|fail| FAIL
    PR -->|pass| MATCH([Match!])
```

Each field uses the appropriate body matcher type:

| Field | Matcher Type |
|-------|-------------|
| Method | `RegexStringMatcher` |
| Path | `RegexStringMatcher` |
| Path parameters | `MultiValueMapMatcher` |
| Query parameters | `MultiValueMapMatcher` |
| Headers | `MultiValueMapMatcher` |
| Cookies | `HashMapMatcher` |
| Body (by type) | `JsonStringMatcher`, `XmlStringMatcher`, `RegexStringMatcher`, `BinaryMatcher`, etc. |
| keepAlive, secure | `BooleanMatcher` |

**Body nesting depth.** Each structured body matcher refuses a deeply nested body before it can recurse, so the result is a non-match rather than a `StackOverflowError` caught as one. `DeepNestingBodyMatcherTest` pins this for each matcher on a 512 KiB stack. `XmlStringMatcher` also logs a WARN when an expectation's own XML is deeper than its limit, because such an expectation can never match.

| Matcher | Limit | Enforced by |
|---------|-------|-------------|
| `JsonStringMatcher` | 1,000 levels | Jackson `StreamReadConstraints` default |
| `JsonPathMatcher` | 400 levels | json-smart `JSONParserBase.MAX_DEPTH` |
| `JsonSchemaMatcher` | 500 levels | the validator's Jackson parser |
| `XmlStringMatcher` | 256 elements (`MAX_ELEMENT_DEPTH`, the same as `XmlXPathTemplateHelper.MAX_FORMAT_DEPTH`) | `jdk.xml.maxElementDepth` on the shared XMLUnit `DocumentBuilderFactory`. XMLUnit strips whitespace and compares recursively, so without it a body 400 elements deep overflowed a 512 KiB stack, and 1,500 overflowed the default stack |
| JSON, JSON Schema or JSONPath matcher given an XML body | 256 elements (`XmlStringMatcher.MAX_ELEMENT_DEPTH`) | `JsonSchemaBodyDecoder.xmlToMap` counts the depth as it recurses and throws `IllegalArgumentException` past the limit; the body is then matched as its raw text, so it does not match |
| `XmlSchemaMatcher` | none needed | validation does not recurse per element: a 20,000-deep body validates on a 512 KiB stack |
| `XPathMatcher` | none needed | parsing and XPath evaluation do not recurse per level |

**Shared XML machinery.** `XmlStringMatcher` builds its hardened `DocumentBuilderFactory`, its DTD-free `XMLInputFactory` (for the expectation depth check) and a compiled comment-stripping stylesheet (`Templates`) once per JVM. It strips whitespace and comments itself, in the order DiffBuilder's `ignoreWhitespace()`, `normalizeWhitespace()` and `ignoreComments()` would, because `ignoreComments()` recompiles XMLUnit's stylesheet for every match. `XmlStringMatcherDifferentialTest` compares both pipelines over an adversarial corpus, and `XmlStringMatcherHardeningTest` checks that the shared factories still refuse DTDs and entities.

### Matcher values: plain strings, directives and matcher objects

A header, cookie, query-string or path-parameter value is matched in one of two ways:

- **Plain string.** Exact or regex matching, plus two string directives read only by `RegexStringMatcher`'s key/value constructor: numeric comparison (`> 60`, `!== 5`, `NumericComparisonMatcher`) and content negotiation (`accept:application/json`, `AcceptHeaderMatcher`).
- **Matcher object.** A `NottableMatcherString` subtype built only from the explicit object form of a value: `NottableSchemaString` (`{"schema": ...}`) or `NottableDateTimeString` (`{"after": "now -1 days", ...}`). `RegexStringMatcher.matches` dispatches it with the same `instanceof` it always used for schema values, so a plain value takes exactly the branches it took before.

**Date-time matchers** (`NottableDateTimeString`, WireMock's `before` / `after` / `equalToDateTime`):

- Fields: `before` / `after` / `equalToDateTime`, plus optional `actualFormat`, `truncateExpected`, `truncateActual`, `applyTruncationLast` and `zone`, plus `not`.
- The expected value is `now` (read from `TimeService.now()`, so the controllable clock applies), `now` with a `DateOffset`, or an ISO-8601 / RFC-1123 / epoch literal.
- The Java builder is `NottableDateTimeString.after(...)` and its siblings. Instances are immutable, and each step validates.
- The serialiser writes the object form, and `NottableStringToJavaSerializer` generates the builder call.
- Offsets, truncation names and strict pattern parsing are shared with the `dates` template helper through `org.mockserver.time` (`DateOffset`, `DateTruncation`, `StrictDateFormats`).

Cost model:

- **Expectations without date-time matchers** do no new work. The dispatch `instanceof` was retargeted from `NottableSchemaString` to its new superclass, so the check count is the same. `NottableString` gained no field. `CandidateIndex` treats every `NottableMatcherString` as non-literal, as it did schema values. `DateTimeMatcherHotPathStructureTest` pins all three facts.
- **When it is parsed.** The value is parsed once, when the `NottableDateTimeString` is constructed (deserialisation or the Java builder), into an immutable `DateTimeComparisonMatcher`. An invalid value rejects the expectation with the reason.
- **Per match, expected side.** A literal expected value is a precomputed `Instant`. `now` costs one `Instant.plus(Duration)` when the offset is calendar-free (seconds to hours, or days/weeks in a fixed-offset zone) and there is no expected truncation; otherwise it costs a `ZonedDateTime` offset/truncate.
- **Per match, actual side.** `SubSetMatcher` compares a matcher value against every value of the request map, not just the one under the same key, so most values a date-time matcher sees are not dates at all. The form is chosen from the first character (digits for epoch and ISO, a letter for RFC-1123), then the formatter's syntax is checked with `parseUnresolved` and a `ParsePosition`, which never throws. A value that is not a date-time, such as `application/json`, is rejected without an exception; `DateTimeComparisonMatcherCostTest` bounds it below 2 KB per comparison at depth 400 (an exception there costs about 9 KB). A value with date-time syntax is then parsed and resolved strictly, so only an impossible date such as 30 February creates an exception.
- **Unreadable actual value.** It never matches, even when negated, and never throws to the caller.

**Body date-time comparisons.** `JsonPathBody` and `XPathBody` carry an optional `NottableDateTimeString dateTime` (wire field `dateTime`, the same object form; `BodyDateTimeField` reads it for both body deserialisers only once the body type is known to be JSON_PATH or XPATH, rejects it on an explicit other `type`, and leaves it alone as content in an untyped JSON shorthand body). `JsonPathMatcher` applies it to each value the path selects (strings as written, whole numbers as epoch) and `XPathMatcher` to the text of each node an XPath `NODESET` evaluation returns; one matching value is enough. Without one the field is `null` and each matcher tests it once per match, so a plain JSONPath/XPath body runs the old code with no new allocation (`BodyDateTimeMatcherCostTest` pins the matcher at the cost of the bare Jayway / XPath call). The date parse per value uses the same compiled `DateTimeComparisonMatcher` as header values. `equals`/`hashCode` include `dateTime` only when it is set, so existing bodies hash as before.

### HttpRequestsPropertiesMatcher (OpenAPI)

For `OpenAPIDefinition` request definitions, this matcher parses an OpenAPI spec and creates multiple `HttpRequestPropertiesMatcher` instances (one per operation + content-type combination). A request matches if it matches any of the generated matchers.

**Schema size limits.** Each parameter and request body schema is written out as JSON for its matcher, so the matcher state grows with the schema text written, not with the spec. That text is measured once per parsed spec by `OpenAPISchemaExpansion` (see [OpenAPI size limits](#openapi-size-limits)), and a spec over its limit is refused before any matcher is built. Each build also writes through `OpenAPIMatcherSchemaBudget`, a `BoundedExampleWriter` cap of twice that limit, as a backstop for the measurement being an estimate. Going over either throws an `IllegalArgumentException` that `compile` rethrows past its per-operation `catch (Throwable)`; nothing is published, so an update keeps the previous definition serving, and the control plane answers `400`. A finished build then charges what it wrote to the control-plane request's shared total (`OpenAPIRequestMatcherTotal.chargeMatcher`), which fails the same way. All of this runs once per build on the control plane; `matches()` is not touched.

**Schema text.** The Swagger schema serializers (`AbstractSchemaSerializer`) write each parameter, request body and response schema as JSON Schema for its matcher and for request and response validation. An OpenAPI 3.1 `types` array becomes `type`: one type as a string, several as a JSON Schema type array, and a list with `"null"` as a type array ending in `"null"` plus `nullable: true`, because the draft 7 validator ignores `nullable` (`NottableSchemaString` still reads such a list's other type to write a parameter value, and `nullable` to allow a blank one); a lone `"null"` is written with no `type`. A 3.1 boolean schema below a schema keyword, such as `additionalProperties: false`, `items: false`, `not: true` or a property's `false`, is written as that boolean, as swagger-core's own 3.1 serializer writes it. Converted as a bean it would be `{"booleanSchemaValue": false}`, which JSON Schema ignores as an unknown keyword, so a 3.1 `additionalProperties: false` allowed every property. swagger-parser also gives a boolean property schema `type: object`, so a property's `true` allowed only an object, and its `false` any object; the boolean wins over that type, as in swagger-core. Only OpenAPI 3.1 schemas (`getSpecVersion() == V31`) are walked, since 3.0 and Swagger 2 schemas cannot hold a boolean schema, so their writes cost no more than before; within a 3.1 schema only schema keywords are walked, so an `enum`, `const`, `default` or `example` value is written as given. A boolean schema at the top of a schema is still written as that object. The validator reads draft 7 unless a schema declares another `$schema`, while a 3.1 schema that declares none means 2020-12. So, unless a schema declares 2020-12, `items` and `additionalItems` beside `prefixItems`, and `contains` beside `minContains`, are written as before, with their whole subtree: draft 7 ignores `prefixItems` and `minContains`, so collapsing them would make `items: false` empty a tuple and `contains: false` refuse an array that `minContains: 0` allows. A schema that declares draft 4 to 7 is not walked at all: those drafts ignore `$ref` siblings, but swagger-parser has already merged them in, so their booleans would refuse what the declared draft allows. `unevaluatedProperties`, `unevaluatedItems` and `dependentSchemas` are written but checked only under a 2019-09 or 2020-12 `$schema`. Tuple enforcement is its own backlog unit (see `docs/plans/openapi-example-backlog.md`). `ExampleBuilder` agrees with the validator: `omittedFromExample` leaves out a property whose schema is `false`, `fromProperty` gives a `false` schema (such as `items: false`) no value, and an object that requires a `false` property gets none.

### MatchDifference

Collects per-field match failure details for debugging. Fields correspond to HTTP request properties:

`METHOD`, `PATH`, `PATH_PARAMETERS`, `QUERY_PARAMETERS`, `COOKIES`, `HEADERS`, `BODY`, `SECURE`, `PROTOCOL`, `CLIENT_CERTIFICATE`, `JWT`, `KEEP_ALIVE`, `OPERATION`, `OPENAPI`, `DNS_NAME`, `DNS_TYPE`, `DNS_CLASS`, `BINARY_BODY`

The "matched X/Y fields" closest-match log uses the total field count. OpenAPI fields (`OPERATION`, `OPENAPI`) are unused by non-OpenAPI matchers but still counted, which is imprecise but consistent.

### Schema problems

A JSON Schema failure is a list of `SchemaProblem`s (`org.mockserver.validator`), not text. Each problem has a `Kind` (`TYPE`, `REQUIRED`, `ENUM`, `NOT_ALLOWED`, `ONE_OF`, `NOT_JSON`, `UNDECIDED` and so on), the schema type (JSON or XML), the keyword, a location (`$.a.b`) and JSON pointer, what was expected and found, the `oneOf`/`anyOf` alternative it belongs to, a message and an optional hint. `SchemaProblemReport` renders them in the unchanged envelope (`N errors:` then one ` - location: message` line each), listing each line once, sorted by location with a combinator's summary before its alternatives, at most `MAX_PROBLEMS_SHOWN` (25), and counting the rest.

```mermaid
flowchart LR
    N["networknt Error
(keyword, paths, arguments, nodes)"] --> P["NetworkntSchemaProblems"]
    J["Jackson parse error"] --> S["SchemaProblems.notJson"]
    U["exception while validating"] --> S2["SchemaProblems.undecided"]
    P --> R["SchemaProblemReport"]
    S --> R
    S2 --> R
    R --> T["text(): N errors: / - lines"]
    R --> M["MatchDifference.getSchemaProblems"]
    M --> H["MismatchRemediation hint by kind"]
```

| Producer | Builds from | Notes |
|----------|-------------|-------|
| `NetworkntSchemaProblems` | each `com.networknt.schema.Error`'s keyword, instance and evaluation paths, arguments and schema/instance nodes; never its message text | Wording per keyword; `oneOf` gives a summary, `anyOf` gets one synthesised; batch 4's `maxJsonSchemaErrorCharacters` and `CappedErrorsExecutionContext` bounds still apply |
| `SchemaProblems.notJson` | the `JsonProcessingException` location and original message | Says where the document stops being JSON |
| `SchemaProblems.undecided` | the exception the validator threw | Plain words for a `$ref` that resolves to nothing, a blocked remote `$ref`, a bad `pattern`, deep nesting, anything else; never a class name |
| `ExpectationSchemaHints` | the problems for MockServer's own schemas only | The expectation hints (body shape, `specKey`, header and cookie shapes) that were substring rewrites of the message, and the closest alternative (below); a user's schema never gets them |

Found values pass through a redactor: `SchemaProblems.redactorFor(name)` hides the value of a header or query parameter with a default credential name (the `FixtureRedactor` defaults), and a cookie value, or a header, query or path parameter value whose name is not known, is always hidden. Only the default credential names are hidden. Other header and parameter values, such as `X-Auth-Token`, are shown as found, as before, except in OpenAPI parameter and response-header errors, which showed no value before. `redactSecretsInLog` masks the same default names and the body fields listed in `fixtureBodyRedactFields`. The OpenAPI request and response validators pass `JsonSchemaValidator.isValid(json, foundValues)` the same redactor for each parameter or response header (`HIDE_VALUES` for a cookie and for `Set-Cookie`); body validation shows found values. A hidden value's length is hidden too, and a not-JSON problem for a hidden value gives only its line and column, because Jackson's message quotes the token. A value longer than 80 characters is described by its length, never cut, so the explain scrubber's exact-value replacement still finds a secret. Locations, messages and listed `enum` values are capped (200 characters, 10 values). A header, parameter or cookie schema mismatch records one problem list located under the key name (`X-Count: expected an integer, found "zero"`), so the multimap does not add its own "subset match failed" line. Match differences carry the schema shortened by `SchemaProblems.abbreviateSchema` (200 characters) and not the body.

Nothing here runs on the success path: the matchers call `validateWithoutReport` unless the context records validation text, and problems are built only then.

#### Closest alternative (MockServer's own schemas)

A document rejected by one of MockServer's own schemas (the nine `JsonSchema*Validator`s that carry a type) reports only the errors of the `oneOf`/`anyOf` alternative it is closest to. `JsonSchemaValidator.report` sends those through `ExpectationSchemaHints.report`, which prunes the networknt errors before `NetworkntSchemaProblems` builds problems, then refines every problem built (its `Refinement` hook) before the report removes repeats and keeps the first 25, so the error count and the problems shown are the refined ones while every error is kept. Past the errors `CappedErrorsExecutionContext` keeps (`keptErrors`, 31,250 at the default `maxJsonSchemaErrorCharacters`), pruning cannot see the rest, and the report can be the unpruned one. A user's schema (type `null`, every matcher) takes the unchanged path, so matching pays nothing.

- **Grouping.** Each `oneOf[i]`/`anyOf[i]` step of an error's evaluation path, with the instance location at that step, names one alternative of one combinator applied to one value. Combinators are pruned outermost first. Each error's evaluation path is read once into arrays (its elements, its prefixes, the instance levels each element descends, where only `$ref`s remain), so the work grows with the path's length, not a power of it; `ExpectationSchemaClosestAlternativeTest` checks a request matcher of 160 nested `anyOf`s.
- **Distance.** Alternatives compare, in order, by errors at the alternative's own value (only `$ref` hops between the alternative and the keyword) that are a wrong value (`type`, `enum`, `const`, `false`), then unknown fields (`additionalProperties`) that are not a misspelling of a declared field, then missing required fields (other than one a misspelt field would supply), then misspelt fields. Errors inside the value are not compared, because nested alternatives are not yet pruned. All but the closest are dropped, along with an unmatched `oneOf` summary.
- **Ties.** If each tied alternative lacks one field, they become one problem (`add one of ...`; `the expectation has no action, add one of ...` for the expectation's root `anyOf`, so the action list always comes from `expectation.json`). If each is a single wrong type, the types merge into one problem. Otherwise a summary line says the problems listed belong to the K closest alternatives, and each one's problems are kept, each ending with the alternative it belongs to: `(as a request properties matcher)` from the alternative schema's `title`, read along the error's evaluation path through local `$ref`s, or `(alternative i of N)` when it has none. In a tie inside a tie, a problem names only its innermost alternative. The same problem in several tied alternatives is one line naming each (`... or ...`), and its text counts once towards `maxJsonSchemaErrorCharacters`, so labels never add to the error count. Problems at one location are listed in alternative order. A `oneOf` that matched several alternatives keeps only its summary.
- **Did you mean.** An unknown field names the declared field (read from the schema along the error's schema location) that is at most 1 to 3 edits away, ignoring case, and that the object does not already have. The hint replaces a "required field is missing" or "add one of" problem for the field it suggests. Names over 100 characters get no suggestion, so the work stays linear.
- **Verdicts.** Pruning can keep no errors at all: when each tied alternative lacks one field, every error is removed and only the `add one of` problem that refining adds remains. So if the pruned, refined report is valid while there were errors, `ExpectationSchemaHints.report` returns the unpruned report instead, and a document with errors is never reported valid. `ExpectationSchemaVerdictCorpusTest` checks over 1,500 documents against the verdicts and error counts recorded from the code before this change.

#### XML Schema problems

XML Schema errors use the same `SchemaProblem` model and report, with schema type `XML_SCHEMA`. `XmlSchemaProblems` (`validator.xmlschema`) builds them from the JDK's Xerces errors. Those errors have a line and column but no structured arguments, so each one is read against the English message template it was formatted from, by fixed text rather than a regex, so reading it takes time linear in the message. Each error becomes a plain sentence with the `cvc-*` code at the end, for example `line 1, column 28, <id>: expected a value of type integer, found "abc" (cvc-datatype-valid.1.2.1)`.

```mermaid
flowchart LR
    F["firstError: stops at the first error"] --> V{"valid?"}
    V -- "yes" --> OK["valid() singleton: nothing built"]
    V -- "no, serving or hint header" --> ONE["first error only, with a hint"]
    V -- "no, listsEveryError" --> ALL["report: every error, on the diagnostic pool"]
    ALL -- "timed out or failed" --> ONE
```

| Path | What it does |
|------|--------------|
| `XmlSchemaValidator.firstError` | The verdict. This is the same validation as before, with no error handler, so it stops at the first error. A valid document returns the `SchemaProblemReport.valid()` singleton, so a match builds nothing (`XmlSchemaMatcherCostTest`) |
| `XmlSchemaValidator.report` | Validates to the end with a collecting `ErrorHandler`. It keeps the first 25 distinct problems and counts the rest, and stops once it has counted 125 (`MAX_ERRORS_COUNTED`), saying `checking stopped after 125 errors, so there may be more`. That cap keeps it linear: Xerces's own work for each error grows with the depth of the element holding it, so listing every error of a document with an error at each of many nested levels would take time that grows with the square of the depth. It also stops, with a `CancellationException`, at the next error or block of the document read once its caller no longer wants the errors: the thread is interrupted, or the `stop` check passed to it says so (`XmlSchemaListingBoundsTest`). Expanding an internal entity reads no input and may raise no error, so it runs on to the JDK's entity limits before the listing can stop. It also stops after 500 error callbacks (`MAX_ERRORS_READ`), counting the repeats that are not counted as problems. Xerces reports a bad value twice (`cvc-datatype-valid` or a facet, then `cvc-type.3.1.3` or `cvc-attribute.3` at the same position), so the pair becomes one problem located at the element or attribute. Once it has found an error the document is invalid, even if the validator later throws. `isValid` returns this report's text |
| `XmlSchemaMatcher` | Decides with `firstError` under `regexMatchingTimeoutMillis`. It lists every error with `report` only for a context marked `MatchDifference.listEveryError()` whose limit on validation text has room. Only the diagnostics that show the whole difference text set it: explain and `explainUnmatched` (`RequestMatchExplainer.compareFields`), `debugMismatch`, and the closest-match search when the DEBUG closest-match diff log or `attachMismatchDiagnosticToResponse` wants it. The default hint header, the INFO closest-match field count and verification summaries never set it, because each listing is a second validation. The listing runs on `MatchingTimeoutExecutor.callDiagnosticWithTimeout`, a separate 4-thread pool. A call waits for a free thread within the timeout, and when the time passes it interrupts the listing, which also checks the same deadline itself and so stops soon after, logs a rate-limited WARN and records nothing, so it never takes a thread from matching and never changes a decided match. Otherwise, and when the listing does not finish, the first error is shown with a hint that there may be more. Without the collecting handler Xerces never sends the follow-up that names the element or attribute holding a bad value, so that first error may give only its line and column. `XmlSchemaDiagnosticPoolTest` checks that serving an unmatched request submits nothing to the pool |
| Timeout | Reported as `UNDECIDED`, in words that name `regexMatchingTimeoutMillis` |
| Security rejection | A fatal parser error that names an `accessExternalDTD` or `accessExternalSchema` restriction, or starts with a JDK `JAXP*` limit code such as the entity expansion limit, is `XML rejected for security`, kind `OTHER` with the restriction as its keyword, not `NOT_XML`. Only the parser's other fatal errors, which have no code, are `not well-formed XML`. The document is still invalid, as before |
| Invalid schema | The constructor collects every schema error, but rejects the schema if there is any, as stopping at the first did. It throws an `IllegalArgumentException`, so the control-plane request that set the schema is answered 400 with the message (`ControlPlaneFailureResponse`): `the XML schema is invalid, N errors:` plus the problems with their line and column. It no longer contains the whole schema. A schema file that cannot be opened is `cannot read the file "<path as written>", which does not exist or is not readable`. A schema nested deeply enough to overflow the stack (about 1,000 levels on a default stack) is `it is nested too deeply to check`; the `StackOverflowError` is not kept as the cause, so its trace does not flood the log, and the shared factory stays usable. Reasons MockServer words itself are shown whole; any other failure's message is escaped and cut to 200 characters. `HttpState.clear` and `retrieve` turn only a bad `type` or `format` value into a parameter error, so a schema error in their request matcher keeps its own message: a clear of expectations (`type=expectations`, `all` or none) and a retrieve of `active_expectations` answer 400 with it. A clear of the log and a retrieve of requests, request-responses, recorded expectations or logs build the matcher on the log's event thread, where the exception is swallowed, so they answer 200 with nothing cleared or returned (unchanged; follow-up FU-LOGMATCHER400) |
| Unreadable document | A document whose declared encoding the JDK cannot read is `cannot read the XML, because the encoding it declares, "x-unknown", is not supported`, kind `NOT_XML` with keyword `encoding`, and gets its own remediation hint. Any other I/O failure is `cannot read the XML: ...`; only the parser's own fatal errors are `not well-formed XML` |

A message formatted for another JVM locale fits no template, so it is shown as Xerces wrote it, escaped and cut to 200 characters, with its code. Found values are quoted, and a value longer than 80 characters is described by its length. Lists of expected elements or allowed values stop at 10. `XmlSchemaVerdictDifferentialTest` checks the verdict of every path, and the matcher in every kind of context, negated or not, against validation that stops at the first error, over a corpus of documents and schemas. `XmlSchemaProblemWordingTest` pins the wording.

## Codec Layer

The codec package bridges Netty's HTTP objects and MockServer's domain model:

```mermaid
graph LR
    subgraph "Server-side (inbound)"
        NR[Netty FullHttpRequest] -->|decode| MR[MockServer HttpRequest]
        MResp[MockServer HttpResponse] -->|encode| NResp[Netty FullHttpResponse]
    end

    subgraph "Client-side (forwarding)"
        MR2[MockServer HttpRequest] -->|encode| NR2[Netty FullHttpRequest]
        NResp2[Netty FullHttpResponse] -->|decode| MResp2[MockServer HttpResponse]
    end
```

| Codec | Direction | Conversion |
|-------|-----------|------------|
| `MockServerHttpServerCodec` | Server pipeline | Combines request decoder + response encoder |
| `MockServerHttpClientCodec` | Client pipeline | Combines response decoder + request encoder |
| `BodyDecoderEncoder` | Both | Body ↔ ByteBuf conversion |
| `ExpandedParameterDecoder` | Inbound | Query/form parameter parsing (OpenAPI styles) |
| `PathParametersDecoder` | Inbound | URL path parameter extraction |

### OpenAPI Parameter Styles

`ExpandedParameterDecoder` handles 13 OpenAPI parameter serialization styles: `SIMPLE`, `SIMPLE_EXPLODED`, `LABEL`, `LABEL_EXPLODED`, `MATRIX`, `MATRIX_EXPLODED`, `FORM`, `FORM_EXPLODED`, `SPACE_DELIMITED`, `SPACE_DELIMITED_EXPLODED`, `PIPE_DELIMITED`, `PIPE_DELIMITED_EXPLODED`, `DEEP_OBJECT`.

**Form parameter limit.** `retrieveFormParameters` decodes a url-encoded form body into at most `ExpandedParameterDecoder.MAX_FORM_PARAMETERS` (1,000) parameters, each value of a repeated name counting as one; the template `request.formData` uses the same constant. Netty's `QueryStringDecoder` is asked for one more than the limit, so it stops early, and a body that reaches it returns `null`. `ParameterStringMatcher` treats `null` as no match (inverted by `not`, as `MultipartMatcher` treats an undecodable body), and `JsonSchemaBodyDecoder.convertToJson` leaves the body unconverted, so no JSON Schema matches it. The values a delimited parameter style splits a value into count too: `splitFormParameters` and `JsonSchemaBodyDecoder.splitParameters` split with `splitOnDelimiter(..., maxValues)`, which splits with a limit (`String.split(regex, n)`, trailing empty strings then removed as `split(regex)` does) and returns `null` past it, and an over-limit result is handled as above. Query and path parameters split without a limit, bounded by the request line. The built-in OIDC (token, introspection, revocation, device authorization) and SAML (SSO, SLO) endpoints read their form bodies with `UrlEncodedFormBody`, which stops at the same limit; over it they answer `400` (`invalid_request` for OIDC). The `WARN` carries the request's correlation id and is logged once per request: `BodySource.warnOnce` records it in the request's `ConvertedBodyType.FORM_PARAMETER_LIMIT_WARNING` cache slot, which `withBody` clears. A body within the limit is decoded as before. The decoded map's values are counted only for a body longer than 2,000 characters, the shortest that can hold 1,001 parameters, and the split reads the running total from `KeysToMultiValues.valueCount()`, the size of its flat store, so a form match within the limit adds no allocation (`FormParameterSplitCostTest`). The limit is a constant with no configuration property.

## Serialization

### Architecture

Three serialization layers:

1. **Top-level serializers**: Public API for JSON (de)serialization (`ExpectationSerializer`, `HttpRequestSerializer`, etc.)
2. **DTO layer** (`serialization/model/`): Data Transfer Objects mirroring domain objects, each with a `buildObject()` method
3. **Custom Jackson modules** (`serialization/serializers/`, `serialization/deserializers/`): Type-specific JSON handling

### ObjectMapperFactory

Central registry configuring Jackson `ObjectMapper` with all custom serializers, deserializers, and modules. Used by all serialization operations.

### Java Code Serializers

`serialization/java/` package generates Java client API code from domain objects (e.g., `ExpectationToJavaSerializer` produces Java code that recreates an expectation programmatically: `client.when(...).respond(...)` for one action, or `client.upsert(new Expectation(...).thenRespond(...).thenForward(...))` with `.withPrimary(true)` on the primary action when there is more than one, or when the action is a forward-validate, which `when(...)` has no terminal for; the upsert form is also used for a rate limit, which `ForwardChainExpectation` has no setter for, and for steps with no top-level action). Every action type has a serializer, as do before and after actions and the expectation-level `id` (written when set; the server assigns one to every active expectation when it is added, so retrieved active expectations carry theirs, while recorded expectations are written with `new ExpectationToJavaSerializer(false)` and never carry one, since a recording gets an id only if something such as a JSON retrieve asks for it), `chaos`, `rateLimit`, `steps`, `crossProtocolScenarios` and `capture`; the newer ones (SSE, LLM, WebSocket, gRPC, binary, DNS, forward-validate, forward-with-fallback, after actions) are written through the package-private `FluentJavaBuilder`, which emits a call only for a value that is set and writes enum constants fully qualified. Object callbacks cannot be generated and are marked with a `NOT POSSIBLE` comment. `GeneratedJavaCodeRoundTripTest` (mockserver-client-java) compiles and runs the generated code against a capturing client and compares the submitted expectation's JSON with the original's.

## OpenAPI

### Processing Pipeline

```mermaid
flowchart LR
    SPEC["OpenAPI Spec
URL, file, or inline"] --> PARSER["OpenAPIParser
Swagger Parser + LRU cache"]
    PARSER --> CONV["OpenAPIConverter
Spec → Expectations"]
    CONV --> EXP[Expectation[]]
    
    CONV --> EB["ExampleBuilder
Schema → example values"]
    EB --> RESP[Example HttpResponse]
```

`OpenAPIConverter` creates one `Expectation` per operation, with an `OpenAPIDefinition` matcher and an example `HttpResponse` built from the spec's response schemas, headers, and examples. Both path operations and webhook operations (OAS 3.1 `webhooks` top-level key) are included.

`OpenAPIConverter.buildExampleRequests(...)` is a separate, additive entry point that returns, per operation, a concrete example `HttpRequest` (keyed by `operationId`) with example `path`, `query`, `header`, and `cookie` parameter values plus a request body where the operation declares one. Unlike `buildExpectations(...)` — whose request side is always an `OpenAPIDefinition` matcher that carries no concrete parameter values — these realised example requests are intended for documentation, preview, replay seeding, and client/contract-test scaffolding. The parameter example-value logic (parameter `example`/`examples` → schema `const` (OpenAPI 3.1) → schema `default` → first non-null schema `enum` member (a parameter whose members are all `null` is left out) → generated sample → `"example"` fallback for required parameters) lives in the shared `OpenApiParameterExamples` helper, reused by the converter and the `OpenApiContractTest`/`OpenApiResiliencyTest` harnesses.

#### Parameter styles in example requests

An `array` or `object` value is written with the parameter's `style` and `explode`, defaulting as the OpenAPI specification does (`form` for query and cookie, `simple` for path and header), the way `OpenApiStyleParameterDeserializer` reads it back:

- an exploded `form` array as `ids=1&ids=2`, a non-exploded one as `ids=1,2`;
- a non-exploded `spaceDelimited` or `pipeDelimited` array joined by a space or `|` (exploded, it repeats the parameter as `form` does);
- a `deepObject` as `filter[min]=1`, and an exploded `form` object as one query parameter per property;
- a path value with its `label` (`.1,2`) or `matrix` (`;ids=1,2`) prefix;
- a header or cookie as one comma-separated value (`R,100,G,200`, or `R=100,G=200` when exploded).

An optional parameter whose array or object is empty, such as `default: []`, is left out; a required one gets the specification's empty form (`;p` for `matrix`, `.` for `label`, nothing for `simple`, `ids=` for a query parameter). A nested array or object inside such a value, which no style defines, is written as JSON, as is a parameter described by `content` instead of `schema`. `getParameterExampleValue` still returns an array or object value as JSON. A scalar is written as its text, without a `label` or `matrix` prefix. The examples cover webhook operations too, under the `/webhook:<name>` path their expectations match, so the keys are the operation ids of `buildExpectations(...)`. When the request body's schema generates nothing (a bare `type: object`), the media type's author `example` or first `examples` entry is used instead. A schema that generates a body still wins over the author example here, unlike the response side and `OpenApiContractTest`, which use the author example first.

#### Percent-encoding of path, header and cookie items

In a path, header or cookie, each item, key and value is percent-encoded first (`OpenApiParameterExamples.percentEncode`), so a separator inside one stays inside it: an item `a,b` is sent as `a%2Cb` and a `/` as `%2F`. The style's own separators are encoded even where RFC 6570 would leave them (it leaves the unreserved `.`), so the joined value always splits back unambiguously. Query values are not encoded here, because `HttpRequest` holds them decoded and the request encoder encodes the whole value.

| Location | Kept | Encoded as UTF-8 `%XX` |
|---|---|---|
| every location | ASCII letters, digits, `- . _ ~` | whatever the location row does not keep |
| path | `: @ ! $ & ' ( ) * +` (a segment allows them and no style uses them) | `, ; = / ? # % [ ] " < > \ ^` `` ` `` `{ \| }`, space, controls, non-ASCII |
| path, exploded `label` | as for path | also `.` |
| path, `allowReserved: true` | also `, ; =` and valid `%XX` escapes (OpenAPI 3.2) | `/ ? #` and the rest |
| header | space and visible ASCII except `%` `,` | `%` `,`, controls, non-ASCII; `=` only in an exploded object |
| cookie | visible ASCII except `%` `,` `;` `"` `\` | those, space, controls, non-ASCII; `=` only in an exploded object |

#### Reading the items back

Each item, key and value is decoded once it is split off, with the lenient `PercentDecoding.decode`. A malformed escape such as `50%`, bytes that are not UTF-8, or a lone surrogate leave the token as it is, and only ASCII `[0-9A-Fa-f]` count as hex digits.

- **Request validation:** `OpenApiStyleParameterDeserializer` decodes path, header and cookie parameters before the schema check. This covers the validation proxy, `validateRequests` and the traffic validator.
- **Expectation matching (data plane):** `ExpandedParameterDecoder.splitPathParameters` splits and decodes a path parameter whose matcher name has the `array` or `object` schema type. `HttpRequestsPropertiesMatcher` gives an OpenAPI path parameter that type from `OpenApiSchemaTypes.primaryType`: the schema's `type`, or the first non-null member of an OpenAPI 3.1 `types`. Request validation uses the same helper, and every other parameter location gets its type the same way (a query, header or cookie parameter defined with `content` gets none, so it is read whole and never split and decoded; request validation only checks such a parameter is present. A path one keeps the type it had before, so its data-plane matching does not change; `extractPathParameters` splits every path parameter on `,` anyway), so a 3.1 `deepObject` or `form` object query is rebuilt and matched as a 3.0 one is. A `form` object query that an earlier match already rebuilt into one JSON object is left as it is, so matching the same request again gives the same result. For those path parameters, `PathParametersDecoder.extractPathParameters` takes the values from the request's path again rather than merging them with values a previous match wrote back, so matching the same request twice gives the same result. A successful match writes the decoded items back onto the request, which is what response templates and callbacks see in `request.pathParameters`.
- **Verification and retrieval (control plane):** a verification, retrieval or clear with an `OpenAPIDefinition` matches recorded requests with the control-plane matcher, which never split path parameters before. For a request or expectation with a literal path (no `{name}` template) it now runs `ExpandedParameterDecoder.splitPercentDecodedPathParameters`, which splits, decodes and rebuilds only those `array` and `object` parameters, exactly as the data plane did. The two planes therefore read a recorded request the same way, whether or not a data-plane match ever ran on it. That covers a request that was proxied or matched no expectation, which the alternative (keeping the old merge on the control plane) would read differently. An expectation whose path is still a template keeps the old merge and is not split. Retrieving or clearing active expectations with an `OpenAPIDefinition` therefore also finds a literal-path expectation whose object path parameter fits the spec, as it already did for a scalar parameter.
- **Array items of a primitive type:** `NottableSchemaString` writes the items of a path or query array as a JSON array before the schema check. When the array schema's `items` type is `integer`, `number` or `boolean` (the first non-null member of a 3.1 `type` list), an item that spells such a value is written unquoted, through `OpenApiSchemaTypes.scalarJson`, which request validation uses too; any other item stays a JSON string. A string-item array is written as before.
- **Headers and cookies:** for an OpenAPI header or cookie whose matcher name has the `array` or `object` schema type, `ExpandedParameterDecoder.splitHeaders` and `splitCookies` split the value on every `,` (keeping empty items, as request validation does) and percent-decode each item, key and value. A header array becomes its items, which the `MATCHING_KEY` match checks as one list; a header object, and a cookie array or object, becomes one JSON value, as a cookie has a single value. An object is exploded (`k=v`) when its style is (`simple` with `explode: true`, or a cookie's default `form`), else alternating (`k,v`). Both run on a copy, so the request is logged, forwarded and templated as received. `HttpRequestPropertiesMatcher.Compiled` records at build time whether any header or cookie needs this, so every other expectation pays one field read.
- **Query on a copy:** when an expectation has a styled query parameter with a schema type (an OpenAPI one), `HttpRequestPropertiesMatcher` splits a copy of the request's query (`Compiled.splitsQueryOnACopy`) and a data-plane match puts the copy on the request only when the whole request matches, as it does for path parameters. A failed OpenAPI match therefore no longer rewrites the query that later expectations see; before, the split was written onto the request before the query was checked. A styled query parameter without a schema type is still split in place, so other expectations cost what they did.
- **Control plane:** a verification, retrieval or clear keeps the `MATCHING_KEY` style of the definition's path parameters when it copies them (`Parameters.clone()` drops it), so an array path parameter is checked as one list, as on the data plane. It reads a recorded request's query split on a copy, as the data plane does, and if that does not match, as received, as it did before; the log keeps the request as received.
- **Object property types:** a rebuilt object writes a property whose schema type is `integer`, `number` or `boolean` unquoted when the value spells one (`NottableSchemaString.primitivePropertyType`), for path, query, header and cookie objects alike; other properties stay JSON strings.
- **Other path parameters:** a path parameter without an `array` or `object` schema type is matched as sent. When such a parameter matches a request that an OpenAPI match already decoded, a value that is the decoding of a raw token from the path is replaced by that raw token. For a comma-separated array (the default and `simple` styles) the list therefore holds only the values as sent. For `label` and `matrix` exploded arrays and objects, the data plane wrote back items split differently from the raw token. Those stay alongside the raw token, as they already did before percent-encoding.

#### WAR deployment

The round trip holds on Netty, which keeps the request path as received. Under the WAR deployment the servlet container decodes the path before MockServer sees it. Tomcat 11, the container the WAR tests use, rejects a path holding `%2F` with `400`; its connector's default is `encodedSolidusHandling="reject"`, and the WAR tests do not change it. `a%2Cb,c` arrives as `a,b,c`, so an escaped separator cannot be told apart, and an item whose own text is `%41`, sent as `%2541`, arrives as `%41` and is decoded again to `A`.

#### Example validity corpus

`ExampleValidityCorpusTest` (mockserver-core) generates the example request and response of every operation of every OpenAPI document in the repository (module resources, `examples/`, `test-fixtures/`, MockServer's own spec, and the one-keyword-per-operation `openapi_example_validity_constraints.yaml`), in default and realistic mode, and validates each with `OpenAPIRequestValidator` and `OpenAPIResponseValidator`. A response with no body where the spec declares one counts as invalid, because the response validator accepts a blank body. A document with a `$ref` that is not local fails the test, so it never fetches anything. The ones known to be invalid are listed with a cause in `ExampleValidityCorpusTest.ledger`; the test fails on a new invalid example and on a ledger entry that is now valid, so a generator or validator fix must remove its entries. A listed example is only checked for still being invalid, so a new error in it goes unnoticed, except for the causes whose errors are stable schema messages (the `CONSTRAINT_*` causes, `VALIDATOR_READ_WRITE_ONLY`, `RESPONSE_BODY_MISSING`, `COMBINATOR_MEMBER_NOT_REQUIRED_ONLY` and `SPEC_EXAMPLE_INVALID`): their entries carry a fingerprint of each error's location and schema keyword, and any change to it fails the test. The keyword comes from MockServer's own schema-problem wording (`required field is missing`, `expected an integer, found ...` and so on), falling back to json-schema-validator's English `jsv-messages.properties` templates for the keywords whose message MockServer keeps, and a `type` error keeps the type found and expected (`type string->integer`). The fingerprint therefore survives a reworded message or a changed number, assuming the English locale the surefire argLine sets (`-Duser.language=en`); the test fails fast in any other locale. The validators get a logger that drops events, because they log every expected exception, such as an unresolvable `$ref`, with its stack trace.

### Load Problems

`OpenAPILoadProblems` turns swagger-parser's messages into problems grouped by kind (syntax error, unreadable location, unresolved or mistyped `$ref`, wrong value type, missing field, duplicate value, invalid path, unexpected field, other), each with a hint for common causes. swagger-parser names locations as dotted paths (`paths.'/pets'(get).responses.200`); these are converted best-effort to JSON pointers (`#/paths/~1pets/get/responses/200`). A missing field points at its parent object, and a parameter problem stops at the `parameters` array because swagger-parser gives no index. Syntax errors are located by the last `line N, column M` in the YAML or JSON parser's message (the problem mark, not the context mark).

`OpenAPIParser` uses it on the load path only: when swagger-parser returns no `OpenAPI`, the `IllegalArgumentException` reads `Unable to load API spec, <N> problem(s) found:` followed by the groups, so every caller keeps its existing status code (400 for the control-plane endpoints). When it returns a usable `OpenAPI` with messages, which were previously discarded, the spec still loads and the groups are logged once per parse at `WARN` (not on parse-cache hits). The parse cache holds the problems with the parsed spec (`OpenAPIParser.LoadedSpec`), so `HttpState.addOpenAPI(...)` reports them on every import, including a cache hit: `PUT /mockserver/openapi` counts them in the `x-mockserver-openapi-load-problems` header of its 201 and, with `?includeLoadProblems=true`, answers `{"expectations": [...], "loadProblems": [...]}` instead of the bare expectation array; the MCP tool `create_expectation_from_openapi` returns at most 50 of them as `loadProblems` (with `loadProblemsNotShown` counting the rest), and the dashboard's OpenAPI import lists them. A JSON Schema that `JsonSchemaResponseSynthesizer` wraps in an OpenAPI 3.0 document (`generateFromSchema`) is parsed through `buildOpenAPIForInlineJsonSchema` instead: valid JSON Schema such as `$schema`, `const` or a list of types breaks OpenAPI 3.0 rules, and the user loaded no spec, so its problems are logged at `DEBUG` with wording that names the inline schema. Those parses are kept in their own cache, apart from the spec parse cache and bounded by the schemas' total text length as well as by count (see [memory-management.md](memory-management.md#parsed-schema-caches)), so the same text loaded as a spec still warns. A `completion.generate` `outputSchema` template build parses its schema without either cache. swagger-parser does not check every rule; for example it does not reject an unknown schema `type` name.

### OpenAPI size limits

**Outcome.** A loaded spec may grow only in proportion to its own size: what its YAML aliases and OpenAPI 3.1 `$ref` resolution build, the work of combining its `allOf` / `anyOf` / `oneOf` schemas, what request matchers write, and each schema the validators write are each capped at the larger of a growth factor times the spec's size and `minOpenAPIGrowthCharacters` (default 2,000,000; 16 times that for YAML aliases, whose copies are weighted by the heap they take). The specs one control-plane request loads share one matcher limit. A load is also refused once it has used more than `maxOpenAPILoadCpuSeconds` (default 120) of CPU time on its thread. A spec over a limit fails to load with `Unable to load API spec, ...` naming the property to raise (`400` on the control plane).

| Limit | Bounds | Property (default) | Where |
|-------|--------|--------------------|-------|
| Reference growth | characters of the objects OpenAPI 3.1 resolution builds or keeps (fragments it reads, copies it uses, the text it keeps of copies it takes), documents it loads included; 16 times that for its work, each copy it takes, each use of a resolved schema and each schema comparison counted, with 12 characters more (`SCHEMA_WORK_CHARACTERS`) for each schema object in each use of a resolved schema; copies and comparisons count their characters only | `maxOpenAPIReferenceGrowth` (64) | `OpenAPI31ResolutionBudget` |
| YAML aliases | what each YAML document's aliases expand to, each copy weighted by the heap it takes, and the mappings and sequences | reference growth, its minimum 16 times `minOpenAPIGrowthCharacters`; swagger-parser's `maxYamlReferences` (10,000,000) | `OpenAPIYamlCheck` |
| Combining | paths through the combined schemas below every `allOf` / `anyOf` / `oneOf` schema | reference growth | `OpenAPICombinatorCheck` |
| Schema growth | schema text all the spec's request matchers write | `maxOpenAPISchemaGrowth` (64) | `OpenAPISchemaExpansion` |
| Request total | schema text the matchers of every spec one control-plane request loads write together | `maxOpenAPISchemaGrowth` times their combined size | `OpenAPIRequestMatcherTotal` |
| Validation write | each schema written to validate a request or response | the schema growth limit | `OpenAPISchemaText` |
| Load CPU time | CPU time the whole load uses on its thread, checked where resolution counts its work, before each `$id` search, inside each search and as 3.0 / Swagger 2 schemas are fully resolved | `maxOpenAPILoadCpuSeconds` (120; 0 for none) | `OpenAPILoadCpuLimit` |

**Reference growth.** `OpenAPI31ResolutionBudget` installs a dereferencer ahead of swagger-parser's 3.1 one that resolves exactly as it does, but on a thread parsing through `OpenAPIParser` counts the characters of the objects it builds, every fragment it reads and every copy it uses, against the limit, and those plus the text of every copy it takes and every further use of an object it has already resolved against `WORK_FACTOR` (16) times the limit. It also replaces the set of schemas the traverser is inside of with one that keeps `HashSet`'s behaviour, each schema filed under its hash when added, but counts every comparison it makes, as the characters the compared schema writes (measured once per schema). Each use of a resolved schema is charged its characters plus `SCHEMA_WORK_CHARACTERS` (12) for each schema object in it, because every later step builds, hashes and compares each use field by field, which costs far more than writing the few characters a small schema writes; without it a spec of many small schemas could do far more work than its characters allow. 12 keeps every baseline shape loading: it matches the uncharged resolution on all 255 shapes tested, including those refused only by the matcher limit before (for example 150 uses of an `anyOf` of 400 near-empty schemas), and leaves a margin below 16, which refused two of them. Comparisons pile up because a schema resolved in place while inside it can no longer be removed, so identical wrapped `$ref`s pile up under one hash and each later one is compared with all of them. swagger-parser takes a copy of each object it resolves, by writing it as JSON, for later uses of an equal object, and hands each of those uses the same copy, so the resolved document holds it once per use and every later step walks it again. The copy's text is kept and built into objects only when one is first looked up, as most never are; it is the same copy swagger-parser would have built at once. Each object in it (a schema, an example, a map) is written as a separate segment, with a marker in its place in the text that holds it, and a segment is kept once however many copies hold the same text, so the copies of distinct objects that each hold the same resolved object keep its text once; a segment under 64 characters stays inline. One generator and one buffer write a whole copy, each segment cut from the buffer once it ends, so a small object costs no more to copy than its characters. The segments and copy text kept count against the limit. The spec's size is the root document plus every document a `$ref` loads, each counted as read and every time it is read, since each read keeps its own tree (what the documents' aliases may add together, below, counts each distinct content once); the root counts the smaller of that and what it writes out, so YAML aliases, which write out in full wherever they are used, never raise it. Referenced documents are read through swagger-parser's own loader (so `SpecFetchGuard` still applies), checked with the YAML limits, then built with the same `ReferenceVisitor.deserializeIntoTree` swagger-parser uses. A document past SnakeYAML's default limit of 50 aliases to collections is handed back as `{`, so the reference is left unresolved as swagger-parser leaves it; a document that fails to build for any other reason is handed back as read, so swagger-parser fails on it as before. Neither adds to the spec's size. Past either limit, resolution stops: every further schema and use gets an empty object, and the parse is refused once it returns. The objects limit counts characters, not objects, so padding a spec, with one long string for example, raises it as much as schemas would. Spent on many small schemas, each character kept builds tens of bytes of objects, so at the default factor of 64 resolving an OpenAPI 3.1 spec can need up to about 2 KB of heap per character of its documents, the documents its `$ref`s load included: about 2 GB for a 1 MB spec. The time it takes is mostly bounded the same way, in proportion to its documents' characters: about 8 s of CPU per MB of them for a spec whose resolved schemas use large examples, and **about 30 s of CPU per MB (25 to 30 s for specs of 30 KB to 860 KB) for a spec of many small schemas used many times**, 0.37 to 0.65 of the time resolution without the per-schema charge takes on the same shapes (about two-fifths for most); a spec under the `minOpenAPIGrowthCharacters` floor costs at most about 1 s (thread CPU time, JDK 17, measured on one machine). **`$ref`s to documents not yet read are not bounded by the work limit.** Before reading each such document, swagger-parser's `IdsTraverser` searches the whole spec for a schema whose `$id` names it, hashing each object it visits and copying each schema; a missing document is looked up twice (the resolved URI, then `toBaseURI(ref)`). That search is not counted, so the cost grows with the number of such `$ref`s times the size of the spec, and much faster when they are nested under schemas the search hashes again at every level. Measured on master before `maxOpenAPILoadCpuSeconds` (thread CPU, JDK 17, one loaded laptop): a 114 KB `oneOf` of 2,000 `$ref`s to missing documents used 1,000 times took 13 to 15 s before the work limit refused it, and 4,000 of them (188 KB) about 47 s; with a schema with an `$id` beside them, `oneOf`s nested 50 deep, each of 80 such `$ref`s (112 KB), took 799 s, and callbacks nested 150 deep, `oneOf`s nested 200 deep and a `oneOf` of 20,000 had not finished after 900 s. No way was found to make the search cheap without changing which specs load or how their references resolve, so the load's CPU time is limited instead; see Load CPU time below. The work runs on the thread of the control-plane request that loads the spec. The Docker images cap the heap at 45% of the container's memory (`-XX:MaxRAMPercentage=45.0`). Where the heap is smaller than the specs clients may send need, lower `maxOpenAPIReferenceGrowth` or limit the size of those specs. An allowance counted in nodes would not remove this: padding with a long array of small values raises a node count faster than a character count. 3.0 and Swagger 2 resolution shares the objects a `$ref` names instead of copying them, so reuse through `$ref`s shows up when schemas are written out, which the schema growth limit bounds. What a YAML alias names is copied in every version, and only the YAML alias limits below bound it.

**Load CPU time.** `OpenAPILoadCpuLimit` limits the CPU time one load uses on its thread to `maxOpenAPILoadCpuSeconds` (default 120, `0` for none), counted from the start of `OpenAPI31ResolutionBudget.whileParsing`, which every load goes through (`OpenAPIParser.parseOpenAPI`: control-plane `PUT`s, expectations and matchers, imports, initialization files, MCP tools). It is checked only where work already happens: every `charge` of the 3.1 budget, the set of schemas the 3.1 traverser is inside of, each lookup of a resolved object and each schema traversed; before each `$id` search, with the clock read whatever the sampling; inside each search, since one search walks, hashes and copies the whole spec as resolved so far and grows with it (up to 2.6 s each within the first 20 s of the shapes above): at each object it visits and each copy it takes (`TimedIdSearch`, a subclass of swagger-parser's `IdsTraverser` whose only change is the check, so it records the same `$id`s); and for every version as swagger-parser fully resolves each schema (`CheckedOpenAPIV3Parser.TimedResolver`) and as a 3.0 or Swagger 2 resolver looks up or builds a referenced document (`CheckedDocuments`, `ChargedReferences`). A check is a decrement; every 16th check reads `System.nanoTime()` (about 10 ns), and the thread's CPU clock (`ThreadMXBean.getCurrentThreadCpuTime()`, about 0.5 µs on macOS, less on Linux) is read only once 10 ms of wall time have passed since it was last read. Wall time decides only when to look, never whether to refuse, so a busy machine, a GC pause or waiting for a referenced document never refuses a spec. GitHub's 3.1 spec (14.8 MB) makes about 370,000 checks and 190 CPU-clock reads in a 4.2 s load, well under 1 ms in all; the Kubernetes 3.1 spec about 230,000 and 140. Past the limit, a 3.1 load stops as past the size limits (every further schema and use gets an empty object, no further document is searched for or read, a search in progress stops at the next object it visits), and a 3.0 or Swagger 2 load stops at the next schema; the spec is refused with `Unable to load API spec, loading it used more than maxOpenAPILoadCpuSeconds (120) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it`. The limit is read only when a parse runs and is not part of the parsed-spec cache key, so a cache hit costs no more than before and a spec loaded under one limit is served under another. A refused load caches nothing and releases the parsed-spec cache's single-flight entry as any failed load does. `OpenAPILoadRefusals` (`OpenAPIParser.LOAD_REFUSALS`) then remembers the refusal for 60 s from when it was made, so a caller that was waiting on the load, or asks for the same spec later, is refused at once with the same message rather than loading the spec again; before, N callers waiting on one refused spec loaded it one after another, each up to the limit, and `validateProxyOpenAPISpec` reloaded a refused spec up to three times per proxied request. The check runs inside the cache's compute function, so only after a miss, and a cache hit costs nothing more (`ParsedSchemaCacheHitCostTest`). A remembered refusal applies only to a caller whose own `maxOpenAPILoadCpuSeconds` equals the limit it was made under and whose key is otherwise equal (the expansion limits, `forwardProxyBlockPrivateNetworks`, the host lists, spec load or inline schema), so raising, lowering or turning off the limit loads the spec at once. Only a refusal for CPU time is remembered (an `IllegalArgumentException` whose cause is `OpenAPILoadCpuLimit.OutOfCpuTime`): never a size refusal, a parse error, or a failure to read or fetch a document, which may heal. An entry keeps a SHA-256 digest of the spec text, computed in 8 KB chunks, never the text; it is indexed by the key's hash, so a load whose hash no refusal shares computes no digest. At most 256 entries of a fixed size (about 200 bytes each) are kept, the oldest dropped first. `OpenAPIParser.clearCache(spec)`, which a `PUT /mockserver/openapi` of a spec URL and the initialization loader call before loading, forgets each refusal of that spec too, so re-importing a URL or file loads it again; an inline spec that changes is a different key. A file or URL whose content changed is otherwise still refused until its 60 s pass on every path that does not call `clearCache` (expectations and request matchers that name it, `validateProxyOpenAPISpec`, MCP tools), which is milder than the parsed-spec cache serving a stale parse of it for up to 30 minutes. Each `forget` also increments a counter that a load reads when it starts: a load under way when any spec is forgotten records no refusal, and a refusal is handed out only if no `forget` ran while it was looked up, so a re-import that joins a refused load of the old content loads the fixed content. Expiry is measured on `System.nanoTime()`, so a wall-clock step does not move it. `OpenAPILoadRefusalsTest` covers each rule with a test clock and a counting loader; `OpenAPILoadCpuLimitTest` proves a caller waiting on a refused load, and a later one, are refused without reading their clocks. A large spec can approach the limit legitimately: the Kubernetes 3.1 spec with one `$id` and 20 `$ref`s to missing documents took 75.6 s of CPU on a laptop, against 4.5 s without them. Measured with the clock read at every check, the longest stretch between two checks on the slowest shapes above was about 170 ms (swagger-parser's parse of the 115 KB spec, before resolution starts), and the longest between two CPU-clock reads about 550 ms; with a 5 s limit those shapes were refused after 5.15 to 5.35 s of CPU. A spec within the limit resolves exactly as before: the 41 repository specs, GitHub's 3.1 spec, the Kubernetes 3.0 and 3.1 specs and the generated shapes give byte-identical results with and without the change. Where the JVM cannot measure a thread's CPU time (`isCurrentThreadCpuTimeSupported()` false, or `getCurrentThreadCpuTime()` returning -1 because it is turned off) the limit does not apply, and a WARN says so once per JVM. `OpenAPILoadCpuLimitTest` checks every path with a clock set for the test thread (`OpenAPILoadCpuLimit.TEST_CLOCK`), and refuses the 50-deep shape with a real 1 s limit.

**YAML aliases.** `OpenAPIYamlCheck` works out from the parser events what each document's aliases expand it to, before swagger-parser builds it. swagger-parser builds what an alias copies several times over: SnakeYAML's objects, the JSON text it writes them as (`readYamlTree`), the tree it reads back and the model or extension built from that, so a copy is weighted by about the bytes of heap it takes rather than by its characters. Each mapping or sequence an alias copies counts as `COPIED_COLLECTION_CHARACTERS` (512), each scalar, key or value, as `COPIED_SCALAR_CHARACTERS` (64) and each of its characters `COPIED_CHARACTER_WEIGHT` (4) times, a character counted as often as `OpenAPIYamlCheck.copiedLength` says: as many times as Jackson writes it inside a JSON string (twice for a quote, a backslash or a control character with a short escape, six times for any other control character) and once more above U+00FF, which takes two bytes rather than one; what the document writes itself still counts once per character. Because a character the document writes takes tens of bytes once built, the alias limits (`OpenAPIExpansionLimits.aliasLimit`) raise the minimum to `MINIMUM_FACTOR` (16) times `minOpenAPIGrowthCharacters`, 32,000,000 by default, which is about the heap the 2,000,000-character minimum allowed before copies were weighted this way; the growth factor is unchanged, so a large document's aliases may add about `maxOpenAPIReferenceGrowth` bytes of heap per character of it. Each document is checked against its own limit, and `CheckedOpenAPIV3Parser.countExpansion` adds what every document of one parse expands to (a referenced document in full the first time its content is read and, on each further read of the same content, what its aliases add; the spec document once however many readers read it) and refuses the spec once the total passes the reference growth limit of all the documents' characters, each document's characters counted once per distinct content (length and hash) however many addresses it is read under, so `minOpenAPIGrowthCharacters` is allowed once per parse, not once per document. swagger-parser's `ResolverCache.loadRef` builds a referenced document again, whole, for every distinct `$ref` string into it, and keeps only the part the reference names, so the resolver cache's store of what it built (`canonicalResolutionCache`, `resolutionCache` for Swagger 2) is replaced too. Each build after a document's first, which its read has paid for, charges to the same total what the kept part weighs written as JSON, each object, array, name and character in it weighted as the read check weighs a copy, though not each value, as a list of small values takes little heap (`OpenAPI31ResolutionBudget.weightedCharacters`), at most the document's alias growth (`Expansion.aliasGrowth`, what its aliases add), so a document without aliases is never charged again and a shared components document whose schemas merge one anchor is charged only each schema's share. The document built again to find the part is temporary and not charged. A reference into the spec document itself (`putIfAbsent`) builds nothing more and is not charged. Measured as the smallest `-Xmx` that loads the largest copies the default limits allow, a copy takes from about 0.2 bytes of heap per weighted character (copied empty mappings) to about 1.9 (a copied string of ASCII or escaped characters holding a single character above U+00FF: one such character makes every character of its string, and of the JSON text swagger-parser writes, take two bytes, which a count per character cannot see), with copied schemas, strings of escaped or wide characters and mappings of escaped keys at about 1.2 to 1.7, so at the defaults what a YAML spec's aliases copy needs at most about 65 MB for a small spec and about 350 MB for a 3 MB one, the largest YAML document swagger-parser reads (`maxYamlCodePoints`); the largest copies of every shape measured load, document included, in at most about 450 MB. Before copies were weighted by their heap, one 2.9 MB inline spec merging one large mapping 45 times was within the limits and needed more than 2 GB, and one aliasing a string of NUL characters, which JSON writes as six characters each, needed more still; `OpenAPIYamlAliasHeapTest` loads the first and sends it to `PUT /mockserver/openapi`, and loads the largest such spec, aliased schema and aliased string of NUL characters the defaults allow, each in a JVM with a 512 MB heap. What a YAML document writes itself is not bounded here: read without aliases, a 3 MB document of small values needs up to about 450 MB.

**Referenced documents.** Nothing bounds how many documents a spec references, or their total size, in any version: each document read is checked for its aliases, but an alias-free document is built as read and its size raises the limits as much as it uses them: in 3.1 each read keeps its own copy and raises the objects limit by its size, while the limit on what the documents' aliases add together counts its content once however many addresses it is read under; and in 3.0 and Swagger 2 a document is built again for each distinct reference into it. So what MockServer fetches and builds for a spec grows with the documents it references, not with the spec's own size. Where clients are not trusted, limit the hosts specs may be fetched from with `forwardProxyAllowedHosts` and turn on `forwardProxyBlockPrivateNetworks`, which `SpecFetchGuard` applies to every connection made to read a spec or the documents it references. A `$ref` to a file is read without a connection, so neither property applies to it. This is unchanged from before the limits were added. Building a document again for each reference also takes time in proportion to the document and the number of references, which only the size of the documents bounds, as before.

**Schema growth.** `OpenAPISchemaExpansion.check` runs once per parse, after resolution. It writes each distinct object a schema holds, schemas, collections, maps and JSON values alike, once, with the ones nested in it as empty placeholders, and derives every schema's full pretty-printed size from those pieces (iteratively; a schema that contains itself is refused). It totals what request matchers write: each parameter schema once per request body content type (or once with no body) and each request body schema except `multipart/form-data`. The spec's own size is the same pieces summed once, response schemas included, with a string that several pieces share counted once, so values the parser shares between schemas never raise the limit. It is also capped at `DOCUMENT_VERBOSITY` (4) times the characters of the documents as read (`CheckedOpenAPIV3Parser.documentCharacters`), because schemas pretty-printed as JSON take more characters than the YAML or JSON they came from, but a YAML alias, or an OpenAPI 3.1 copy, must not raise the limit. Each piece is written through a writer that stops as soon as the pieces written so far pass the limit their own size allows, so measuring takes time and memory in proportion to the spec and never more than the limit.

**Request total.** `HttpState.withControlPlaneRequestBudgets` runs each control-plane request inside `OpenAPIRequestMatcherTotal.withRequestTotal`: `HttpState.dispatch` for REST and `McpRequestProcessor.handlePost` for an MCP call, so a JSON-RPC batch shares one total. `PUT /mockserver/openapi` charges each spec's measured matcher total before any expectation is added, so a request over the total adds nothing; any other request matcher built during the request (for example an `OpenAPIDefinition` in `PUT /mockserver/expectation`) charges what it wrote once built. The total is the larger of the schema growth times the combined size of the specs charged so far and `minOpenAPIGrowthCharacters`, so it is checked as specs are charged, in request order. Loaders outside a control-plane request (initializers, files, the Java client's own calls) keep only each spec's own limit.

**YAML.** `OpenAPIYamlCheck` reads the parser events of every YAML document before swagger-parser builds it, deciding JSON or YAML as swagger-parser does (`trim().startsWith("{")`), and refuses one whose aliases would expand it past the reference growth limit, or to more mappings and sequences than swagger-parser's `maxYamlReferences` (past which it reads the document again without what the aliases name, which changes what the spec means). Both are worked out from anchor sizes without building anything. A parse that still reports reaching swagger-parser's YAML limits (when its system properties are set lower) is refused too. swagger-parser's own JVM-wide YAML settings are not changed, so any number of aliases is read as before.

**Checked reading.** `OpenAPIParser.readSpec` reads through `CheckedOpenAPIV3Parser` and, for Swagger 2, `CheckedSwaggerConverter`, which check every document swagger-parser is given, fetches or references: the spec itself, the documents an OpenAPI 3.1 spec references (through `OpenAPI31ResolutionBudget`), and the documents a 3.0 or Swagger 2 spec references. swagger-parser has no hook between reading a referenced document and building it, so these readers parse without resolving and then resolve as swagger-parser's private `resolve` (and `SwaggerParser.readWithInfo` for Swagger 2) does, with the resolver cache's store of documents (`canonicalExternalFileCache`, `externalFileCache`) replaced by reflection with one that checks each document as it is stored, before it is built. A refusal is kept and thrown once swagger-parser returns, because it turns exceptions into messages; after one, every lookup finds an empty document so nothing more is read. If a swagger-parser upgrade renames those fields the spec is refused with a message, not read unchecked, and `OpenAPIExpansionLimitsTest` fails.

**Combining.** With `resolveCombinators`, swagger-parser's full resolution combines each `allOf` / `anyOf` / `oneOf` schema's members, taking work in proportion to the paths through the combined schemas below it, which shared `$ref`s can make exponential in the spec's size. `OpenAPICombinatorCheck` runs just before that resolution, after references are resolved: it counts the paths below every combined schema (memoised per schema, a cycle counting once) and refuses the spec when their total passes the reference growth limit. It walks each schema once, so it costs time in proportion to the spec.

**Validation writes.** `OpenAPIRequestValidator` and `OpenAPIResponseValidator` write each schema they validate against through `OpenAPISchemaText`. The same measurement records, by identity, every parameter, body and header schema of an operation that would on its own take more than the schema growth limit (`LoadedSpec.schemasTooLargeToWrite`, usually empty); validating against one of those fails with an error without writing it, because the schema serializer converts a whole schema to a tree before any of it is output. Every other write goes through a `BoundedExampleWriter` capped at that limit (`LoadedSpec.schemaCharacterLimit`), using the same mapper as before. On the per-request validation path this adds one identity-set lookup per schema written and replaces the unbounded write one for one.

**Caching.** The limits are part of the parsed-spec cache key and every check runs inside the parse, so cache hits pay nothing and a configuration change takes effect on the next load.

**Scope.** The limits apply to each parse and to each control-plane request. What requests keep afterwards is bounded by `maxExpectations`, `maxExpectationsSizeInBytes` and the compiled-schema cache's own size and expiry. `OpenAPIParser.openAPILRUCache` also keeps the last 250 parsed specs for 30 minutes, counted by entry, not by size, so each kept parse can hold up to what its limits allow (many small alias-heavy specs can keep hundreds of MB together, as before the limits were added).

### Spec Namespacing and Incremental Sync

`OpenApiSyncPlanner` assigns every imported spec a stable `specKey` and derives a namespace prefix `openapi:<specKey>:` from it. On re-import, only expectations whose IDs start with the spec's own namespace prefix are candidates for pruning; expectations added manually or generated from a different spec are never touched.

The key is computed by `OpenApiSyncPlanner.deriveSpecKey(String title, String specUrlOrPayload)` as `<sanitizedTitle>_<shortHash>`, where `sanitizedTitle` is `info.title` lowercased with every non-alphanumeric character replaced by `_`, and `shortHash` is the first 16 hex characters (8 bytes) of SHA-256 applied to the spec **source identity**. When `info.title` is blank, the key is the hash alone.

| Source kind | Source identity | Incremental-sync behaviour |
|-------------|-----------------|---------------------------|
| URL or file reference | The reference string | Re-importing the same URL reuses the same namespace, so pruning correctly removes operations deleted from the spec |
| Inline payload | The payload content | Editing the payload changes the hash and therefore the key; expectations from the old namespace are **orphaned** (not pruned). Use a URL or file reference, or a caller-supplied key (below), for specs that evolve and need clean incremental sync |

Manually-registered expectations are never pruned because their IDs do not carry any `openapi:` prefix.

#### Caller-supplied spec key

`OpenAPIExpectation.specKey` (JSON field `specKey`; Java `withSpecKey(...)`) lets the caller name the namespace, so an edited inline spec re-imported under the same key replaces its previous version. `OpenApiSyncPlanner.namespaceToken(callerSpecKey, title, source)` returns `key=<specKey>` when a key is given and `deriveSpecKey(title, source)` unchanged when it is not, so imports without a key produce byte-identical ids and responses.

| Property | Rule |
|----------|------|
| Character set and length | `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`: 1 to 64 characters, case-sensitive (`OpenApiSyncPlanner.validateCallerSpecKey`, and the `pattern` in `openAPIExpectation.json`) |
| Id form | `openapi:key=<specKey>:<operationId>[:<n>]` |
| Key-space separation | A derived key holds only `[a-z0-9_]`, so it never contains the `=` of `key=`, and a caller key never contains `:`. The two spaces cannot collide, and `idsToPrune`'s `startsWith("openapi:key=<specKey>:")` matches neither a derived namespace nor a longer key such as `<specKey>.v2` |
| Validation | Before the spec is loaded, so an invalid key imports nothing: the JSON schema rejects it on every deserialised route (`JsonSchemaValidator` rewrites the `pattern` error to the rule), and `OpenAPIConverter.buildExpectations` and `HttpState.prepareOpenAPI` re-check it for in-JVM callers |

`HttpState.applyOpenAPI` always adds the caller key's namespace prefix to the prune set (`PreparedOpenAPIImport.callerNamespacePrefix`), so a new version with no operations still prunes the old ones; with a derived key the prefixes still come only from the new ids. `PUT /mockserver/openapi` also takes `?specKey=` for a one-spec request (`specKeyFromQueryParameters`); `applySpecKeys` rejects with `400` a query key on a multi-spec request, a query key that differs from the body field, and two specs in one request with the same key, as the second would prune the first. Routes and pruning:

| Route | With a key |
|-------|------------|
| `PUT /mockserver/openapi`, MCP `create_expectation_from_openapi` | Full sync via `HttpState.applyOpenAPI`: same-id upsert plus prune of the key's other ids |
| `PUT /mockserver/expectation`, MCP `raw_expectation` and `load_expectations_from_file` (an entry with `specUrlOrPayload`) | Full sync: `ExpectationSerializer.deserializeArrayWithCallerNamespaces` reports each keyed entry's prefix (and rejects a key given twice), the entries are upserted, then `HttpState.pruneCallerNamespaces` prunes those prefixes' ids not in the request |
| Initializer JSON (`initializationJsonPath`) | `RequestMatchers.update` replaces what the file loaded last time, then the keyed prefixes collected while loading the file are pruned the same way (`RequestMatchers.pruneOpenAPINamespaces`); a file that fails to load prunes nothing |

All three paths share `RequestMatchers.pruneOpenAPINamespaces(newIds, prefixes)`, so a key owns its namespace whichever route added the old expectations. On `PUT /mockserver/expectation` and the MCP `raw_expectation` / `load_expectations_from_file` tools the prune runs after every entry has been added, so a request that `add()` rejects part-way (for example invalid `steps`) leaves the key's previous version answering; on a WAR deployment an entry skipped as unsupported keeps only its own key's previous version (logged at `WARN`), and every other key is still pruned; `load_expectations_from_file` still prunes when the file's keyed spec has no operations left. Two initializer files that share a key prune each other's expectations on every load, so give each spec its own key. Entries without a key keep their route's behaviour unchanged: upsert by id on `PUT /mockserver/expectation`, no OpenAPI prune.

### Request Validation

`OpenAPIRequestValidator.validate(...)` validates a request against the matched operation. It checks both the request **body** (against the operation's `requestBody` schema) and the request **parameters**: for every declared `path`, `query`, `header`, and `cookie` parameter it enforces `required` presence in the matching `in` location and validates each supplied value against the parameter's `schema` using the same `JsonSchemaValidator.cachedJsonSchemaValidator` mechanism as the body. Path-parameter values are extracted by mapping the concrete request path back onto the matched path template (`OpenApiTrafficValidator` threads the already-resolved template through so it is not re-derived). This validator backs `OpenApiTrafficValidator` and the contract/traffic-validation surfaces (including the `verify_traffic` MCP tool).

`array`/`object`-typed parameters are decoded from their `style`/`explode` serialisation into a JSON literal before schema validation by `OpenApiStyleParameterDeserializer`, so array elements and object properties are checked against the parameter `schema` (e.g. a `form`/`explode:false` query array `ids=1,not-a-number,3` now fails `items: integer`). The decoder covers query (`form`/`spaceDelimited`/`pipeDelimited`/`deepObject`), path (`simple`/`label`/`matrix`) and header (`simple`) parameters for both explode values, defaulting per the OpenAPI spec (query/cookie → `form`; path/header → `simple`; `explode` defaults to `true` only for `form`). It is **type-aware and fail-open**: each token is coerced to the JSON literal its element/property scalar schema expects (numeric/boolean tokens emitted unquoted, everything else quoted), so a request that was valid before stays valid — only a value the spec genuinely rejects now fails; whenever a value cannot be soundly reconstructed (a non-primitive item/property schema, or an ambiguous/unsupported style combination such as a `spaceDelimited`/`pipeDelimited` object) the schema check is skipped rather than false-positiving, while `required`-presence is still enforced.

### OpenAPI 3.1 Support

MockServer fully supports OpenAPI 3.1 specifications. The swagger-parser library (2.1.x with swagger-models 2.2.x) handles both 3.0.x and 3.1 specs transparently. Three 3.1-specific constructs are explicitly handled:

| Construct | How it works |
|-----------|-------------|
| `type` as array (`type: [string, "null"]`) | `ExampleBuilder` detects `Schema.getTypes()` (the OAS 3.1 type set) when no typed subclass matches, extracts the primary non-null type, and generates the correct example value. `alreadyProcessedRefExample` also resolves types from the set. |
| `$ref` siblings | Handled by the swagger-parser with `resolveFully(true)` -- sibling properties (e.g. `description` alongside `$ref`) are preserved in the resolved model. |
| `webhooks` top-level key | `OpenAPIParser.addMissingOperationIds()`, `OpenAPIConverter.buildExpectations()`, `OpenAPISerialiser.retrieveOperation(s)()`, and both validators iterate `openAPI.getWebhooks()` alongside `openAPI.getPaths()`. |

### Realistic Example Values (`generateRealisticExampleValues`)

By default `ExampleBuilder` produces generic placeholder values (`"string"`, `0`, `true`). When the `generateRealisticExampleValues` configuration property is set to `true`, `ExampleBuilder` constructs a `SampleDataGenerator` instance and delegates format-aware value generation to it. `SampleDataGenerator` (`mockserver-core/.../openapi/examples/SampleDataGenerator.java`) uses [Datafaker](https://www.datafaker.net/) with a fixed seed (`42L`, or the import's `seed`) so every run produces the same output — generated examples are deterministic and safe to commit as fixtures.

The decision is carried per generation run by `GenerationOptions` (`getRealisticValues()`): an explicit value wins, and only when it is absent (`null`) does `ExampleBuilder` fall back to the supplied `Configuration`'s `generateRealisticExampleValues`, which itself falls back to the static `ConfigurationProperties` value when unset on the instance (or is read directly from the static property when no `Configuration` is supplied). An OpenAPI import can therefore request realistic generation for a single import — without changing global configuration — via a `"realisticValues": true` entry in the reserved `__generationOptions__` map (alongside the existing `seed` and `fieldOverrides` options). The key names no operation, so an `operationsAndResponses` map whose only key is `__generationOptions__` imports every operation (`OpenAPIConverter.selectsOperations`, used by both `buildExpectations` and `buildExampleRequests`); any other key limits the import to the operations named. The REST schema declares the key and its three options (`openAPIExpectation.json`, and `OpenAPIExpectation.operationsAndResponses` in the OpenAPI spec): `seed` is an integer or a string holding one (`^\s*-?[0-9]+\s*$`), `fieldOverrides` an object, and `realisticValues` a boolean or the string `true` or `false` in any case; any other option or string is rejected, rather than ignored as `GenerationOptions.fromOperationsMap` would. `PUT /mockserver/openapi`, `PUT /mockserver/expectation` and initializer files therefore accept it, and the MCP `create_expectation_from_openapi` tool passes it on unchanged. Reading the global only as a fallback (rather than deep inside generation) also keeps generation free of shared-state reads, so callers and tests drive it deterministically.

Coverage by schema format:

| Format | Generated value |
|--------|----------------|
| `email` | `faker.internet().emailAddress()` |
| `uuid` | Seeded UUID v4 |
| `date` | ISO-8601 date (e.g. `2022-07-14`) |
| `date-time` | ISO-8601 offset date-time (UTC) |
| `time` | `HH:mm:ss` (e.g. `14:32:07`) |
| `uri` / `url` | `faker.internet().url()` |
| `hostname` | `faker.internet().domainName()` |
| `ipv4` / `ipv6` | `faker.internet().ipV4Address()` / `ipV6Address()` |
| `password` | `faker.credentials().password(8, 16, true, true, true)`: 8–16 chars with at least one uppercase letter, digit and `!@#$%^&*` character |
| `byte` | Base64-encoded 12 random bytes |
| `string` (no format) | `faker.lorem().word()`, respecting `minLength`/`maxLength` |
| `integer` / `int32` | Random int within `minimum`/`maximum` (default 0–1000) |
| `int64` | Random long within bounds (default 0–10 000) |
| `float` / `number` | Random float/double/decimal within bounds (2 decimal places) |
| `boolean` | `random.nextBoolean()` |

This feature is off by default (`generateRealisticExampleValues=false`). Enabling it affects all paths that call `ExampleBuilder`: `PUT /mockserver/openapi`, `initializationOpenAPIPath`, `generateFromSchema` responses (`JsonSchemaResponseSynthesizer` passes the handler's `Configuration`, so an instance-level value set via `PUT /mockserver/configuration` applies), the `run_contract_test` and `run_resiliency_test` MCP tools, the `PUT /mockserver/contractTest` endpoint (both contract-test paths run `OpenApiContractTest`), and `PUT /mockserver/loadScenario/generateFromOpenAPI` (`LoadScenarioFromOpenAPI`). The contract-test and resiliency-test paths pass the server's `Configuration` to `ExampleBuilder` and `OpenApiParameterExamples`, so a value set with `PUT /mockserver/configuration` applies to their path, query, header, cookie and body examples; generated load scenarios pass it to `ExampleBuilder` for their request bodies, the only examples they generate. WSDL import (`WsdlExpectationGenerator`) does not use `ExampleBuilder`, so the property does not affect it.

### JSON-Schema constraints honoured during generation

Independently of the `generateRealisticExampleValues` flag, `ExampleBuilder` honours several additional JSON-Schema constraints so generated examples are less likely to fail a consumer's own validators. These apply in both the default (placeholder) and realistic modes:

| Constraint | Behaviour |
|------------|-----------|
| `minItems` / `maxItems` (arrays) | Emits `minItems` items instead of always a single element; `maxItems` below 1 yields an empty array. Default is still 1 item when neither is set. The only limit is the run's value budget (100,000 values by default, see below): each item is at least one value, so `arrayItemCount` throws `GeneratedExampleTooLargeException` before generating any item when `minItems` is above the values left, and the example is left unset with a `WARN`. The old cap of 5 is gone, because it made every `minItems` above 5 invalid. |
| `uniqueItems` (arrays) | `UniqueItems.makeUnique` replaces each item equal (as JSON) to an earlier one. The first repeated item seeds one sequence of candidates, and each repeated item takes the next candidate no item holds yet: unused `enum` members; the other boolean; numbers `base ± n × step` within the bounds (step `multipleOf`, else 1 and then 0.01 for a `number`), each direction ending at its bound; or string variant `n`, kept only if it fits the length bounds, format and `pattern`. The variants are the next day of a `date` or `date-time`, the next `uuid`, the next `ipv4` address (the last two octets, so 65,536) or `ipv6` address (the last group), `hN.` before a `hostname`, `/N` after a `uri`, and for an `email` local part or plain text `N` appended, or written over the end in digits and letters (`0-9a-zA-Z`) when `maxLength` leaves no room, so `maxLength: 1` gives 62 distinct values. The sequence never restarts and ends early when it runs out: past a numeric bound, after 16 rejected string candidates in a row, or when the `pattern` check overflows the stack (`java.util.regex` recurses per character, so `^([a-z0-9]|-)+$` on a 1,200-character value overflows a 1 MB stack). At most `4 × items + 16` candidates, accepted or rejected, are tried for the whole array, so the work is linear in the items: 99,000 repeated integers take well under a second. Lengths are counted in code points, as JSON Schema counts them, and the digits never replace half of a surrogate pair. An `email` variant keeps its local part to 64 UTF-16 characters, as the validator counts them. Composed items: for an `allOf`, the candidates keep the constraints of the one schema (the items or a member) that has any; with constraints in several members, or for a `oneOf` or `anyOf`, there are no candidates. What remains repeated: items with fewer allowed values than `minItems` (no valid array exists), composed items like that, objects and nested arrays, `time`, `byte` and other fixed-shape formats, and plain-text variants past the 62-symbol, `maxLength`-bound alphabet. |
| `minLength` / `maxLength` (strings) | Realistic plain strings draw a length within the bounds. Every other generated string, including the placeholders, an `email`, `hostname`, `uri` or `password`, goes through `ExampleConstraints.fitLength`: plain text is padded with `a` or cut, an `email`, `hostname` or `uri` is rebuilt at the nearest allowed length (an email keeps the start of its local part at domain `a.co`, so `some_email@mockserver.com` with `maxLength: 10` gives `some_@a.co`; the length is in code points, so an emoji counts as one, and the local part keeps at most 64 UTF-16 characters, cut with `StringFormatter.prefixWithoutSplittingSurrogatePair`; a hostname becomes `aaaa`, a uri `urn:aaaa`), `ipv4` and `ipv6` are rebuilt at any length they allow (7–15 and 2–39, such as `100.10.1.1` and `::1`), and a fixed-shape format such as `uuid` is kept. When padding or cutting would break the schema's `pattern`, or the pattern cannot be checked, `PatternLengthFit` makes a value of an allowed length from the pattern itself (see *Length fit from a pattern* below); when it cannot, the value is kept at its length. A `minLength` above the remaining character budget throws, in both modes. |
| `format: uri` / `hostname` / `ipv4` / `ipv6` (default mode) | Fixed placeholders `https://www.mockserver.com`, `www.mockserver.com`, `192.0.2.1` and `2001:db8::1` (the RFC 5737 and RFC 3849 documentation ranges) instead of `some_string_value`, which is none of these formats. `url`, not a JSON Schema format, keeps `some_string_value`. |
| `pattern` beside a `format` | A typed 3.0 format (`email`, `uuid`, `date`, `date-time`) keeps its value when it matches the pattern; otherwise, and on the 3.0 `StringSchema` and 3.1 paths where the pattern is generated first, `ExampleConstraints.reconcilePatternAndFormat` keeps the pattern's value when it is a valid format, else uses the format value when it matches the pattern, else lays the pattern's value over the start of the format value (`^2030-` gives `2030-11-13T20:20:39+00:00`), else keeps the pattern's value as the more explicit constraint. Formats are checked by `ExampleConstraints.satisfiesFormat`, only for these schemas. |
| Pattern checks | Every check of a spec `pattern` against a generated value (the reconcile above, a length fit, a uniqueItems candidate) runs through `BoundedPattern.find`. **Only a safe subset is run.** `BoundedPattern.repetitionCost` is an allowlist parser. It accepts literals; escaped punctuation; `\d \D \w \W \s \S \t \n \r \f \e`, `\p{..}` and `u`/`x` hex escapes; the anchors `^ $ \b \B \A \z \Z`; `.`; character classes of those with no nested `[`, `&&`, `\Q` or `\c`; `(` and `(?:` groups; alternation; and one quantifier per atom, none on a group that holds a quantifier. It also refuses choice points that can succeed without reading, because these can backtrack exponentially with no read to charge (`(?:)?` repeated 40 times then `\z`). These are an alternation with an alternative that can match empty (`(?:|a)`, `(?:^|a)`, `x?|y`), and a repeat whose count can vary (`? * +`, `{n,m}` with n < m, `{n,}`, and the lazy and possessive forms) over an atom that can match empty (`(?:)`, `()`, `(^)`, `(?:a?)`). A fixed count such as `(?:){3}` is still allowed. Anything else costs `Long.MAX_VALUE`, as does a pattern over 1,024 characters, and is never run: lookarounds, back-references, inline flags (including comments mode), `\Q…\E` and nested quantifiers all fall in this group. The cost is the sum of the atoms, with a counted repeat multiplying by its larger bound. It is an estimate of the work per read, used to charge each read and each starting place, not a proof of how many steps a match takes. **What is limited** is a deterministic charge, not time. Each character the engine reads (`charAt` on a counting `CharSequence`) is charged `max(1, cost)`, and a check is charged at least `cost × (value length + 1)` because `Matcher.find` retries at every starting place. The limits are 1,000,000 per check, 10,000,000 per generation run, and 100,000,000 per import across its runs (`GenerationBudget.patternReads`, charged to the import total). A check whose up-front charge is already over its limit is not run. A check that runs out, overflows the stack, or whose pattern is not run is *unknown*. In that case a padded or cut length fit is not applied, the format value is not used in a reconcile, and a uniqueItems sequence ends. One exception: for an OpenAPI 3.0 typed `email`, `uuid`, `date` or `date-time` whose pattern cannot be checked, `ExampleBuilder.constrainedFormatValue` regenerates from the pattern only on a definite mismatch, so the format value is kept and may not match the pattern, as before this change. Generation is bounded separately. `SampleDataGenerator.regexify` returns `null`, after its length check, when `RegexGenerationWork` finds that generating would visit more than 4,000,000 nodes of RgxGen's own parse tree (`MAX_GENERATION_WORK`). Because it walks the tree RgxGen generates from, it cannot read the pattern differently. Compiled patterns are cached, at most 512 of them. The format checks in `ExampleConstraints.satisfiesFormat` are linear in the value: `email` is a scan that also refuses a local part over 64 characters, and a value longer than its format allows fails before any parsing. `BoundedPatternTest`, `ExampleConstraintsTest` and `ExampleConstraintConformanceTest` pin these rules. The conformance tests import or synthesize each probe schema within 5 s, the 100 KB email default within 1 s, and 40 operations within 5 s. |
| Length fit from a pattern | `ExampleBuilder.fitKeepingPattern` calls `PatternLengthFit.fit` when the padded or cut value does not match the `pattern` or cannot be checked, so a decimal `^-?\d+(\.\d+)?$` with `minLength: 8` gives `-12.5000` from `-12.5`, and a slug `^[a-z0-9]+(-[a-z0-9]+)*$` with `maxLength: 9` gives `my-post-t`. `PatternLengthFit` parses its own subset into a Thompson automaton of `.*?(pattern).*`, the strings JSON Schema's unanchored `pattern` finds. The subset is BoundedPattern's with nested quantifiers allowed, nested groups up to 64 deep, and without `\b`, `\B` and possessive quantifiers. It refuses the same choices that can succeed without reading, and any pattern that compiles to more than 4,096 states, counting each copy of a counted repeat. A character class is matched by java.util.regex itself, one code point at a time, so its meaning cannot drift from Java's. For a target length `L`, a backward pass marks, for every position, the states that can still finish in exactly the characters left, with `^`, `\A` true only at 0 and `$`, `\z`, `\Z` only at `L`. A forward walk then takes, at each position, the first move in the pattern's order of preference that reads the character there of the value as padded, cut or rebuilt for its format (so an email keeps a short `a.co`-style domain where the pattern allows) and can still finish, else the first that can finish, with the first of `a-z0-9A-Z-_.` (then U+0020 to U+02FF) the class allows. It tries the bound that was broken, then up to 7 lengths towards the other bound, never past the run's remaining characters. **What is charged**, to the run's pattern reads and within one check's limit (1,000,000): a setup charge, then each length tried. java.util.regex matches a code point against a class item by item, and each item takes at least one character of the class, so one match is charged at the class's length. The setup is the pattern's length, plus one position of the walk for building the automaton, plus, for each distinct class, its length for compiling it and its length times 736 for matching the 736 characters (U+0020 to U+02FF, `a-z0-9A-Z-_.` first) searched once for its first member. It is the same whether or not the pattern or its classes are cached, so a seed spends the same on every run. Each length `L` costs `(L + 1) × (2 × (states + moves) + 1 + C)`, where `C` is the sum of the lengths of the distinct classes: at each position the walk matches the preferred character against each distinct class at most once, through one reused `Matcher` per class. Both are charged before the work: with fewer reads left than the pattern's length the pattern is not compiled at all; when the setup and the first length together are over what is left, nothing is compiled and nothing is spent (for a pattern not yet cached, that charge is worked out from the parse, which counts the states and moves the automaton would have, before java.util.regex compiles the pattern, and the refused pattern is cached with that charge only, so another fit refused for it is not parsed again, and the first fit that can pay parses it once more and compiles it); when a later length is over what is left, the fit stops and the earlier lengths stay spent. The result must not be an invalid `format` (`ExampleConstraints.satisfiesFormat`), and `BoundedPattern.find` must then confirm with java.util.regex that the pattern finds it. That confirmation is a separate check of up to 1,000,000 more reads, charged per read the automaton's size (its states, counting each copy of a counted repeat, plus 5) and at least that times `L + 1`; when what is left cannot cover that up front it is not run, the fit gives nothing, and the walk's charge stays spent. So the automaton only proposes a value: a mistake in it can lose a fit but never return a value the pattern rejects. **Caches**: compiled automata, and the charges of refused patterns not yet compiled, separate from `BoundedPattern`'s, at most 512 entries, at most 262,144 (2^18) states in total, counting each automaton's allocated states, and at most 131,072 (2^17) characters in total of the patterns compiled. An entry for a refused pattern, or one outside the subset, holds no `Pattern` and counts no characters, so only the 512-entry bound limits it, as in `BoundedPattern`'s cache: such keys come to at most 512 × 1,024 characters (about 1 MB), and refused patterns can clear the compiled ones only through the 512-entry bound, never by their length. A state takes at most 29 bytes of arrays (about 7.6 MB for 2^18), and each entry's java.util.regex `Pattern` takes up to about 45 bytes per pattern character (a class of many single CJK characters is the worst measured case). A pattern is parsed, and refused when it is over 4,096 states, before java.util.regex compiles it. Also cached: compiled classes, at most 512, one per distinct class source shared by every pattern that has it, and at most 131,072 class characters in total. An automaton keeps only its classes' sources, and a fit compiles them, from the class cache, only after paying for them, so the class cache bounds the compiled classes held. Each cache is cleared when full. Measured with both bounds full on JDK 17, the pattern cache held about 11.4 MB and the class cache about 5.5 MB, so with the keys of refused patterns the two together retain at most about 18 MB of heap. A value already within its bounds never reaches it. `PatternLengthFitTest` pins these rules. |
| `multipleOf` (numbers) | A generated (not `default` or `enum`) number that is not a multiple is moved to the multiple below it, or above when that is under the minimum; an `integer` uses the smallest integer multiple, so `multipleOf: 1.5` gives multiples of 3. When no multiple lies within the bounds the value is kept. |
| `maximum` with no `minimum` (realistic) | `SampleDataGenerator` draws from the 1,000 values (10,000 for `int64`, 100 for `float`) up to a negative `maximum`, instead of returning 0, which broke it. A value rounded to two decimals past a bound is set to the bound. |
| `maxProperties` (objects) | `ExampleConstraints.propertyNames` keeps the required properties and then the first others in declaration order, up to `maxProperties`, before any is generated, so the values drawn for the dropped ones are never drawn; `additionalPropN` entries stop at the limit too. |
| `pattern` (strings) | Generates a value matching the regex via Datafaker's seeded `regexify` (e.g. SKUs, phone numbers). An unsupported/invalid regex falls back to the previous behaviour rather than failing. This runs even with the flag off: on its first `pattern` or `time` value a `fromSchema` run takes a generator from `SampleDataGeneratorPool.SHARED` and reseeds it (`GenerationOptions.placeholderPatternGenerator`, `SampleDataGenerator.reseed`) with the options' `seed` or 42, so a schema and seed give the same value in every run, however many runs came before. The generator is the run's alone, held on its `GenerationBudget`, until the run ends and gives it back (`GenerationOptions.endRun`, in a `finally`), so concurrent runs, and a run that starts on the same thread meanwhile, never share one, and a run allocates none when one is pooled. The pool is a fixed array of 64 slots, not a thread local, so it allocates nothing to take or give back, stays bounded on any number of threads, and does not pin a redeployed WAR's classloader. |
| `exclusiveMinimum` / `exclusiveMaximum` (numbers) | The generated number sits strictly inside the open bound. Both the OpenAPI 3.0 boolean-flag form (paired with `minimum`/`maximum`) and the 3.1 numeric form (`exclusiveMinimumValue`/`exclusiveMaximumValue`) are supported. |
| `time` format (strings) | Produces a valid `HH:mm:ss` example. |
| `minProperties` (free-form / `additionalProperties` objects) | Emits at least that many entries (clamped to a cap of 10). |
| JSON body of only an object | A 3.0 `type: object` with no `properties` and no `additionalProperties` generates nothing, so a JSON response body generated from it was empty. `OpenAPIConverter` calls `ExampleBuilder.fromBodySchema` for a JSON response media type in `LoadedSpec.plainObjectBodies`, an identity set of the resolved media types whose schema `OpenAPIParser.plainObjectBodyLocations` found, before resolving the spec, because its schema was written as a plain `type: object` (no combinator or `not`, and an `additionalProperties` schema that is not one either) or a `#/components/schemas` `$ref` chain to one; keywords beside a `$ref`, which a 3.1 spec merges and 3.0 ignores, do not break the chain, so `minimalObject` judges the resolved schema, and every map value it makes must still pass the resolved schema's bounds. The mark is needed because full resolution with `resolveCombinators` merges an `allOf` into a plain-looking `Schema` or `ObjectSchema` that has lost its members' `required` and `not`. `CheckedOpenAPIV3Parser` records those locations (path or webhook, path, method, status, media type, following `#/components/responses` and `#/components/pathItems` `$ref`s by hand, each chain once however many places refer to it, judging each shared media type once, and following each `#/components/schemas` `$ref` chain once, so the walk is linear in the spec even before any of its limits apply) for the root document of a 3.0 spec before `OpenAPIResolver` and of a 3.1 spec before its dereferencer, and `OpenAPIParser` turns them into the resolved media types after resolution; a 2.0 spec is never marked. Nothing is written into the model: an extension there made a response unequal to an identical request body, and swagger-parser's 3.1 traverser then gave the request a JSON copy that dropped `required` names not in `properties`, and a `$ref`'d response or path item, rebuilt from JSON, lost the mark. `fromBodySchema` uses the minimal object when `fromSchema` gives nothing, or gives an object that `ExampleBuilder.breaksObjectBounds` finds missing a `required` name or short of `minProperties`; it then releases the discarded example's charge from the import total, and a null minimal object means no body. `JsonSchemaResponseSynthesizer` makes the same choice itself, and keeps the body only when `JsonSchemaValidator.cachedLocalRefsOnlyJsonSchemaValidator`, with a logger that drops events, accepts it against the caller's original schema; that validator never fetches a remote `$ref`, whatever `mockserver.jsonSchemaAllowRemoteRefs` says. The verdict is cached per schema and body (250 entries, 30 minutes), so a schema that fails to compile, which the compiled-schema cache does not keep, is not compiled again per request. MockServer's logger is silenced for the check, but networknt still logs through slf4j, such as an "Unknown keyword" warning for `nullable` or an `x-` key, once per compile. The OpenAPI 3.0 wrapper drops `patternProperties`, `propertyNames`, `dependencies`, `dependentRequired` and `unevaluatedProperties`, which a minimal object can break. `minimalObject` applies to a schema (after one `$ref`) with no `properties`, example, combinator, `not`, `if`, `enum`, `const`, `propertyNames`, `dependent*`, `patternProperties` or `unevaluatedProperties`. It gives the `required` names, then `additionalPropN` up to `minProperties`. With no `additionalProperties` or `true` each is valued `{}`; with `false` (or a 3.1 boolean schema `false`) any name makes it null, as no property is declared; with a schema each value is generated from it in the same run (with the realistic-values generator `fromSchema` would use), or is `{}` when that gives nothing and the schema accepts an empty object, and a value that is null or an object breaking that schema's own `required`/`minProperties` makes it null, releasing what it charged. It returns null, charging and building nothing, when there are more names than `maxProperties`, or when the values or the names' exact characters do not fit what is left of the run's budget or the import total. `nameCharacters` counts those characters without building a name: the required names, plus `14k` and the digits of `1..m` for the `k` generated names, where `m` is `k` pushed one further by each required `additionalPropN` (exactly that string, no sign or leading zero) with `N <= m`, less those required names' digits, so its work grows with the required names, not `minProperties`. A body that already generated and meets its `required` and `minProperties` is unchanged. The names' characters are checked before building, but a generated value's are not, so a large `minProperties` with a long value can still fail the run's budget, which leaves the example unset as for any too-large example. A nested bare object, a request body, a parameter and an XML body are unchanged. |
| `enum` declared without a `type` | Gives the author `example`, else the `default`, else the first non-null member, with that member's own JSON type (`ExampleBuilder.enumMemberExample`), so `[1, 2]` gives `1` and `[null, "z"]` gives `"z"`. An all-null enum gives no example, so the property is left out. In OpenAPI 3.0 this is a plain `Schema` (no typed subclass). In 3.1 the parser infers a type from the members, and `generateExampleForType` gives the default or a member before any type-based value. The typed 3.0 branches also skip `null` members. |
| `enum` with a `type`, or a 3.1 `const` | The example is a member or the `default` (`ExampleBuilder.typedEnumExample`, applied after the type branch and its `additionalProperties` for any schema with an `enum` or `const`, no author `example` and no `$ref`; a `const` is a one-member enum with no default). The type branch and `additionalProperties` still run first, so realistic values drawn after them do not move; its value is kept when it equals the `default` or a member (JSON equality: `1.0` equals `1`, a float compares as written), else it is replaced by the default or the first non-null member. A `null` inside an object or array member is a `NullExample` (via `JsonExampleDeserializer`), which JSON serialises as `null`. A 3.0 typed schema holds members in parsed form, which `enumMemberNode` turns back into the JSON value as written: a `date` `Date` as `yyyy-MM-dd`, a `date-time` `OffsetDateTime` with its seconds (its offset and fraction are as `OffsetDateTime.toString()` gives them, which the parser cannot recover), a `byte` member (which the parser base64-decodes) base64-encoded again, and a `binary` member as its text. `OpenApiParameterExamples` uses the same conversion for parameter values. An all-null enum, or one whose members the parser could not hold (an `integer` beyond the `long` range is parsed to `null`), gives no example. A generated value that a member replaces is taken back from the budget (`GenerationBudget.release`), so only the member counts. One 3.0 case stays out of reach: a `date-time` member's offset and fraction are normalised (`+00:00` becomes `Z`, `.000` is dropped). |
| `const: null` | A `NullExample` when the schema allows `null` (no type, a type list with `null`, `nullable`, or the `[object]` the 3.1 parser infers for an untyped schema), else no example, so the property is left out; `OpenApiParameterExamples` leaves the parameter out. The generated value it replaces is still drawn and then released, as for an enum. An unnamed XML array item that is a `NullExample` is named after the item schema's type (`ExampleBuilder.nameNullItems`: `long` for `int64`, `double` for a `number`), like any generated item, not `<null>`. |
| `const` in `generateFromSchema` | `JsonSchemaResponseSynthesizer` wraps the schema in an OpenAPI 3.0 document, whose parser drops `const`, so it first copies every `const` (in `properties`, `items`, `additionalProperties`, `not` and the combinators) into the `x-mockserver-const` extension (`ExampleBuilder.CONST_EXTENSION`), which the parser keeps and `ExampleBuilder` reads as a `const`. Reading the wrapper with 3.1 rules instead was rejected: it changed 20 of 122 outputs of the inline-schema corpus that had no `const`. |
| `enum` or `default` beside an OpenAPI 3.0 `allOf` | swagger-parser's `ResolverFully` merges an `allOf` (`resolveCombinators`) into a new schema without the composed schema's own `enum`. `CheckedOpenAPIV3Parser`, which reads every spec unresolved and repeats the parser's resolution itself, therefore resolves a 3.0 spec with `OpenAPIResolver` and then `OpenAPIParser.EnumKeepingResolver`, a `ResolverFully` subclass, in one `try`, so a failed remote `$ref` skips full resolution as the parser does. `EnumKeepingResolver` stores the own `enum`, cast to the merged type, in the merged schema's `x-mockserver-enum` extension (`ExampleBuilder.ENUM_EXTENSION`), keeping only the members also in the merged `enum` when the two overlap. `ExampleBuilder.enumMembers` and `OpenApiParameterExamples` prefer it to `enum`, and the generated value it replaces is still drawn, so realistic values after it do not move. The merged schema's own `enum` is left as the parser gives it, so request matching and validation, which serialise this schema, are unchanged and still ignore the `allOf`'s own `enum`; the matcher's `ObjectMapperFactory` writer serialises the extensions as an `extensions` object, so the schema each matcher holds (and the dashboard shows for the request matcher) has an `extensions` key with `x-mockserver-enum` in it, and the networknt validator logs `Unknown keyword extensions` once per JVM, as it already does for `nullable` and for a spec whose schemas have their own `x-` keys. The merged schema keeps the `default`, which a merged plain `Schema` of a scalar type now gives. A merged scalar `allOf` with neither still gets no example. 3.1 and 2.0 specs are resolved as the parser resolves them, with a plain `ResolverFully`. |
| `allOf`, `oneOf` or `anyOf` of scalars (OpenAPI 3.1) | The 3.1 parser types such a schema `[object]`, which gave `{}`. `ExampleBuilder.scalarCompositionMember` takes the first scalar member of `allOf`, else `oneOf`, else `anyOf`, resolving `$ref`s and skipping `{type: 'null'}` and empty members; an `object` or `array` member, or the composed schema's own `properties`, `items`, `additionalProperties` or `discriminator`, leaves it as before. The example is the composed schema's `example`, else its `default`, else one generated from the member. With realistic values the member gets its own `SampleDataGenerator`, seeded from the run's seed and the location, so the values drawn after it are those drawn when it gave `{}`. |

Unconstrained schemas are unaffected — there is no behaviour change when none of these constraints are present. Each fix returns the generated value unchanged when it already satisfies the schema, so a seed gives the same examples on every run. With realistic values, the values drawn after a constrained one move in two cases. One is where the constraint now changes how many values are generated (`minItems` above 5, `maxProperties`). The other is a typed `email`, `uuid`, `date` or `date-time` with a `pattern` its generated value does not match: the pattern's value is then drawn from the run's own generator by `regexify`. `ExampleConstraintConformanceTest` checks each constraint in OpenAPI 3.0 and 3.1, in both modes, against `OpenAPIResponseValidator`.

### Generated-example size budget

Every `ExampleBuilder.fromSchema(...)` run has a hard output budget, enforced while it generates, so no schema can make one example exhaust the heap: by default 100,000 values (`GenerationBudget.DEFAULT_MAX_NODES`) and 1,000,000 characters of string values and property names (`GenerationBudget.DEFAULT_MAX_CHARACTERS`). Exceeding either throws `GeneratedExampleTooLargeException` (an `IllegalArgumentException`) at once, so a run's memory never grows much past the budget. The limits are carried by `GenerationOptions` (the five-argument constructor overrides them); `GenerationOptions.forRun(...)` gives each run a fresh `GenerationBudget`, so one options instance is safely shared by every operation of an OpenAPI import. The largest legitimate example in the repository's specs and tests is about 30,000 characters, so the defaults leave every existing output there unchanged. One output can change: with realistic values, a `maxLength` above the remaining budget is clamped before the length is drawn, so a schema with a huge `maxLength` can now produce a different (shorter) string. A generated value that an `enum` member or `const` replaces is released (`GenerationBudget.release`, here and in the import total), so only the member counts, but the discarded value must still fit while it is generated: a huge object whose `enum` is small can still exceed the limit.

An OpenAPI import (`OpenAPIConverter.buildExpectations` and `buildExampleRequests`) also has a total across all its runs, through `GenerationOptions.forImport(...)`: by default 2,000,000 values (`DEFAULT_MAX_IMPORT_NODES`) and 20,000,000 characters (`DEFAULT_MAX_IMPORT_CHARACTERS`), 20 times the per-example limits. The three import totals are configurable with `maxOpenAPIImportExampleValues`, `maxOpenAPIImportExampleCharacters` and `maxOpenAPIImportSerializedExampleCharacters`: `GenerationBudget.newImportTotal(Configuration)` reads them from the server's `Configuration`, or from the static properties when it has none (see [configuration-reference.md](configuration-reference.md#maxopenapiimportexamplevalues-maxopenapiimportexamplecharacters-maxopenapiimportserializedexamplecharacters)). The per-example limits stay fixed. Without it, hundreds of operations each just within the per-example limit add up without bound.

The import total also has a limit on what the import **keeps**: by default 20,000,000 serialised characters (`DEFAULT_MAX_IMPORT_SERIALISED_CHARACTERS`). Generation charges what it builds, but the kept output can be much larger. Pretty-print indentation grows with depth squared: a 900-deep chain of one-property `$ref`s is about 900 values but 1.6M characters. Author `example`s and `components/examples` are also copied into every operation that references them.

- **Generated examples.** `BoundedExampleWriter.writeJson(writer, value, GenerationOptions)` and `new XmlExampleSerializer(GenerationOptions)` cap each one at `GenerationOptions.maxSerialisedCharacters()`, which is the smaller of the per-example 4,000,000 and what remains of the import, then charge the result.
- **Author examples.** `writeAuthorJson` caps each one at `GenerationOptions.maxSerialisedCharacters()`, like a generated example, because pretty-printing deep nesting can make it far larger than the spec, and charges the result to the import total. Before that, two steps can multiply an author example: `resolveExampleRefs` expands each `components/examples` `$ref` into a copy, and `resolveSchemaExample` visits a schema that the parser has inlined into several properties once per use. Two references per level double the copies at every level, so 3 KB of spec can ask for 2^26 values. Each step counts only the copies, never the example as written, which is already in the parsed spec, so a large literal example is served as before. `resolveExampleRefs` counts every value, and the characters of every string and key, that it reaches through a `$ref`; `resolveSchemaExample` and `ExampleBuilder` count a schema and its example only on a repeat use (`GenerationBudget.isRepeatUse`). The counts go against a fresh per-example budget (`GenerationOptions.authorExampleBudget()`, 100,000 values or 1,000,000 characters) and against the import total. Characters are counted because a string referenced from many places is shared, not copied, but is still written out at every use. A header or non-JSON body keeps the example's `JsonNode.toString()` text, written through the bounded writer as a backstop. An example past its own limit leaves that body or header unset with a `WARN` saying the specification's example expands too far through its references, and no example is generated in its place.
- **Strings kept as they are.** `GenerationOptions.keep(options, value)` charges every string that is kept unserialised: header and parameter values, string examples and `String.valueOf` bodies.

Passing the import's remainder throws with `isImportTotalExceeded()`, so the import fails rather than skipping the operation. All the OpenAPI specs of one request share one `GenerationBudget.newImportTotal(configuration)`, so they cannot each use a full total:

| Request | How the total is shared |
|---------|-------------------------|
| `PUT /mockserver/openapi` with an array | `HttpState.importOpenAPI` builds every spec through `prepareOpenAPI(expectation, importTotal)` before adding any through `applyOpenAPI`, so a rejected request adds nothing |
| `PUT /mockserver/expectation` and MCP expectation tools | `specUrlOrPayload` entries of the array share the total through `ExpectationSerializer.deserializeArray`, which creates it lazily, and `OpenAPIExpectationSerializer.deserializeToExpectations(json, importTotal)`. Every entry is deserialised before any is added |
| `PUT /mockserver/baseline/compare` | The baseline and current arrays share one total through `deserializeArray(json, allowEmpty, importTotal)` |
| Initializer file | Each file has its own total; the OpenAPI entries past it are dropped one by one with a `WARN`, and the earlier entries load |

Once a request has passed the total, `deserializeArray` builds none of its later `specUrlOrPayload` entries, so the error is reported once. The message says the examples together exceed the limit "for one request or initializer file".

Retained heap is about 2.2–2.4 bytes per kept serialised character for ASCII (one Latin-1 body string plus its expectation and matcher copies), so a full 20,000,000-character total holds about 45 MB. Each run charges its own budget and the import total; a run's string lengths are clamped by its own remaining budget only, so a generated value never depends on which operations came before it.

| What is generated | How the budget bounds it |
|-------------------|--------------------------|
| Any value (object, array item, scalar) | Counts one value on entry to `fromProperty`, so nested `minItems` / `minProperties` multiplication stops at the value limit |
| Property name, `additionalPropN` key, discriminator property | Its length is charged before the value is generated |
| String value (generated, `default`, `enum`, field override, a reused schema's `example`) | Its length is charged; an author's object or array `example` on a reused schema is charged its JSON length before it is parsed. The first use of an `example` is not charged |
| `minLength` / `maxLength` (realistic values) | `maxLength` is clamped to the remaining budget before the length is drawn; a `minLength` above it throws without building the string |
| `pattern` | `RegexLengthBound` walks RgxGen's parsed tree once (linear, no pattern rescanning) for the longest string it can generate: `*`, `+` and `{n,}` repeat at most RgxGen's `INFINITE_PATTERN_REPETITION` (100) times, nested quantifiers multiply, and a back-reference costs its group's bound. A self or forward back-reference is unbounded. A bound above the remaining budget throws before generation; bounds are cached per pattern |
| A reused `$ref` example | The cached instance is shared, not copied, but it is serialised again wherever it appears, so each reuse is charged the cost of its first generation |
| `xml.name`, `xml.namespace`, `xml.prefix` | Their lengths are charged when the schema is visited |
| The serialised body or header (JSON or XML) | Written through a bounded sink that throws past 4 characters per budgeted character (`SERIALISED_CHARACTERS_PER_CHARACTER`, 4,000,000 by default): `BoundedExampleWriter` for JSON, a bounded byte stream in `XmlExampleSerializer`. This catches what generation does not charge, such as XML repeating a long element name in every end tag of a nested array, or a namespace declaration on every element |

The generation location (used only in log messages) is extended in place and restored on return rather than copied per value, so long property names under deep nesting no longer cost depth × path length.

When the budget is exceeded, `generateFromSchema` takes its existing failure path: `JsonSchemaResponseSynthesizer` wraps the exception in `JsonSchemaResponseSynthesisException`, and `HttpResponseActionHandler` serves the response without a body and logs a `WARN` whose reason says the generated example would be too large. The synthesizer catches `Exception | StackOverflowError`, not `Throwable`, so an `OutOfMemoryError` propagates rather than being reported as a schema problem. On the OpenAPI paths, an example over its own limit is left unset with a `WARN` naming the operation, as for `generateFromSchema`: a response body or header, or a callback request. `buildExampleRequests` leaves out the whole example request of that operation. The other operations import normally. Exceeding the import total fails the whole import, because `GeneratedExampleTooLargeException.isImportTotalExceeded()` is rethrown. `PUT /mockserver/openapi` then answers `400` with the message, an `initializationJsonPath` or OpenAPI initializer (`ExpectationInitializerLoader`) loads none of that spec's expectations and logs a `WARN`, and the MCP `create_expectation_from_openapi` tool returns the error. The other producers of generated examples follow the same rule:

- **`OpenApiParameterExamples`** leaves an oversized parameter value unset with a `WARN`, so a required parameter gets the `example` placeholder.
- **`LoadScenarioFromOpenAPI`** leaves an oversized step body unset. A scenario has one import total, and generation fails past it.
- **`OpenApiContractTest`** sends an oversized request without a body. A run has one import total, because every result keeps its request.
- **`OpenApiResiliencyTest`** shares a `maxOpenAPIImportExampleCharacters` budget (20,000,000 by default) across the mutated bodies of each operation, and skips any mutation that would pass it, such as a `maxLength + 1` string for a huge `maxLength`.
- **`GrpcExampleSynthesizer`** (the example served for an `OK` gRPC response with no body) runs each synthesis within its own default budget, and writes the protobuf-JSON through the bounded writer. Going over either fails with a `GrpcException` (`RESOURCE_EXHAUSTED`, caused by `GeneratedExampleTooLargeException`), and `GrpcToHttpResponseHandler` then serves the response without a message and logs a `WARN`. `GrpcExampleSynthesizerGoldenTest` checks that output within the budget is unchanged.

All of them serialise generated examples through the bounded writer. The OpenAPI producers catch `Exception | StackOverflowError`, not `Throwable`; `GrpcToHttpResponseHandler` catches only `Exception`, because gRPC synthesis has a fixed recursion depth limit and its budget, which charges every message for its whole type, fails long before the heap runs out. A serialisation failure is logged without the example itself. The schema writes of request matchers and validators are bounded separately (see [OpenAPI size limits](#openapi-size-limits)). `OpenAPISerialiser.asString`, which no production code calls, is not. The budget costs nothing when no example is generated. Within a run it adds one `GenerationOptions` copy and one `GenerationBudget`, plus a small entry per `$ref` model, and removes the per-value location copy.

### `discriminator` and `readOnly`/`writeOnly` example generation

`ExampleBuilder` also honours two OpenAPI object-composition keywords:

| Keyword | Behaviour |
|---------|-----------|
| `discriminator` (on `oneOf`/`anyOf`) | Instead of blindly taking the first subschema, a concrete subschema is selected and the discriminator property is set to the matching value. With an explicit `mapping`, the first entry is used (`value -> schema ref`) and the discriminator property is set to that `value`; without a `mapping`, the first subschema is used and, if it is a `$ref`, the referenced schema's short name is the discriminator value. Falls back to the historic first-non-null selection when no usable discriminator is declared. |
| `oneOf`/`anyOf` members that only list `required` | For an object such as `properties: {a, b}` with `oneOf: [{required: [a]}, {required: [b]}]` (MockServer's own `Expectation`), no member generates anything, which gave no example, or `{}` with `additionalProperties: false`. When no member gives an example, `ExampleBuilder.requiredByMemberExample` generates the own properties that the object and the first usable member require. A member counts only when it lists `required` and nothing but annotations; a `oneOf` with any other member is left alone, since that member could match too. A member is usable when every property it requires is an own property the direction keeps (a `readOnly` one is left out of a request), every own property that it or the object requires and the direction keeps generates an example, and, for a `oneOf`, those properties do not include all those another member requires; a property only the object requires is left out when the direction drops it or it is not an own property. With no usable member the example stays unset, as before. This runs only in the `ComposedSchema` branch, which swagger-parser builds for OpenAPI 3.0 documents and for `generateFromSchema` (wrapped as 3.0); an OpenAPI 3.1 schema is not affected and still gets every property. |
| `readOnly` / `writeOnly` | `readOnly` properties are excluded from **request** examples and `writeOnly` properties from **response** examples, per the spec. The direction is carried by a new `ExampleBuilder.Direction` (`REQUEST`/`RESPONSE`/`UNSPECIFIED`) threaded from the call sites: request-body / callback-request / parameter / contract-test / load-scenario generation pass `REQUEST`; response-body / response-header / JSON-schema-response synthesis pass `RESPONSE`. `UNSPECIFIED` (the default for the historic two-/three-arg `fromSchema` overloads) applies no filtering, so existing callers are unchanged. |

The `discriminator` handling composes cleanly with the `allOf` scalar-`$ref` normalisation (`normalizeFlattenedExample`, #2357): discriminator selection only applies to `oneOf`/`anyOf`, leaving the `allOf` merge path untouched.

## Configuration

Two complementary configuration mechanisms:

| Class | Scope | Source |
|-------|-------|--------|
| `Configuration` | Instance (runtime POJO) | Programmatic, ~1900 lines |
| `ConfigurationProperties` | Static (system properties) | `mockserver.properties` or `mockserver.json` file + JVM system properties, ~1900 lines |
| `ClientConfiguration` | Client subset | Timeout, TLS, JWT settings |
| `ConfigurationDTO` | Serialization DTO | JSON API and JSON config file format, ~1100 lines |
| `ConfigurationSerializer` | JSON codec | Serialize/deserialize `Configuration` via `ConfigurationDTO` |

Configuration properties cover: logging, memory usage, scalability, socket settings, HTTP parsing, CORS, template restrictions, initialization/persistence, verification, proxy settings, TLS (forward, control plane), ring buffer sizing, MCP.

### ConfigurationDTO

`ConfigurationDTO` (`serialization/model/ConfigurationDTO.java`) is a Jackson-annotated DTO covering all ~85 configuration properties. It serves dual purpose:
- **API response/request**: JSON schema for `GET/PUT /mockserver/configuration` endpoints
- **JSON config file format**: The JSON produced by serializing a `Configuration` can be saved as a `mockserver.json` config file and loaded at startup

Key methods:
- `ConfigurationDTO(Configuration)`: Constructs DTO from live configuration (reads all getters including fallback defaults)
- `buildObject()`: Creates a new `Configuration` from DTO values
- `applyTo(Configuration target)`: Merges only non-null DTO fields into an existing `Configuration` (used by `PUT /mockserver/configuration`)

### JSON Configuration File

`ConfigurationProperties.readPropertyFile()` detects `.json` file extension and parses it using Jackson. JSON property names use camelCase without the `mockserver.` prefix (e.g., `logLevel` not `mockserver.logLevel`). The parsed values are converted to a `Properties` object with `mockserver.` prefixed keys, occupying the same precedence slot as `.properties` files. Arrays and objects are converted by `ConfigurationProperties.readJsonProperties` into exactly the text the `.properties` form would hold, so each property's own parser splits or rejects it as it does that form. The shared ObjectMapper reads a JSON array as `Object[]`, not a `Collection`.

| Property | JSON array | JSON object |
|---|---|---|
| `proxyPass`, `logLevelOverrides` (`JSON_TEXT_PROPERTIES`) | JSON text | JSON text |
| `defaultResponseHeaders` (`JSON_ARRAY_SEPARATORS`) | items joined with `\|` | `name=value` items joined with `\|` |
| `controlPlaneBasicAuthenticationCredentials` (`JSON_ARRAY_SEPARATORS`) | items joined with `;` | `name=value` items joined with `;` (rejected by the parser) |
| any other property | items joined with `,` | `name=value` items joined with `,` |

Nested arrays are flattened into the same list, an object nested in an array becomes `name=value` items, and null items are dropped. A non-null value is never skipped, and nothing is logged. A dropped key would fall back to its environment variable or default, which fails open for an allow-list or required-claims property. This code also runs inside `<clinit>`, where logging would read and cache the logging properties while `PROPERTIES` is still null. A bad item is left for the parser to reject; for example, an invalid `forwardProxyAllowedHosts` entry makes `ForwardTargetHostPolicy` refuse every forward. An empty array, or one whose items are all null, gives an empty value, the same as an empty `.properties` value. For an allow-list or deny-list that means no restriction, and it overrides the environment variable. A top-level `null` is treated as if the key were absent. Both tables are declared above `PROPERTIES` for that `<clinit>` ordering reason. A new property whose parser splits on anything other than `,`, or parses JSON, must be added to them. `JsonPropertyFileInitializationTest` checks the real `<clinit>` path in a fresh JVM.

The `GET /mockserver/configuration` response loads back as a JSON property file. `ConfigurationDTO` names one property differently from its key, `proxyPassMappings` for `proxyPass`, so `JSON_PROPERTY_KEY_ALIASES` maps the DTO name to the property key; the key itself wins when a file has both. `connectionDelay` is the `mockserver.connectionDelay` property, whose value is a `Delay` as JSON, so it is listed in `JSON_TEXT_PROPERTIES` and its object is kept as JSON text. A new DTO field whose name is not its property key must be added to the aliases. `ConfigurationGetOutputReloadTest` fills every field the GET response writes by reflection, loads that response in a fresh JVM and checks that each field comes back with the value it was saved with and that no key is left unrecognised. A new field that does not reload fails it. It also sends a GET response through the `PUT` path.

A credential that a GET response masks comes back as `***REDACTED***`, or with that mask inside it. `readPropertyFile()` removes every credential property (`isSensitivePropertyName`, `prometheusRemoteWriteHeaders` and `llmBackendsConfig`) whose value contains the mask, from a JSON or a `.properties` file, and queues one `WARN` per property that names it but not its value. Kept, the mask would outrank the environment variable and become the outbound credential; removed, the system property or environment variable supplies it. This matches `ConfigurationDTO.maskFreeOrUnset` on the `PUT` path.

### Configuration API

Runtime configuration is exposed via REST endpoints in `HttpRequestHandler`:
- `GET /mockserver/configuration`: Returns current configuration as JSON
- `PUT /mockserver/configuration`: Updates configuration at runtime (only non-null fields are applied)

Client methods: `MockServerClient.retrieveConfiguration()`, `MockServerClient.updateConfiguration(String)`

### Metrics Retrieval

Metrics can be retrieved via the existing `PUT /mockserver/retrieve` endpoint with `type=METRICS`, returning a JSON map of metric names to counts. Client method: `MockServerClient.retrieveMetrics()`.

### MCP Configuration

The Model Context Protocol endpoint is controlled by a single property:

| Property | Type | Default | Source |
|----------|------|---------|--------|
| `mcpEnabled` | `boolean` | `true` | `Configuration` / `ConfigurationProperties` / system property `mockserver.mcpEnabled` |

When `mcpEnabled` is `true` (the default), MockServer registers the `McpStreamableHttpHandler` in the Netty pipeline to serve MCP requests at `/mockserver/mcp`. When `false`, no MCP handler is registered and requests to that path are handled normally by `HttpRequestHandler`.

### DNS Configuration

| Property | Type | Default | Source |
|----------|------|---------|--------|
| `dnsEnabled` | `boolean` | `false` | `Configuration` / `ConfigurationProperties` / system property `mockserver.dnsEnabled` |
| `dnsPort` | `Integer` | `0` (auto-assign) | `Configuration` / `ConfigurationProperties` / system property `mockserver.dnsPort` |

When `dnsEnabled` is `true`, MockServer starts a UDP DNS server on the specified port (or auto-assigns if 0), and refuses to start if it cannot (see [netty-pipeline.md](netty-pipeline.md#dns-start-up-refusal)). DNS queries are matched against expectations using `DnsRequestDefinition` and responded with `DnsResponse`. Supported record types: A, AAAA, CNAME, MX, SRV, TXT, PTR.

### gRPC Configuration

| Property | Type | Default | Source |
|----------|------|---------|--------|
| `grpcEnabled` | `boolean` | `true` | `Configuration` / `ConfigurationProperties` / system property `mockserver.grpcEnabled` |
| `grpcDescriptorDirectory` | `String` | `null` | Directory of pre-compiled `.dsc`/`.desc` proto descriptor files |
| `grpcProtoDirectory` | `String` | `null` | Directory of `.proto` files to compile at startup |
| `grpcProtocPath` | `String` | `"protoc"` | Path to the `protoc` compiler binary |
| `maxGrpcConversionMemoryFactor` | `Long` | `128` | Decoded-memory limit per message, as a multiple of its size (see below) |
| `maxGrpcConversionJsonFactor` | `Long` | `32` | Printed-JSON limit per message or body, as a multiple of its size (see below) |

When `grpcEnabled` is `true` (the default) and descriptors are loaded (via directory config or runtime API upload), MockServer inserts `GrpcToHttpRequestHandler` and `GrpcToHttpResponseHandler` into the HTTP/2 pipeline to intercept and convert gRPC requests. The `GrpcProtoDescriptorStore` is initialized in `HttpState` and provides method descriptors for protobuf-to-JSON conversion.

**Load-time descriptor validation.** Every descriptor set reaches the store through `loadFileDescriptorSet` (REST upload, `.dsc`/`.desc` files and directories, and `.proto` files compiled by `GrpcProtoFileCompiler`; descriptors are node-local and are not replicated by the clustered state backend). It resolves all of the set's new files, runs `GrpcDescriptorValidator` over them, and only then registers them, so a set that fails resolution or validation loads nothing. The rules, which protobuf-java does not enforce itself:

- a `map_entry` message type has exactly a singular `key` field (number 1) of an integer, `bool` or `string` type and a singular `value` field (number 2) that is not a group, and no other fields, oneofs, extensions, extension ranges, nested messages or nested enums (this applies to every `map_entry` type, whether or not a field uses it);
- a `map_entry` type is used only as the element type of the repeated `TYPE_MESSAGE` map field `protoc` generates for it (declared in the same message, named so that `protoc` derives the entry name from it, and not an extension); a method may still name it as its input or output type, as `protoc` allows;
- every oneof has at least one field; a message type declares at most `MAX_FIELDS_PER_MESSAGE` (4,096) fields, proto3 `optional` fields included, and at most `MAX_ONEOFS_PER_MESSAGE` (1,024) real oneofs (`getRealOneofs()`). The synthetic oneof of each proto3 `optional` field holds exactly one field, so the field limit bounds those. These limits are compatibility bounds, not a memory bound for request conversion;
- the set's files do not import each other in a cycle, and no file's chain of imports, including files loaded earlier, is longer than `MAX_IMPORT_DEPTH` (512). Import order is computed without recursion, so a long chain is refused with this error rather than a `StackOverflowError`.

A failure is a `GrpcDescriptorValidationException` (a `GrpcException` with `INVALID_ARGUMENT`) naming the type and rule; `PUT /mockserver/grpc/descriptors` answers it `400`, and the directory loaders skip the file with a `WARN`. Validation runs once per load and adds nothing to request handling.

#### gRPC conversion budget

Every protobuf-to-JSON and JSON-to-protobuf conversion goes through `GrpcJsonMessageConverter.toJson` / `toProtobuf`, so every caller (HTTP/2 and HTTP/3 requests, bidi streams, forwarded messages, response bodies) shares one budget. It keeps the memory and output of one conversion linear in the message's size, whatever the shape of its descriptor, and never above a fixed share of the heap. A body of several messages (a client stream, or a server stream's recorded response) is converted by `toJson(List<byte[]>, Descriptor)`, which prints every message into one bounded builder, so the messages share one JSON limit sized from the whole body.

```mermaid
flowchart LR
    A["message bytes or JSON"] --> B{"cannot exceed?
(per-type bound)"}
    B -- yes --> D["JsonFormat parse"]
    B -- no --> C["cost scan
(no decoding)"]
    C -- over a limit --> R["GrpcConversionLimitException
RESOURCE_EXHAUSTED + WARN"]
    C -- within --> D
    D --> P["print into BoundedJson
(protobuf to JSON)"]
    P -- over the JSON limit --> R
```

| Limit | Scales as | Enforced by |
|-------|-----------|-------------|
| Decoded memory | `min(maxGrpcConversionMemoryFactor × max(size, maxGrpcMessageSize / 64), heap / 8)` bytes per message; JSON counts as no more than `maxGrpcMessageSize × maxGrpcConversionJsonFactor` characters | `GrpcProtobufCostScanner` / `GrpcJsonCostScanner` before parsing; serialized size after a JSON parse |
| Printed JSON | `min(maxGrpcConversionJsonFactor × max(size, maxGrpcMessageSize / 64), heap / 16)` characters, per message and per body | the indentation lower bound in the protobuf scan, then `BoundedJson` while printing |
| Conversions in progress | `heap / 4` bytes reserved in total: each message's decoded estimate (or its per-type bound, when that is below `heap / 32`) while it is decoded, and three bytes for each JSON character while it is built, six once the JSON may hold a character above one byte | `GrpcConversionReservation`; amounts below `heap / 128` are not reserved |
| Nesting | 100 levels in total, `Any` contents included | both scanners (`GrpcConversionCharge.checkDepth`) |
| Stack / heap exhaustion | any `StackOverflowError` or `OutOfMemoryError` during a conversion | mapped to `GrpcConversionLimitException` in the converter |

- **Cost model** (`GrpcConversionCostModel`): the bytes protobuf-java retains for each decoded part, as an upper bound. Each message is charged its instance (by what its descriptor declares) and, once it holds a field, its field map; each field occurrence its map entry, and each repeated field its list once per message; each value its box, or only its reference for a value protobuf shares (a one-byte varint, a bool, a declared enum value); each string or bytes its object and content, a string with any non-Latin-1 byte at two bytes per character. Only the largest copy the printer or reader makes of one value is also charged, as each is released before the next is made: from protobuf, the type URL of an `Any` and the joined paths of a `FieldMask`, the only strings the printer escapes with Gson, each escaped (up to six characters for each character) into a writer with spare capacity and then copied, and a bytes value with its base64 builder and string; from JSON, the string or name Gson reads, built with spare capacity and then copied, at two bytes for each character if any is above Latin-1. Arrays of at least half a G1 region are charged whole regions (`GrpcConversionBudget.heapTaken`). An unknown field is charged its own sorted-map entry and list. An enum number an open enum does not declare is charged once per distinct number per enum type, by the length of that enum's name and full name, as protobuf-java creates a value descriptor named after them; a closed enum keeps such numbers in one unknown field per message, charged once. JSON parsing is charged the Gson tree it builds first and the message, as both are held at the parse's peak. In the per-character bound, an element or entry is charged as the first of its array or object, with no comma, and the first element of a `ListValue` or entry of a `Struct` shares its charge with nothing but its own characters, as their brackets are charged with the value that holds them. `GrpcConversionCostCalibrationTest` pins every weight: it fails if the heap any common element shape retains, from protobuf or from JSON, is above its estimate.
- **Fast path**: per descriptor closure the model derives the most a message can cost per byte (or per JSON character) and how deep it can nest, charging each unit of input only what no other unit is charged. A message that cannot reach its limits by that bound, and whose bound is below 1/32 of the heap ceiling, is parsed without a scan and reserves the bound; a type that nests messages has a bound above the default memory factor, so its messages above `maxGrpcMessageSize / 64` are scanned. For JSON of a type that reaches a `google.protobuf.Any`, when the converter knows the files its type registry was built from (`GrpcProtoDescriptorStore` passes them), the bound counts the `@` and escape characters, which bound the number of `Any` objects and how deep they nest, and charges each the most any registered type can cost; JSON above that bound is scanned. From protobuf, a message small enough that its JSON, at the most a byte of its type can print as, cannot reach the JSON limit or the reserve threshold is printed straight into a `StringBuilder`; any other is printed into `BoundedJson`.
- **`Any`**: the printer decodes each `Any`'s content again. The protobuf scan follows the content on the wire, at the cumulative depth; if a singular field on the way to an `Any` appears twice in one message (protobuf would merge them), or an `Any` descriptor is not the standard two-field shape, it falls back to charging the content from the decoded message. The JSON scan follows content streamed after a leading `@type`, otherwise it reads that `Any` whole as protobuf's parser does.
- **Format**: every converted JSON is user-visible (request matching, the recorded log, the dashboard, verification output, bidi rules), so the printer keeps its pretty format; the budget only bounds it. Messages within the limits convert byte-for-byte as before.
- **HTTP/3 bidi streams**: `Http3GrpcBidiStreamHandler` starts a response chain for each inbound message without waiting for the last one, so the JSON of the inbound messages whose responses are delayed, plus 128 characters for each chain, has the JSON limit of one message of `maxGrpcMessageSize`, for each stream and for all streams together (`GrpcConversionBudget.forLargestMessage(...).holdJson`, given back by `releaseHeldJson` as each chain finishes); past it the stream ends with `RESOURCE_EXHAUSTED`. The handler keeps each delayed chain step's `ScheduledFuture` and cancels them, giving back what the stream held, when the stream ends, finishes or fails. The HTTP/2 handler reads the next frame only once a frame's responses are written, so it needs no such limit.
- **Errors**: a malformed message is still reported by protobuf's own parser with the same error as before; the scans stop quietly on input protobuf would reject. A refusal names the property or heap share that set the limit. A limit set by a heap share is reported to the client with its remedy, raising the JVM maximum heap (`-Xmx`), and without its size, which only the server's warning includes (`GrpcConversionLimitException.limitDetail()`). The bidi handlers report a refused inbound message as `RESOURCE_EXHAUSTED` and a refused response message as `INTERNAL` (`GrpcConversionLimitException.asResponseFailure()`); they map status by `GrpcException.getStatusCode()`, not by message text.

## Cross-Protocol Session Correlation

Cross-protocol session correlation allows protocol events (DNS queries, WebSocket connects, gRPC requests, HTTP requests) to trigger scenario state transitions, enabling multi-protocol test flows.

### Model

| Class | Package | Description |
|-------|---------|-------------|
| `CrossProtocolTrigger` | `org.mockserver.model` | Enum: `DNS_QUERY`, `WEBSOCKET_CONNECT`, `GRPC_REQUEST`, `HTTP_REQUEST` |
| `CrossProtocolScenario` | `org.mockserver.model` | Binds a trigger + optional match pattern to a scenario name and target state |
| `CrossProtocolEventBus` | `org.mockserver.mock` | Singleton event bus: listeners register scenario transitions, `fire()` advances matching scenarios |

### How It Works

```mermaid
sequenceDiagram
    participant Client
    participant Handler as Protocol Handler
    participant Bus as CrossProtocolEventBus
    participant SM as ScenarioManager
    participant Matcher as RequestMatchers

    Client->>Handler: DNS query / WS connect / gRPC / HTTP
    Handler->>Bus: fire(trigger, identifier)
    Bus->>SM: setState(scenarioName, targetState)
    Note over SM: Scenario state advanced
    Client->>Handler: Subsequent HTTP request
    Handler->>Matcher: firstMatchingExpectation(request)
    Note over Matcher: Matches expectation gated on new scenario state
```

### Configuration

Cross-protocol scenarios are configured on expectations via the `crossProtocolScenarios` field:

```json
{
  "httpRequest": { "path": "/api/users" },
  "httpResponse": { "statusCode": 200 },
  "crossProtocolScenarios": [
    {
      "trigger": "DNS_QUERY",
      "matchPattern": "api.example.com",
      "scenarioName": "DnsFlow",
      "targetState": "DnsObserved"
    }
  ]
}
```

Convenience builders are provided for common patterns:

- `CrossProtocolScenario.onDnsQuery(queryName, scenarioName, targetState)`
- `CrossProtocolScenario.onWebSocketConnect(scenarioName, targetState)`
- `CrossProtocolScenario.onGrpcRequest(serviceName, scenarioName, targetState)`
- `CrossProtocolScenario.onHttpPath(pathPattern, scenarioName, targetState)`

### Event Bus Lifecycle

- **Registration**: scenarios are registered with `CrossProtocolEventBus.getInstance()` when expectations are added (via `ExpectationDTO.buildObject()`)
- **Firing**: protocol handlers call `fire(trigger, identifier)` on successful events
- **Reset**: `HttpState.reset()` calls `CrossProtocolEventBus.getInstance().reset()` to clear all listeners
- **Scenario manager**: each `HttpState` registers its `ScenarioManager` as it starts (`registerScenarioManager`) and unregisters it as it stops; the bus uses the most recently registered manager of a server still running, so stopping a newer server hands the scenario state back to an older one still running, and a stopped server is not kept in memory; the managers kept for that fallback are held weakly, so one whose server was never stopped is dropped once nothing else refers to it (though a server never stopped is still kept by its own event-log thread: see plan row 460)
- **Known limitation: servers in one JVM share scenario state**: declarative captures (`CaptureProcessor`), the `scenario` template helper (`ScenarioTemplateHelper`) and `fire()` all use that one manager, but each server's `scenarioState` matching uses its own `RequestMatchers` manager. So while two servers run in one JVM, a capture or template `scenario` call on either server reads and writes the newer server's state. The newer server's templates and `scenarioState` matchers see the older server's captures, and the older server's own `scenarioState` matchers do not. The cross-protocol listener list is also JVM-wide, so one server's `reset()` clears every server's listeners. Servers that run one after another are isolated
- **Pattern matching**: if `matchPattern` is set, the event identifier must contain the pattern; if unset, all events of that trigger type match

## Known API Inconsistencies and Open Questions

### `KeysToMultiValues.withEntry(NottableString, List)` — missing empty-list guard

`KeysToMultiValues.withEntry(NottableString name, List<NottableString> values)` (`KeysToMultiValues.java:256-261`) calls `appendAll(name, values)` whenever `values != null`, with no check for an empty list. `appendAll` stores one key/value pair per value, so `withEntry(name, emptyList())` stores nothing: the name is silently dropped (while still marking the collection modified). Two other call sites were changed to store `string("")` for an empty value list so the name survives; this overload was not, so the behaviour differs by entry point.

The varargs overload `withEntry(NottableString name, NottableString... values)` (`KeysToMultiValues.java:264-267`) guards with `ArrayUtils.isNotEmpty(values)` before delegating to the List overload, so `withEntry(name)` (zero varargs) is a safe no-op. The inconsistency only surfaces through the List overload directly.

### `Body.getRawBytes()` on matcher-side body types

`Body.getRawBytes()` (`Body.java:38-40`) returns `toString().getBytes(UTF_8)`, which produces the Jackson JSON serialisation of the object. Neither `MultipartBody` nor `LogEntryBody` overrides this method.

`BodyDecoderEncoder.bodyToBytes()` (`BodyDecoderEncoder.java:88`) calls `body.getRawBytes()` as its fallback for any body whose `getValue()` is not a `String`. `MultipartBody.getValue()` returns `Parameters` (not a String), so a `MultipartBody` on the response encode path would reach this branch and emit its JSON serialisation bytes. `LogEntryBody.getValue()` returns `Object`; same result unless the value happens to be a `String`.

Both `MultipartBody` and `LogEntryBody` are matcher-side types and do not appear as response bodies in normal production use, so this fallback is not exercised on a live path. It is reachable via the API (a client can set any `Body` subtype as a response body), but the output in that case — JSON bytes — is incidental, not a design intent.
