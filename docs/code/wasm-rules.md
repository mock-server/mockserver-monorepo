# WASM Custom Rule Engine

## Overview

MockServer supports WebAssembly (WASM) modules as custom body matchers. Users upload compiled WASM binaries via the control-plane REST API, then reference them by name in expectation body matchers. The WASM module receives the HTTP request body and returns a match/no-match decision.

This feature uses the **chicory** pure-Java WASM interpreter (no JNI or native code required), keeping MockServer's "runs anywhere Java runs" promise.

## Packaging — chicory must NOT be optional

`com.dylibso.chicory:runtime` is declared in `mockserver-core/pom.xml` as an ordinary (non-optional)
dependency, and must stay that way.

Maven keeps an `<optional>true</optional>` dependency on its own module's classpath but does not
propagate it to consumers. Declaring chicory optional therefore left `mockserver-netty` — the module the
standalone `jar-with-dependencies` and every Docker image are assembled from — without an interpreter,
while still shipping the `org.mockserver.wasm` classes. Module upload and expectation registration both
still succeeded, so the feature looked healthy right up to the point of use, where every match failed
closed on a `NoClassDefFoundError`. Because it fails closed rather than erroring, the symptom is a silent
non-match plus a `WARNING` in the log — easy to mistake for a faulty module.

This is deliberately *unlike* GraalJS (see [response templates](../../jekyll-www.mock-server.com/mock_server/response_templates.html)),
which is genuinely optional: GraalVM is ~262 MB and gets its own `-graaljs` image variant plus a
documented add-on step. chicory is ~365 KB and WASM is gated off by default (`wasmEnabled=false`), so
bundling it is inert until opted into and the size argument does not apply.

Guarded by `WasmRuntimeShippedWithServerTest` in **mockserver-netty** — it must live in a *consumer* of
core, because chicory is present in core's own test JVM regardless of how it is declared, so an
equivalent test there cannot fail.

That is a general property of optional dependencies, not something specific to chicory, and it can be
re-verified by inspection at any time: `polyglot`, `js` and `slf4j-jdk14` are all still declared
`<optional>true</optional>` in `mockserver-core/pom.xml`, and all three appear on core's own test
classpath (`./mvnw dependency:build-classpath -pl mockserver-core -Dmdep.includeScope=test`). So for any
optional dependency backing a shipped feature, a test in the declaring module is structurally incapable
of detecting its absence from the assembled artifact — the guard has to sit in a module that consumes it.

This bug class has precedent here: see `changelog.md` (issue #2097), where the shaded standalone jar lost
its SLF4J provider by exactly the same mechanism — `slf4j-jdk14` declared optional, not propagated,
logging silently degraded to a no-op in the shipped artifact while every in-module test passed.

## Architecture

```mermaid
flowchart LR
    Client["API Client"] -->|"PUT /mockserver/wasm/modules?name=myRule"| HttpState
    HttpState -->|"store bytes"| WasmStore
    Request["Incoming HTTP Request"] --> Matcher["HttpRequestPropertiesMatcher"]
    Matcher -->|"body type = WASM"| WasmBodyMatcher
    WasmBodyMatcher -->|"get bytes by name"| WasmStore
    WasmBodyMatcher -->|"callMatch(body)"| WasmRuntime
    WasmRuntime -->|"chicory Parser/Instance"| Chicory["chicory interpreter"]
```

## Module ABI

Two export shapes are supported, both returning non-zero for a match. The runtime
**prefers the richer `match_request` export** when present and otherwise falls back to
the legacy body-only `match`, so existing body-only modules keep working unchanged.

### Legacy body-only — `match`

```wat
(func $match (export "match") (param $ptr i32) (param $len i32) (result i32)
  ;; Read $len bytes (the request body) from linear memory starting at $ptr
  ;; Return 1 for match, 0 for no match
)
```

The request body is written into the module's linear memory at offset 0 as UTF-8 bytes before calling `match`.

### Richer request envelope — `match_request`

```wat
(func $match_request (export "match_request") (param $ptr i32) (param $len i32) (result i32)
  ;; Read $len bytes (a UTF-8 JSON envelope) from linear memory starting at $ptr
  ;; Return 1 for match, 0 for no match
)
```

When a module exports `match_request`, the runtime writes a **JSON envelope** into
linear memory at offset 0 and calls `match_request(0, len)`. This lets a module inspect
the request method, path, query-string parameters, headers and cookies in addition to
the body. The envelope shape (**version 2**):

```json
{
  "version": 2,
  "method": "POST",
  "path": "/orders",
  "queryStringParameters": { "tenant": ["acme"] },
  "headers": { "X-Tenant": ["acme"], "Accept": ["application/json"] },
  "cookies": { "session": "abc123" },
  "body": "..."
}
```

- `version` — the envelope version the runtime emitted (`WasmRuntime.ENVELOPE_VERSION`).
  Present since version 2; absent in the original (version 1) envelope, so a module can
  treat a missing `version` as `1`.
- `queryStringParameters` — each parameter name mapped to an **array** of values
  (preserving repeated parameters, e.g. `?id=1&id=2`). Added in version 2.
- `headers` — each header name mapped to an **array** of values (preserving multi-valued
  headers).
- `cookies` — each cookie name mapped to its **single** string value. Added in version 2.
- `body` — the request body string, or JSON `null` when absent.

**Envelope versioning is additive and backward compatible.** Each version is a strict
superset of the previous one — new top-level fields are only ever added, never removed or
renamed — so a module built against version 1 (which reads only `method`/`path`/`headers`/`body`
and ignores unknown fields) keeps working unchanged against a version-2 envelope. A module
that only reads `body` behaves like a body-only matcher. The `mockserver-core`
`WasmRuntimeRequestV2AbiTest` guards this: it asserts the version-1 example module still
matches when driven with a version-2 envelope.

### Response shaping — `shape_response` (ABI v3)

WASM modules are pure predicates by default (`match_request` → bool). A module may **additionally**
export an optional response-shaping function, letting it compute the response rather than only matching
the request — the deeper extensibility play (WASM-computed dynamic responses).

```wat
(func $shape_response (export "shape_response") (param $ptr i32) (param $len i32) (result i64)
  ;; Read $len bytes (a UTF-8 JSON shape envelope) from linear memory at $ptr.
  ;; Write the response JSON somewhere in linear memory; return a packed (ptr << 32) | len
  ;; pointing at it. Return 0 to leave the response unchanged.
)
```

After a request matches an expectation whose WASM-body module exports `shape_response`, MockServer calls
it with a **shape envelope** (version 3) describing the response the expectation *would* return:

```json
{
  "version": 3,
  "request":  { "version": 2, "method": "POST", "path": "/shape", "queryStringParameters": {}, "headers": {}, "cookies": {}, "body": "{}" },
  "response": { "statusCode": 201, "headers": { "Content-Type": ["application/json"] }, "body": "{\"name\":\"acme\"}" }
}
```

- `request` — the **same** envelope `match_request` modules receive (so a module can shape based on any
  request part), nested under `request` with its own `version: 2`.
- `response` — the materialised response (after any templating/schema/GraphQL synthesis): `statusCode`,
  multi-valued `headers`, and `body` (string or `null`).

The module returns a **possibly-partial** response JSON; MockServer applies it with these semantics:

| Field | Present | Absent / `null` |
|-------|---------|-----------------|
| `statusCode` | replaces the status code | status unchanged |
| `headers` | each entry is **merged** — overwrites a same-named header, adds new ones; an entry with an empty or `null` values list **removes** that header | unmentioned headers left intact |
| `body` | replaces the body (sent as-is; set `Content-Type` via `headers` if needed) | body unchanged |

**Return ABI.** The module writes its response JSON into its own linear memory and returns a packed
`i64` = `(ptr << 32) | len`. A return of `0` means "no change" (opt out). MockServer reads `len` bytes
at `ptr`, capped at `SHAPE_MAX_RETURN_BYTES` (**1 MiB**).

**Fail-safe.** Shaping never fails a request. A missing export or a `0` return is a silent no-op; any
trap, out-of-bounds/oversized return, or invalid/non-object JSON leaves the response **unshaped** and
logs a single WARN **per module** (subsequent failures of the same module are silent). This mirrors the
fail-closed predicate design — a broken shaper degrades to the unshaped response, never a 500.

**Both exports.** A module can export **both** `match_request` and `shape_response`: MockServer matches
first, then shapes with the same module (the module referenced by the expectation's WASM body).

**Scope.** Shaping is wired into `HttpResponseActionHandler.handle(...)` — the point where a **static
`RESPONSE` action** is materialised — so it applies to matched expectations with a static response (after
any inline templated-file/JSON-schema/GraphQL synthesis has run, the module sees and can rewrite the
final response). Template/class-callback/forward action types materialise their response elsewhere and are
already dynamic, so they are intentionally out of scope for this hook.

### Authoring SDK

`examples/wasm/sdk-rust/` is a minimal, dependency-free Rust crate
(`mockserver-wasm-sdk`) that gives module authors typed accessors over the envelope
(`Request::method/path/query_param/header/cookie/body`, plus `Request::version`) and an
`export_match_request!` macro that wires up the ABI. `query_param`/`cookie` require envelope
version 2; against an older (version-1) envelope they return `None`, so a rule stays backward
compatible. Two sample modules build on the SDK:

- `examples/wasm/rust-request/` matches on method + path + header (envelope v1 fields) and
  ships a prebuilt `match-request.wasm`.
- `examples/wasm/rust-request-v2/` matches on method + path + query parameter + cookie
  (envelope v2 fields) and ships a prebuilt `match-request-v2.wasm`.
- `examples/wasm/rust-shape-response/` exports **both** hooks (ABI v3): it matches `POST /shape` and
  shapes the response — setting `X-Shaped: true` and rewriting the JSON body's `name` field into a
  greeting — and ships a prebuilt `shape-response.wasm`.

For shaping the SDK adds `ShapeEnvelope`/`ShapeResponse` readers (with `body_unescaped` to decode a JSON
body for further parsing), a no-alloc `ResponseBuilder` (`status`/`header`/`body`/`finish`), the
`write_parts` string-splicing helper, and the `export_shape_response!` and
`export_match_and_shape_response!` macros (use exactly one `export_*` macro per crate — each defines the
`no_std` panic handler).

`mockserver-core` uses all three prebuilt binaries as ABI-guard test resources.

### Memory requirements

The module must declare at least one page of linear memory. The maximum memory is controlled by the `wasmMaxMemoryPages` configuration property (default: 256 pages = 16 MiB).

## Components

### WasmStore

`org.mockserver.wasm.WasmStore` -- thread-safe singleton backed by `ConcurrentHashMap<String, byte[]>`. Stores raw WASM module bytes keyed by user-chosen names. Reset on `/mockserver/reset`.

The stored modules are bounded by count, per-module size, total size and the total weight of their parsed forms. The limits scale with the maximum heap (`-Xmx`), because a parse needs many times the module's size in heap while it runs and the parsed form is kept. The weight limit is the parse cache's own, so every stored module stays cached and an honest module is never re-parsed on each call. `checkCanStore(name, length)` applies the count and size limits without storing, and `checkCanStore(name, length, weight)` adds the weight limit, so the upload endpoint refuses an over-limit upload before parsing it. `put(name, bytes, weight)` applies them all again under the store lock (the two-argument `put` estimates the weight from the size alone). Every refusal message names the heap fraction and says the limit can be raised with `-Xmx`. A `put` that would break a limit throws `WasmModuleLimitException` and leaves the store unchanged. A `put` that replaces different bytes drops the old bytes' cache entry:

| Limit | Value | Notes |
|-------|-------|-------|
| `MAX_MODULES` | 256 | The parse cache's entry limit, `WasmRuntime.MODULE_CACHE_MAX`. Replacing a module under an existing name does not count again. |
| `MAX_MODULE_BYTES` | max heap / 1024, between 256 KiB and 4 MiB (1 MiB at a 1 GiB heap); at the 4 MiB ceiling, the slowest module shapes measured (control-flow and branch shapes at the pre-check's limits) parsed in up to about 2.5 s on a heavily loaded machine, inside the default 5 s execution budget | Also applied to the inline `module` of `POST /wasm/test`. Uploads are first bounded by `maxRequestBodySize` (default 10 MiB). |
| `MAX_TOTAL_WEIGHT` | `WasmRuntime.MODULE_CACHE_MAX_WEIGHT`, max heap / 10 | The summed `parsedWeight` of all loaded modules. |
| `MAX_TOTAL_BYTES` | max heap / 16, between `MAX_MODULE_BYTES` and 128 MiB | The sum of all loaded modules' bytes. The weight limit is usually reached first. |

The weight is an estimate of the parsed form. The heap a module uses while running is bounded by the declaration and runtime limits under `WasmRuntime`. Reads are lock-free; writes are `synchronized` so the totals stay exact. Storing or removing a module also clears its once-per-module shaping warning (see `WasmResponseShaper`), and `reset()` clears them all.

### WasmRuntime

`org.mockserver.wasm.WasmRuntime` -- parses the module with chicory's `Parser` and runs it via an `Instance`. Creates a fresh WASM instance per invocation for thread safety. Fails closed (returns `false`) on any error. Production call sites use `WasmRuntime(byte[], Configuration)`, so the memory and execution limits come from the live configuration; the other constructors read the static store.

The parsed module is cached in `MODULE_CACHE` (a `ModuleCache`), an access-ordered LRU keyed by the SHA-256 of the bytes and bounded by 256 entries **and** by weight: each entry is weighed by `parsedWeight` (64 bytes per byte of code and declarations, 4 per byte of data segments and non-`name` custom sections, 8 per local, 64 per element-segment entry and 24 per `drop` or `select`, which the parsed form gives its own operand array), the total is capped at a tenth of the maximum heap (`MODULE_CACHE_MAX_WEIGHT`), and a module heavier than that cap is refused (`TOO_LARGE`) before it is parsed. A runtime made with `WasmRuntime.unshared` keeps its parse to itself and never touches the shared cache: the upload endpoint validates with one and calls `cacheParsedModule()` only while the store still holds those exact bytes (checked under the store lock with `ifStored`), so a refused or replaced upload never displaces a stored module, and `POST /wasm/test` uses one for an inline module. Before it parses, an unshared runtime reserves its weight from `UNSHARED_WEIGHT`, a second budget of a tenth of the heap shared by every unshared runtime, waiting within the execution budget and failing as `BUSY` (503) if the room does not come free in time. The endpoints call `release()` once the response is built (an upload after caching), which gives the reservation back and drops the parsed form. The key is the hash plus `wasmMaxMemoryPages`, because the pre-check that admitted the entry depends on that limit; `invalidate` removes a module's entries under every limit. The hash is memoised per byte array (a weak identity map), so a stored module is hashed once, not on every call. A cache miss first runs the `WasmModuleInspector` pre-check, then parses under a process-wide single-permit `PARSE_PERMIT`, held until the parse really ends even if its caller has timed out. The cache lookup, the pre-check, an unshared runtime's weight reservation and `PARSE_PERMIT` are all taken on the calling thread before a worker is (`admit`), so a call waiting for heap or for the permit never holds one of the pool's workers, and a few slow or large parses cannot starve other modules' calls. The waits end at the same deadline as the rest of the call. The permit is then handed to the worker that parses; if the call gives up before that worker starts (budget expired, or the pool refused the task), the caller gives the permit back instead, and an `AtomicBoolean` makes sure exactly one of the two releases it. The parser cannot be interrupted, so how long an overrunning parse holds the permit is bounded only by the pre-check's limits, which keep the slowest measured shapes to about 2.5 s on a heavily loaded machine; cache hits never take it, so a slow parse never stalls other modules' hits. A failed parse caches nothing, and nor does a validation parse whose caller has already given up on it (a 413 or 503). With `wasmExecutionTimeoutMillis` disabled the budget cannot bound the wait for the permit, so a parse waits at most `UNBUDGETED_PARSE_PERMIT_WAIT_MILLIS` (5 s) and then fails as `BUSY`.

`WasmModuleInspector` reads the type, import, table, memory, export, element, code, data and `name` sections in full, and only the count of the function, global and tag sections. In the code section it decodes every instruction and its immediates, using chicory's own opcode table (`OpCode.byOpCode` and `OpCode.signature`) so it reads the same bytes the parser will, but it does not check them. It does not read the start or data-count sections, the contents of other custom sections, or global types or initialisers; those are left to the parser. It allocates nothing in proportion to any count, and the walk is linear in the module's size. It rejects a module where:
- it holds more than `MAX_CUSTOM_SECTIONS` (64) custom sections, `name` included. Real modules hold a dozen or fewer;
- an instruction cannot be decoded: an opcode the parser's table does not hold, or immediates that run past the end of the function body;
- a function body is not closed by an `end` at its last byte: an `end` closes the function early, or the body's last instruction leaves a block open. Such bodies can cost the parser far more than their size;
- its branches together exceed `MAX_BRANCH_HOPS` (2^28): the sum over every branch label (`br`, `br_if`, `br_table` labels and default, `br_on_null`, `br_on_non_null`, `br_on_cast`, `br_on_cast_fail` and `try_table` catches) of the number of enclosing blocks it leaves. The walk tracks nesting depth (each `block`, `loop`, `if` and `try_table` opens a level and each `end` closes one), and a label past the function counts as leaving every block. Nesting depth itself is not limited, because compiled `switch` statements are legitimately deep; real modules measured stay under 9 × 10^5;
- its function bodies together exceed `MAX_CONTROL_FLOW_WORK` (2^29): the sum over bodies of the body length times its count of `loop` (and `try_table`), `if` and `block` instructions, weighted 9 : 3 : 1 and divided by 27. Only real instructions count, so operands such as `i32.const 3` or `br_table` labels do not. Some control-flow shapes cost the parser far more than their size, and this bounds them; real modules measured stay under 2.7 × 10^7;
- any vector count or byte length is larger than the bytes left in its section or subsection;
- a value type it reads (in a function type, import, local declaration, element segment or typed `select`), or an element kind, is not a single-byte known code (so the pre-check and the parser always read the same bytes);
- a `name` section map is not in strictly increasing index order;
- a type is a GC `struct` or `array` type. Instances of these are allocated outside every limit here, so GC types are refused;
- a type declares supertypes, a recursive type group holds more than one type, or a value type it reads, a block type included, refers to a declared type (`ref $t` / `ref null $t`). Checking these can cost far more than their size. Refusing them in function types is what bounds that cost; global types are not read, and instructions are decoded but not checked, but without such types to compare they add nothing. Abstract reference types (`funcref`, `externref`, `ref null func` and so on) are accepted. Rust, TinyGo, AssemblyScript and emscripten do not emit these forms by default;
- a function type declares more than `MAX_FUNCTION_TYPE_ARITY` (32) parameters or results;
- a function body is larger than `MAX_FUNCTION_BODY_BYTES`: max heap / 32768, between 8 KiB and 64 KiB (32 KiB at a 1 GiB heap). Checking a malformed body can need a few kilobytes of heap per body byte, and this cap bounds that per body. The 400 message says the limit follows the heap and can be raised with `-Xmx`;
- the `name` section repeats a subsection, has subsections out of order, or has an index above 2^31 - 1;
- a declaration is over one of these limits, all relative to `wasmMaxMemoryPages` (`P`):

| Declaration | Limit |
|-------------|-------|
| Locals in one function (summed over groups) | `max(1024, min(50000, 16 × P))` |
| Locals in the module | `8192 × P` |
| Tables | 16 |
| Initial table elements, summed over tables | `4096 × P` |
| Element-segment entries, summed | `4096 × P` |
| Globals | `1024 × P` |

`WasmRuntime.validate(byte[], Configuration)` runs the pre-check and the parse through the same execution budget and worker pool as an invocation, with the live configuration's limits, caches the result and returns its weight. Every failure becomes a `WasmValidationException` whose message is safe to return: `INVALID` (the pre-check's message, or the parser's own malformed/invalid-module message cut to 256 characters; anything else gets a fixed message, with the detail at DEBUG), `TOO_LARGE` (the parsed form would be heavier than `MODULE_CACHE_MAX_WEIGHT`, an `Error` such as `OutOfMemoryError`, or the parse overran the budget), or `BUSY` (the budget expired before the parse could start, because another parse held the permit or the pool was saturated). A module that parses can still fail to instantiate — for example, one that imports functions, which MockServer does not provide — and then fails closed when used.

Each WASM instance is built with three host limits, so nothing a call mutates reaches the cached module or a later call:
- **Linear memory**: `MemoryLimits(min(declared.initialPages, effectiveMax), min(declared.maximumPages, wasmMaxMemoryPages))`, capping memory at `wasmMaxMemoryPages` while keeping the module's declared initial pages.
- **Tables**: a `TableFactory` gives each instance a fresh `Table` whose maximum is capped at `4096 × P / tableCount` elements, so a table grown in one call starts at its declared size in the next.
- **Call depth**: `BoundedInterpreterMachine` charges every non-tail call the module's **largest** frame, `16 + max over defined functions of (params + locals + 3 × deepest block nesting)` slots (a `v128` counts as 2), computed once per parse. It traps, failing closed, once the charged frames plus the shared operand stack would pass `4096 × P` slots, about as much heap as the linear-memory limit. Charging the largest frame keeps tail calls (`return_call*`), which replace the current frame with another function's, inside what was charged; the cost is that a module whose largest function has many locals or deep nesting gets a shallower call depth. `callMatch(WasmRequest)` builds the JSON envelope and invokes `match_request` when the module exports it; `callMatch(String)` is a body-only convenience that delegates to `callMatch(WasmRequest.ofBody(body))`. If `match_request` is absent it falls back to writing only the body and calling `match`. `callShape(WasmRequest, WasmResponse)` invokes the optional `shape_response` export (ABI v3), returning the parsed shaped `WasmResponse` — or `null` when the module does not export it or opts out (`0`) — and throwing `WasmShapeException` on a trap/oversized/garbage return (the size-cap/out-of-bounds/parse branches are unit-tested via the package-private `readShapedResult(Memory, long)`).

### WasmResponse

`org.mockserver.wasm.WasmResponse` -- immutable view of the response parts a `shape_response` module reads and rewrites (`statusCode`, `headers`, `body`). Used both as the shape-envelope input (the response the expectation would return) and as the parsed module output. Null fields on the parsed output mean "leave unchanged".

### WasmResponseShaper

`org.mockserver.wasm.WasmResponseShaper` -- applies a module's `shape_response` output to a materialised `HttpResponse`, in place. Snapshots the response into a `WasmResponse`, calls `WasmRuntime.callShape`, and merges the result (replace status/body, merge headers). Fail-safe: catches everything, leaves the response untouched on failure, and warns **once per module upload** (a static dedup set keyed by name, cleared for a name when it is stored or removed and cleared entirely on reset, so a re-uploaded module warns again and the set stays no larger than the store). Wired in from `HttpResponseActionHandler.handle(...)` — the response-materialisation layer — only when `wasmEnabled`, the matched request carries a `WasmBody`, and its module is loaded.

### WasmShapeException

`org.mockserver.wasm.WasmShapeException` -- signals a genuine shaping failure (trap, out-of-bounds/oversized region, or non-object/invalid JSON), distinct from the "no export / opt out" no-ops (which `callShape` signals by returning `null`). Tells `WasmResponseShaper` to fall back and warn once.

### WasmRequest

`org.mockserver.wasm.WasmRequest` -- immutable view of the request parts a module can inspect (`method`, `path`, `queryStringParameters`, `headers`, `cookies`, `body`). `WasmBodyMatcher` builds one from the `MatchDifference` request context (populating query parameters and cookies from the matched `HttpRequest`); the `wasm/test` endpoint builds one from the supplied sample request. The fluent `withQueryStringParameter`/`withHeader`/`withCookie` builders add values.

### WasmBody

`org.mockserver.model.WasmBody` -- domain model for a WASM body matcher. Extends `Body<String>` with type `Body.Type.WASM`. The value is the module name.

### WasmBodyMatcher

`org.mockserver.matchers.WasmBodyMatcher` -- extends `BodyMatcher<String>`. Checks `ConfigurationProperties.wasmEnabled()` first; if WASM is disabled, returns `false` (no match). Otherwise looks up the module bytes from `WasmStore`, creates a `WasmRuntime`, and calls `callMatch()` with the request body string.

### WasmBodyDTO

`org.mockserver.serialization.model.WasmBodyDTO` -- Jackson-friendly DTO for JSON serialisation of `WasmBody`.

## REST API

| Method | Path | Description |
|--------|------|-------------|
| PUT | `/mockserver/wasm/modules?name={name}` | Upload a WASM module (raw bytes in body). **201** with `{"status":"loaded","moduleName":...}`; **400** if `name` is missing, the body is empty, or the bytes are not a module the server can parse within its limits; **413** if a `WasmStore` limit (count, size or parsed weight) would be exceeded or the module is too large or complex to check; **503** if another upload is being checked, the WASM worker pool is saturated, or other checks hold the heap reserved for them, so this one could not start within `wasmExecutionTimeoutMillis` |
| GET | `/mockserver/wasm/modules` | List loaded module names (JSON array) |
| DELETE | `/mockserver/wasm/modules?name={name}` | Remove a loaded module |
| POST | `/mockserver/wasm/test` | Test a module against a sample request (no live expectation needed) |

The upload is checked against the count and size limits, then pre-checked with an unshared runtime (`checkBeforeParse`, which returns the weight), then checked against the weight limit, all before any parse; it is then parsed, stored with its weight (413 if a concurrent upload took the room), and cached only while still stored. Parsing catches malformed and over-limit modules, not every module that cannot run: one with unsatisfiable imports is accepted and fails closed when used. The response JSON is built with Jackson, so any module name is escaped correctly.

All endpoints require control-plane authentication when enabled. All WASM endpoints also require `wasmEnabled=true`; when disabled they return **403 Forbidden** with a descriptive message.

### `POST /mockserver/wasm/test`

Lets IDEs/users validate a module against a sample request without creating an
expectation. Request body:

```json
{
  "module": "<base64-encoded .wasm>",
  "request": {
    "method": "POST",
    "path": "/orders",
    "queryStringParameters": { "tenant": ["acme"] },
    "headers": { "X-Tenant": ["acme"] },
    "cookies": { "session": "abc123" },
    "body": "{}"
  }
}
```

Either `module` (base64 WASM bytes) **or** `moduleName` (a module already loaded via
`PUT /wasm/modules`) is required; `request` is optional (defaults to an empty body-only
request). An inline `module` over `MAX_MODULE_BYTES`, or one too large or complex to check, gets 413, and 503 if
the check could not start within the budget (another check running, the worker pool saturated, or concurrent tests and uploads holding all of `UNSHARED_WEIGHT`); an inline module that is not valid WASM reports `matched: false`. The module is checked and run under the server's live
`wasmMaxMemoryPages` and `wasmExecutionTimeoutMillis`, the same limits as a live match. Within `request`, `queryStringParameters`/`headers` accept either an array of
values or a single scalar per name; `cookies` maps each name to a single value. The response
is `{ "matched": true|false }`. The runtime fails closed, so an invalid module reports
`matched: false` rather than an error.

To preview **response shaping** (ABI v3), also supply a candidate `response`
(`{ "statusCode", "headers", "body" }`). The result then additionally carries a `shaped` field —
the shaped response `{ "statusCode", "headers", "body" }` the module would produce, or `null` when the
module does not export `shape_response`, opts out, or fails (fail-safe):

```json
{
  "module": "<base64-encoded .wasm>",
  "request":  { "method": "POST", "path": "/shape" },
  "response": { "statusCode": 201, "headers": { "Content-Type": ["application/json"] }, "body": "{\"name\":\"acme\"}" }
}
```
→ `{ "matched": true, "shaped": { "statusCode": 200, "headers": { "X-Shaped": ["true"] }, "body": "{\"greeting\":\"Hello, acme!\",\"shaped\":true}" } }`

## Configuration

| Property | Env var | Default | Description |
|----------|---------|---------|-------------|
| `mockserver.wasmEnabled` | `MOCKSERVER_WASM_ENABLED` | `false` | Enable WASM body matching (must opt in) |
| `mockserver.wasmMaxMemoryPages` | `MOCKSERVER_WASM_MAX_MEMORY_PAGES` | `256` | Maximum WASM linear memory pages (64 KiB each); the declaration, table and frame limits scale with it. Must be 1 to 65536: a `Configuration` setter or `PUT /mockserver/configuration` outside that range is rejected, and an out-of-range system property or environment variable is logged at ERROR and read as `256` |
| `mockserver.wasmExecutionTimeoutMillis` | `MOCKSERVER_WASM_EXECUTION_TIMEOUT_MILLIS` | `5000` | Wall-clock budget for one module invocation (parse, instantiation and guest call). On expiry the worker is interrupted and the call fails closed. `0` or less disables the budget and runs the module, and upload validation, inline on the calling thread; a parse then waits at most 5 s for another to finish (an upload that waits longer gets 503) |

## JSON expectation format

```json
{
  "httpRequest": {
    "body": {
      "type": "WASM",
      "moduleName": "myMatcher"
    }
  },
  "httpResponse": {
    "statusCode": 200
  }
}
```

## Security considerations

- WASM modules run inside the chicory interpreter sandbox -- they cannot access the host filesystem, network, or JVM internals
- Fail-closed design: any WASM error (parse failure, runtime trap, missing export) returns no-match
- The feature is disabled by default (`wasmEnabled = false`) -- users must explicitly opt in. When disabled, all WASM control-plane endpoints return 403 Forbidden, and `WasmBodyMatcher` returns no-match.
- Linear memory is capped by `wasmMaxMemoryPages` (default 256 = 16 MiB) via chicory's `MemoryLimits`, enforced at instance creation; tables and call depth are capped relative to it, declarations are pre-checked against it, and GC struct and array types, supertypes, multi-type recursive groups and references to declared types are refused
- Parsing runs one at a time, under the execution budget, with a weight-bounded cache. The pre-check's size, arity and declaration limits are what keep a parse's heap use bounded: an `Error` during a parse is reported as 413, but by then the heap it used was shared with the rest of the server
- Every invocation runs under `wasmExecutionTimeoutMillis` on a bounded worker pool; when no worker is free the call fails closed at once rather than running inline. A call waits for heap and the parse permit on its own thread, before it takes a worker, so waiting calls never use up the pool
- Every entry point (`WasmBodyMatcher`, `WasmResponseShaper`, `POST /wasm/test`) reads these limits from the live configuration
- Module uploads are checked against the store limits before they are parsed, and bounded by count, per-module size and total size (see `WasmStore`)
- Response shaping (`shape_response`) is equally fail-safe: a trap, out-of-bounds/oversized (> 1 MiB `SHAPE_MAX_RETURN_BYTES`) or invalid-JSON return leaves the response unshaped and logs once per module, so a malicious or broken shaper can neither 500 the request nor force an unbounded memory read
