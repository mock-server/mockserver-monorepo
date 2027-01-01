# LLM & Agent Mocking — Internal Architecture

## Overview

MockServer provides first-class LLM mocking through a new action type `httpLlmResponse` that produces provider-correct responses from a high-level, provider-neutral `Completion` abstraction. The feature spans codec encoding, streaming physics, conversation-aware matching, session isolation, MCP tool exposure, and dashboard rendering.

## Action Type

`httpLlmResponse` is a peer to `httpResponse`, `httpSseResponse`, etc. It lives on `Expectation` as a separate field and dispatches through `HttpLlmResponseActionHandler`.

```mermaid
flowchart LR
    REQ([Incoming POST]) --> MATCH[RequestMatchers]
    MATCH --> EXP["Expectation\nwith httpLlmResponse"]
    EXP --> HANDLER["HttpLlmResponseActionHandler"]
    HANDLER -->|non-streaming| CODEC["ProviderCodec.encode()"]
    HANDLER -->|streaming| EXPAND["StreamingPhysicsExpander"]
    EXPAND --> SSE_CODEC["ProviderCodec.encodeStreaming()"]
    SSE_CODEC --> SSE_HANDLER["HttpSseResponseActionHandler"]
    CODEC --> WIRE[HTTP Response]
    SSE_HANDLER --> WIRE
```

## Codec Registry

`ProviderCodecRegistry` is a singleton that maps `Provider` enum values to `ProviderCodec` implementations. Each codec exposes:

- `encode(Completion, model)` -- non-streaming response
- `encodeStreaming(Completion, model, StreamingPhysics)` -- SSE event list
- `encodeEmbedding(EmbeddingResponse, HttpRequest, model)` -- embeddings; the overload `HttpLlmResponseActionHandler` calls. Each embedding codec overrides it to read its provider's own input field(s) from the request body (via `EmbeddingWire`) and return one vector per input; the default embeds a top-level `input` as one text and delegates to `encodeEmbedding(EmbeddingResponse, input, model)` / `encodeEmbedding(EmbeddingResponse, input)`, the single-input forms kept for callers without a request
- `encodeRerank(RerankResponse, documents, request)` -- rerank results (Cohere/Voyage), honouring the request's own fields
- `decode(HttpRequest)` -- parse inbound request to `ParsedConversation` (for conversation matchers). A system prompt carried outside the message list decodes as a leading SYSTEM message: Anthropic and Bedrock `system`, Gemini `systemInstruction` (or `system_instruction`; a single-object `contents` or `parts` is read as a one-element list, as the REST API accepts), Responses `instructions`, and Ollama `system`. The OpenAI Chat and Responses `developer` role decodes as SYSTEM. An Ollama `/api/generate` body (`prompt`, no `messages`) decodes to an optional SYSTEM message and one USER message
- `encode(Completion, model, HttpRequest)` / `encodeStreaming(..., HttpRequest)` / `streamingFormat(HttpRequest)` -- request-aware overloads that `HttpLlmResponseActionHandler` calls; they default to the request-less methods. `BedrockCodec` overrides them to choose InvokeModel or Converse (see [Bedrock: InvokeModel and Converse](#bedrock-invokemodel-and-converse)), and `OpenAiChatCompletionsCodec` (with `AzureOpenAiCodec` and `OpenAiCompatibleChatCodec` delegating to it) overrides `encodeStreaming` to read `stream_options.include_usage` (see [Cached/reasoning token usage](#cachedreasoning-token-usage-and-reasoning-content-encoding))

All embedding codecs share `EmbeddingVectors` (deterministic-from-input or random, then L2-normalised); only the JSON envelope differs per provider. When `deterministicFromInput` is set, the vector is built by **n-gram feature hashing** rather than a hash-seeded PRNG, so it is not only deterministic but also **semantically plausible**: the input is tokenised (Unicode-aware, lowercased) into word unigrams, word bigrams, and character 3-grams; each feature is hashed (seeded FNV-1a) into one of `dimensions` buckets with a **signed** contribution (a second hash picks +/- to reduce collision bias), weighted by a sublinear term frequency (`1 + ln(count)`, character n-grams down-weighted x0.5); the accumulated vector is L2-normalised. Texts that share vocabulary / n-grams land in overlapping buckets, so their **cosine similarity is higher** (paraphrases score ~0.3-0.6) while unrelated texts are **near-orthogonal** (~0.0-0.1) — letting offline RAG / vector-search code rank related documents above unrelated ones without a real embedding model. The transform is deterministic for the same `input`, `seed`, and `dimensions` (the seeded FNV-1a feature hash is JVM-stable, though the floating-point vector is not promised bit-exact across platforms — feature summation order and `Math.log` ULP differences can perturb the low bits; the cosine ordering is what is guaranteed); feature-less input (empty/punctuation-only) falls back to a seeded non-zero vector so the result is always unit-length. The non-deterministic path (default) is unchanged (uniform-random unit vector). Embedding requests and shapes (one vector per input, in input order; the expectation's `dimensions` wins over the request's own size field, which wins over the provider default): OpenAI / Azure / OpenAI-compatible read `input` (string, string array, token array, or token-array array; an empty `input`, `""`, `[]`, or an empty entry, is rejected with `invalid_request_error`, which Ollama, whose API accepts it, is not) and return `{"object":"list","data":[{"object":"embedding","index":i,"embedding":[...]}],"model":<request model, else expectation model, else text-embedding-3-small>,"usage":{"prompt_tokens","total_tokens"}}`, with base64 little-endian float32 strings for `encoding_format: "base64"` (1536 dims; request `dimensions`). Gemini `:embedContent` reads `content.parts[].text` and returns `{"embedding":{"values":[...]},"usageMetadata":{"promptTokenCount"}}`; `:batchEmbedContents` (or any body with a `requests` array) returns `{"embeddings":[{"values":[...]}],"usageMetadata":...}` (768; per-request `outputDimensionality`, top level or in `embedContentConfig`). Ollama `/api/embed` reads `input` and returns `{"model","embeddings":[[...]],"total_duration","load_duration","prompt_eval_count"}`; legacy `/api/embeddings` (or a `prompt`-only body elsewhere) returns `{"embedding":[...]}` (768; request `dimensions`). Bedrock takes the model from the `/model/{modelId}/invoke` path (URL-decoded), then the expectation model, matching `cohere.embed` / `titan-embed-text-v2` / `titan-embed-text-v1` or `titan-embed-g1-text` / `titan-embed-image` anywhere in the id so region prefixes and ARNs work; with no embedding model named, a `texts`/`inputs`/`images` body selects Cohere and anything else Titan V2. Titan G1 reads `inputText` and returns `{"embedding","inputTextTokenCount"}` (1536); Titan V2 adds `embeddingsByType` keyed by `embeddingTypes` (`float` default, `binary` as 0/1 per dimension; `embedding` omitted for binary-only) (1024; request `dimensions` 256/512/1024). Titan Multimodal (`titan-embed-image`) returns the G1 shape at 1024 (`embeddingConfig.outputEmbeddingLength` 256/384/1024). Cohere Embed v3/v4 read `texts`, or `images` (one per call on v3, up to 96 on v4; each image's vector is built from a SHA-256 digest of its data URI, so the same image gives the same vector, and `texts` comes back empty; texts and images together are rejected; v3 also returns `images`, one `{"width","height","format","bit_depth"}` per image, which `CohereImageDescription` reads from the PNG `IHDR` chunk or JPEG start-of-frame segment by decoding only those bytes of the base64 text, with `bit_depth` in bits per pixel, a JPEG marker walk capped at 1,024 segments, and zeros plus the data URI's media subtype for a PNG or JPEG header it cannot read; a v3 `images` entry that is not a data URI of `image/jpeg`, `image/jpg` or `image/png` is rejected with the 400 `ValidationException`, as AWS accepts only those two formats; on v3 and v4 a data URI image in `images` or an `inputs` `image_url` part whose base64 decodes to more than 5 MiB is rejected the same way, the size counted from the base64 characters alone, ignoring padding and line breaks, without decoding the image, and only scanned when the text is long enough to exceed the limit; the AWS pages say 5 MB, and 5 MiB is the larger reading), or v4 `inputs[].content[]` parts (text parts as text, each `image_url` part as the SHA-256 digest of its URL, joined in order, so an item's images change its vector), and return `{"id","embeddings":[[...]],"response_type":"embeddings_floats","texts"}` (or `inputs` echoed), or with `embedding_types` an object keyed by type (`float`, `int8`, `uint8`, bit-packed `binary`/`ubinary` at 1/8 length) and `embeddings_by_type` (v3 1024; v4 1536 or `output_dimension` 256/512/1024/1536; at most 96 texts/inputs). Because the data-plane request picks the vector length and count, both are bounded; the shared limits live in `EmbeddingWire`: request-supplied dimensions 1..8192 (`MAX_REQUESTED_DIMENSIONS`), at most 2048 OpenAI-style or Ollama inputs (`MAX_INPUTS`), and by default at most 262,144 values per response as JSON numbers (`llmEmbeddingMaxResponseValues`, default `DEFAULT_MAX_TOTAL_VALUES`: inputs x dimensions, x Cohere embedding types, with Titan V2 counting each array it returns; it also bounds expectation-configured `dimensions`) or four times as many as OpenAI base64 (a quarter of the characters per value). Each codec also applies its provider's own limits: Gemini `:batchEmbedContents` at most 100 `requests` (`GeminiCodec.MAX_BATCH_EMBED_REQUESTS`, Google's `INVALID_ARGUMENT` text), Voyage rerank at most 1,000 documents (`VoyageCodec.MAX_DOCUMENTS`), and for `OPENAI` and `AZURE_OPENAI` (not the OpenAI-compatible providers) a request certainly over 300,000 tokens is rejected with OpenAI's `max_tokens_per_request` error. That check counts a token array by its length and each text as one token, the least it can encode to: the codec's four-characters-a-token estimate is an average, not a bound, so rejecting on it would refuse batches a tokeniser packed to the limit. `usage.prompt_tokens` still reports texts at the estimate. The same two providers reject a token array longer than 8,192 tokens, every OpenAI embedding model's per-input limit, with OpenAI's `invalid_request_error` message (`This model's maximum context length is 8192 tokens, however you requested N tokens (N in your prompt; 0 for the completion). ...`, `param` and `code` null) naming the first such array, checked after the 300,000-token total; a text is never rejected for its length. Voyage rerank's query-token and total-token limits are not enforced: its `query` and `documents` are strings only, and without Voyage's tokeniser no count is certain. With `deterministicFromInput`, an input longer than `llmEmbeddingMaxInputCharacters` (default 1,048,576, above the largest input a real provider accepts: Cohere Embed v4's 128k tokens) is rejected, because hashing allocates in proportion to the text; a random vector does not read the text and has no such limit. Both limits are read from the server's `Configuration` per request: `HttpLlmResponseActionHandler` puts them in force for the encode with `EmbeddingWire.withLimits`, and the codecs read them through `EmbeddingWire.maxTotalValues()` / `maxInputCharacters()`. An expectation `dimensions` below 1 is refused by the schema; one that reaches a codec anyway fails as a `502`, since the fault is in the mock. At the defaults either total keeps the largest response body at about 5.6 MB, under the default `maxRequestBodySize` and so no larger than a response body an expectation can be given by default (see [llm-security-audit.md](llm-security-audit.md#embedding-request-limits-2026-10-03) for the measurements behind the figure). Cohere `embedding_types` and Titan `embeddingTypes` entries outside the provider's set are rejected, which bounds the type list. A breach throws `EmbeddingWire.InvalidEmbeddingRequestException`, which `HttpLlmResponseActionHandler` turns into a 400 in the provider's invalid-request shape (`EmbeddingWire.invalidRequest`: OpenAI `invalid_request_error`, Google `INVALID_ARGUMENT`, Bedrock `{"message"}` + `x-amzn-ErrorType: ValidationException`, Cohere `{"message"}`, Voyage `{"detail"}`, Ollama `{"error"}`). `ANTHROPIC` and `OPENAI_RESPONSES` have no embeddings endpoint and throw (surfaced as a 400 by the handler). Rerank shares `RerankScoring` (per-document relevance scores — reproducible when `deterministicFromInput` is set, else random — descending, capped to the expectation's `topN`, else the request's Cohere `top_n` / Voyage `top_k`; a value that is not a positive integer gets a 400) and each codec emits its provider's envelope: Cohere `{"results":[{"index":N,"relevance_score":F}, ...],"id":...,"meta":{"api_version":{"version":"2"|"1"},"billed_units":{"search_units":N}}}` (version `2` on `/v2/rerank`, otherwise `1`; one search unit per started 100 documents; v1 `return_documents: true` adds each document as sent, an object with all its fields or a string as `"document":{"text":...}`; v1 `rank_fields` is not read, as it only changes real relevance scores), Voyage `{"object":"list","data":[...],"model":<request model, else rerank-2>,"usage":{"total_tokens":N}}` (`return_documents: true` adds each `"document"` string; `total_tokens` is Voyage's query tokens x document count + document tokens, each estimated by `EmbeddingVectors.approximateTokens`).

Currently registered codecs:

| Provider | Codec class | Status |
|----------|-------------|--------|
| ANTHROPIC | `AnthropicCodec` | Complete (no embeddings endpoint) |
| OPENAI | `OpenAiChatCompletionsCodec` | Complete (chat + embeddings) |
| OPENAI_RESPONSES | `OpenAiResponsesCodec` | Complete (no embeddings endpoint) |
| GEMINI | `GeminiCodec` | Complete (chat + embeddings). A streamed `streamGenerateContent` reply is SSE only when the request has `?alt=sse`; otherwise it is one JSON array (`StreamingFormat.JSON_ARRAY`, `application/json`: `[`, chunks separated by `,\r\n`, `]`), as the Gemini REST API returns and Google's REST clients (google-api-core `rest_streaming`) parse |
| BEDROCK | `BedrockCodec` | Complete. Two wire APIs selected per request: InvokeModel (delegates chat to `AnthropicCodec`) and Converse (delegates to `BedrockConverseCodec`); both stream with `application/vnd.amazon.eventstream` binary framing via `BedrockEventStreamEncoder`; automatic AWS SigV4 request signing implemented via `AwsSigV4Signer` on the client path; embeddings = Titan G1/V2 or Cohere v3/v4 by path model, expectation model, then body shape |
| AZURE_OPENAI | `AzureOpenAiCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| OLLAMA | `OllamaCodec` | Complete (`/api/chat`, `/api/generate` + embeddings; see security audit for NDJSON wire-format limitation) |
| COHERE | `CohereCodec` | Rerank only (`/v2/rerank`, `/v1/rerank`) |
| VOYAGE | `VoyageCodec` | Rerank only (`/v1/rerank`) |
| MISTRAL | `MistralCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| XAI | `XaiCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| DEEPSEEK | `DeepSeekCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| GROQ | `GroqCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| OPENROUTER | `OpenRouterCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |
| ORCAROUTER | `OrcaRouterCodec` | Complete (delegates to `OpenAiChatCompletionsCodec`) |

### Bedrock: InvokeModel and Converse

`Provider.BEDROCK` serves two AWS Bedrock Runtime APIs with different wire shapes. `BedrockCodec.isConverse(HttpRequest)` picks one per request, and the same choice drives `encode`, `encodeStreaming`, `streamingFormat` and `decode` (GitHub discussion #2757: the docs promised Converse while the codec only ever emitted InvokeModel's Anthropic body).

```mermaid
flowchart LR
    REQ["inbound request"] --> P{"path ends with"}
    P -->|"/converse, /converse-stream"| CV["BedrockConverseCodec"]
    P -->|"/invoke, /invoke-with-response-stream"| AN["AnthropicCodec (InvokeModel)"]
    P -->|"anything else"| B{"Converse-shaped body?"}
    B -->|yes| CV
    B -->|"no / no request"| AN
```

| API | Non-streaming body | Streaming (`StreamingFormat`) |
|-----|--------------------|-------------------------------|
| InvokeModel (Claude) | Anthropic Messages body (`content[]`, `stop_reason`, `usage.input_tokens`), with `"container": null` but no `diagnostics`, which Bedrock does not support (`BedrockCodec` builds its delegate as `new AnthropicCodec(false)`) | `AWS_EVENT_STREAM`: `:event-type=chunk` frames, payload `{"bytes":"<base64(anthropic event)>"}` |
| Converse | `{"output":{"message":{"role","content":[{"text"},{"toolUse":{toolUseId,name,input}}]}},"stopReason","usage":{"inputTokens","outputTokens","totalTokens"[,"cacheReadInputTokens","cacheWriteInputTokens"]},"metrics":{"latencyMs":0}}` | `AWS_CONVERSE_EVENT_STREAM`: `:event-type=<event name>` frames, payload = the event JSON itself (`messageStart`, `contentBlockStart` for toolUse only, `contentBlockDelta`, `contentBlockStop`, `messageStop`, `metadata`) |

- **Path wins, body is the fallback.** A Converse-shaped body is one with a Converse-only top-level field (`inferenceConfig`, `toolConfig`, `additionalModelRequestFields`, …) or a `system` / `messages[].content[]` block keyed by its union member (`{"text":…}`) with no `type`; `anthropic_version` rules it out. A request-less call (golden tests, the old 2-arg overloads) stays InvokeModel, so existing InvokeModel users see no change.
- **Anthropic `container` and `diagnostics`.** The Claude API sends `"container": null` on every message unless a container tool ran: on a whole message, on the `message_start` message and in the `message_delta` `delta`. Since 2026-09-23 it also sends `"diagnostics": null` on a whole message and the `message_start` message unless the request opted in to cache diagnostics. `AnthropicCodec` emits both as `null`; MockServer never runs a container or computes cache diagnostics. Recorded responses (pydantic-ai cassettes, 2026-09-28/29) show Bedrock InvokeModel sends `container` but not `diagnostics`.
- **Usage semantics.** AWS counts only non-cached input in `inputTokens`, so `totalTokens = inputTokens + outputTokens + cacheReadInputTokens + cacheWriteInputTokens`. `Usage.cachedInputTokens` / `cacheCreationTokens` map to the two cache fields, which are emitted only when non-zero.
- **Token-count headers.** A non-streaming InvokeModel response carries `X-Amzn-Bedrock-Input-Token-Count` and, for a completion, `X-Amzn-Bedrock-Output-Token-Count`, equal to the body's `usage.input_tokens`/`output_tokens`. A completion whose usage sets a cache read or cache write count also carries `X-Amzn-Bedrock-Cache-Read-Input-Token-Count` and `X-Amzn-Bedrock-Cache-Write-Input-Token-Count` (`cachedInputTokens` and `cacheCreationTokens`, an unset one as `0`), as Bedrock sends them for models that support prompt caching (recorded for Claude 3.5 Haiku, Claude Sonnet 4 and 4.5, and Amazon Nova; older Claude, Titan, Cohere, Llama and Mistral responses have none). A Titan embedding's input header equals its `inputTextTokenCount`; a Cohere embedding's is the approximate tokens of its texts (images add none). Embeddings get no output header, and Converse and streaming responses get neither, matching recorded real responses (DataDog dd-trace-py and OpenTelemetry Java instrumentation Bedrock cassettes). boto3-based clients such as langchain-aws read InvokeModel usage only from these headers, and `EncodedLlmCallUsage` reads the input header when a mocked embedding body has no count, so a mocked Bedrock Cohere embedding is counted in spans and token metrics.
- **Invocation metrics on an InvokeModel stream.** `BedrockCodec.encodeStreaming` adds `amazon-bedrock-invocationMetrics` to the `message_stop` event in the stream's last `chunk`, as real Bedrock does for Claude (recorded Claude Sonnet 4.5 streams): `inputTokenCount` and `outputTokenCount` from the completion's usage (`0` when unset), `invocationLatency` (the sum of the events' streaming-physics delays) and `firstByteLatency` (the first event's delay), both in milliseconds and at least `1`. When the usage sets `cachedInputTokens` or `cacheCreationTokens` it also has `cacheReadInputTokenCount` and `cacheWriteInputTokenCount`, an unset one as `0`. langchain-aws `ChatBedrock` (non-Converse) reads a streamed call's `usage_metadata` only from this object. Chaos delays are not counted in the latencies, and a ConverseStream stream gets no such object.
- **Stop reasons.** The emitted `stopReason` is always one of the 9 Converse enum values, because AWS SDKs deserialise it as an enum. Native values pass through. `length`/`MAX_TOKENS` map to `max_tokens`, `tool_calls` to `tool_use`, and `content_filter`/`refusal`/`SAFETY` to `content_filtered`. Everything else, including `stop`, `pause_turn`, `STOP` and unknown values, maps to `end_turn`. Blank tool arguments encode as `"input":{}`.
- **Malformed-SSE chaos.** The chaos chunk has no event name, so on ConverseStream it is framed as `contentBlockDelta` and its broken JSON reaches the client (an empty `:event-type` would be dropped silently by the SDK).
- **Reasoning.** `reasoningText` becomes a leading `{"reasoningContent":{"reasoningText":{"text","signature"}}}` block, or in a stream `contentBlockDelta` events with `delta.reasoningContent.text` / `.signature`.
- **Decode.** `system[].text`, `messages[].content[]` `text` / `image` (`format` → `image/<format>`) / `audio` / `toolUse` (id kept, so `whenContainsToolResultFor` correlates) / `toolResult` (role `TOOL`, `text` and `json` parts). `toolConfig` is not part of `ParsedConversation`, as Anthropic `tools` is not.
- **Runtime client.** `BedrockLlmClient.parseCompletionResponse` also recognises a Converse body, so proxied `/converse` traffic gets token/cost observability. The client still *calls* real Bedrock through InvokeModel.
- **Chaos and errors.** `chaosErrorResponseOrNull` takes the request, so the `contentFilterBlockProbability` block on a Converse request is a Converse HTTP 200 with `stopReason` `content_filtered` and empty `content` (`LlmContentFilterBodies.blockFor(provider, filter, request)`); InvokeModel keeps the Anthropic `stop_reason` `refusal` body. Error bodies are AWS exceptions on both APIs, because Bedrock Runtime returns them for InvokeModel and Converse alike (see [Provider-specific error bodies](#provider-specific-error-bodies)).

### Stop reasons

`Completion.stopReason` is written in the target provider's own vocabulary, so one expectation can be shared across providers. Each codec passes its native values through and translates the others:

| Provider | Field | Translation |
|---|---|---|
| OPENAI family | `choices[].finish_reason` | `end_turn` → `stop`, `max_tokens` → `length`, `tool_use` → `tool_calls`; unrecognised values pass through |
| OPENROUTER | `choices[].finish_reason` and `choices[].native_finish_reason` | `finish_reason` is the OPENAI-family value, further normalised as OpenRouter does: `STOP`/`end_turn`/`stop_sequence`/`completed` → `stop`, `MAX_TOKENS`/`max_tokens`/`model_context_window_exceeded` → `length`, `tool_use`/`function_call` → `tool_calls`, Gemini/Anthropic/Converse safety values → `content_filter`; others pass through. `native_finish_reason` (the upstream model's raw value) is the configured `stopReason` when it normalises to that `finish_reason`, else the `finish_reason`; `null` on every streamed chunk before the last |
| ANTHROPIC, BEDROCK InvokeModel | `stop_reason` | `stop`/`STOP` → `end_turn`, `length`/`MAX_TOKENS` → `max_tokens`, `tool_calls`/`function_call` → `tool_use`, `content_filter`/`content_filtered`/`guardrail_intervened`/`SAFETY` → `refusal`; unrecognised values pass through, because Anthropic adds values over time and its SDKs accept unknown ones |
| BEDROCK Converse | `stopReason` | always one of the 9 Converse values (see above) |
| GEMINI | `finishReason` | `stop`/`end_turn`/tool-call values → `STOP`, `length`/`max_tokens` → `MAX_TOKENS`; unrecognised values pass through |
| OLLAMA | `done_reason`, on the final (`done: true`) message only | `stop`, `length`, `load`, `unload` pass through; `max_tokens`/`MAX_TOKENS`/`model_context_window_exceeded` → `length`; everything else, tool calls included, → `stop`, as Ollama has no tool-call value |

With no `stopReason`, each codec writes its normal end-of-turn value, or its tool-call value when the completion has tool calls (Ollama and Gemini have none, so `stop` and `STOP`).

A streamed Ollama `/api/chat` reply sends its tool calls the way Ollama does: in a `done: false` message after any text, then an empty `done: true` message that carries only `done_reason`, the durations and the counts (Ollama `docs/api.md`, "Chat request (Streaming with tools)").

A request whose path ends in `/api/generate` (any prefix, any case) gets Ollama's generate shape instead (`GenerateResponse` in Ollama's `api/types.go`; `docs/api.md`, "Generate a completion"): no `message` object, the text in a top-level `response` string and reasoning in a top-level `thinking` string. The final (`done: true`) object adds `done_reason`, `context`, the durations, the counts and any `tool_calls` at the top level. `context` is an opaque, deprecated token encoding that clients only send back, so it is a fixed `[1,2,3]`, left out when the request sets `raw: true`, as Ollama does. Streamed, each NDJSON line is a `response` piece (after a leading `thinking` piece when reasoning is set) and the final object's `response` is empty; tool calls come only on that final object, as Ollama's generate handler sends them.

A request that only loads or unloads the model gets Ollama's model-management reply instead of a completion (`server/routes.go` `GenerateHandler` and `ChatHandler`; `docs/api.md`, "Load a model" and "Unload a model"): an `/api/generate` body whose `prompt` is missing, null or empty, or an `/api/chat` body whose `messages` is missing, null or `[]`. The reply is one JSON object with no text, durations or counts: `{"model","created_at","response":"","done":true,"done_reason"}` for generate, the same with `"message":{"role":"assistant","content":""}` in place of `response` for chat. `done_reason` is `unload` when `keep_alive` is zero as Ollama's `api.Duration` reads it (a number of seconds truncated to nanoseconds, or a Go duration string such as `"0"` or `"0s"`) and `load` otherwise. A streaming expectation sends the same object as its only NDJSON line (Ollama answers with a plain JSON object). `model` is the expectation's model, else the request's. The codec reports such a request through `ProviderCodec.isModelManagementRequest`, and `HttpLlmResponseActionHandler` then, streamed or not, records no GenAI span and no token or cost metrics, infers no usage, and neither checks nor enforces the completion's `outputSchema`, since Ollama generates nothing for it.

### OpenAI-compatible provider aliases

`MISTRAL`, `XAI` (Grok), `DEEPSEEK`, `GROQ`, `OPENROUTER`, and `ORCAROUTER` expose the OpenAI Chat Completions wire format on their own hosts. Their codecs extend `OpenAiCompatibleChatCodec`, a subclass of `OpenAiChatCompletionsCodec` whose protected hooks (`reasoningField`, `addUsageFields`, `streamsUsageChunk`, `streamsUsageOnFinishChunk`, `newProviderRequestId`, `newSystemFingerprint`, `addResponseFields`, `firstChunkFields`, `finishChunkFields`, `finishReason`, `addChoiceFields`, `streamChoiceFields`, `usageChunkChoices`) carry each provider's additions to the OpenAI shape: DeepSeek `reasoning_content`, `prompt_cache_hit_tokens`/`prompt_cache_miss_tokens`, `prompt_tokens_details.cached_tokens` in every usage (equal to the cache hits), and a generated `fp_` `system_fingerprint` on the response and on every chunk of a stream (the same value throughout), all of which its API reference marks required, plus `usage` on the `finish_reason` chunk of every stream, with or without `stream_options` (the opt-in only adds `"usage": null` to the other chunks); xAI `reasoning_content`, its `prompt_tokens_details`/`completion_tokens_details` keys and `num_sources_used`, with reasoning tokens outside `completion_tokens` (`XaiLlmClient.parseUsage` adds them back); Groq `reasoning`, `usage` timing fields, and `x_groq` (`id`, plus `usage` on the `finish_reason` chunk, sent without `stream_options`); Mistral `usage` on the `finish_reason` chunk, always; OpenRouter `reasoning`, `usage.cost`/`is_byok`, `native_finish_reason` on every choice, and the usage chunk always, with one content-free choice repeating the `finish_reason`. OrcaRouter adds nothing. `emitsChoiceLogprobs` puts the `"logprobs": null` that the OpenAI and Azure OpenAI specs require on every non-streaming choice; `OpenAiCompatibleChatCodec` turns it off and DeepSeek, Groq and OpenRouter turn it back on (DeepSeek's API reference marks it required; Groq's example response and OpenRouter's recorded responses send it); Mistral, xAI and OrcaRouter omit it, as their response examples do. `AzureOpenAiCodec` still delegates to the plain OpenAI codec and their runtime clients extend `OpenAiLlmClient` (overriding `provider()` and `defaultBaseUrl()`, and in `XaiLlmClient` also `parseUsage`). Because the path is the shared `/chat/completions`, the **host** is the only distinguishing signal: `LlmProviderSniffer` (live forward/proxy path) and `ProviderDetector` (offline AUTO detection) map `api.mistral.ai`→`MISTRAL`, `api.x.ai`→`XAI`, `api.deepseek.com`→`DEEPSEEK`, `api.groq.com`→`GROQ`, `openrouter.ai`→`OPENROUTER`, `api.orcarouter.ai`→`ORCAROUTER`. This means proxy observability records traffic to these gateways as LLM (provider-correct GenAI spans + cost metrics) instead of dropping it as non-LLM. Pricing rows in `LlmPricing` are marked **approximate** (`isApproximate()`); OpenRouter and OrcaRouter route vendor-prefixed model ids (`openai/…`, `anthropic/…`, `google/…`, `mistral*/…`, `x-ai/…`, `deepseek/…`) to the underlying vendor's table. A `<publisher>/<model>` id on an `OPENAI` or `OPENAI_RESPONSES` call is treated as Vertex AI's OpenAI-compatible endpoint (no OpenAI model id has a slash), so it is priced from Vertex AI's own list prices (any other gateway sniffed as `OPENAI` that sends such an id gets the same rate), which `LlmPricing` holds only for families its vendor tables already price: `google/` Gemini 2.5 and 2.0 models (Vertex AI bills `gemini-2.0-flash` at 0.15/0.60, above the Gemini API's 0.10/0.40) and `meta/llama-3.3-70b-instruct-maas` (the `-maas` suffix is part of the key, so a self-deployed or other gateway's `meta/llama-…` is not billed at the managed rate). Any other publisher-prefixed id, and every embedding model, stays unpriced, and `cheapestModel(provider, model)` keeps the optimisation report's cheaper-model suggestion within that publisher. They have no dedicated golden files: `LlmProviderContractTest` checks DeepSeek's and Groq's API reference example responses and recorded OpenRouter responses, `OpenAiCompatibleProviderWireShapeTest` pins each provider's additions against its published API, `OpenAiCompatibleProviderCodecTest` covers registration, detection and pricing, and `LlmCodecGoldenFileTest` pins each alias's usage counts, streamed and not.

## Realtime voice APIs (OpenAI Realtime, Gemini Live)

The realtime (voice) protocols — **OpenAI Realtime** (GA 2025) and **Gemini Live** (`BidiGenerateContent`) — are a
bidirectional **WebSocket event stream**, not a single HTTP request/response body, so they are a sibling feature to
the `httpLlmResponse` codecs rather than part of them. They live in `org.mockserver.llm.realtime`
(`OpenAiRealtimeCodec` / `GeminiLiveCodec`, pure event codecs) with their own `RealtimeProvider` enum
(`OPENAI_REALTIME`, `GEMINI_LIVE`) kept **separate** from the HTTP `Provider` enum, and are wired through the
`httpWebSocketResponse` action via the Java client `RealtimeMockBuilder`. Mapping the realtime providers onto the
HTTP `Provider` enum (for pricing / sniffer / detector / proxy-observability parity) is **deferred**. See
[ai-protocol-mocking.md → Realtime Voice API Mocking](ai-protocol-mocking.md#realtime-voice-api-mocking-openai-realtime-gemini-live)
for the architecture, the event coverage matrix, and usage.

## OpenAI Responses API server-side state

The Responses API is stateful in a way Chat Completions and Anthropic Messages are not: a client may send only the new turn's `input` plus a `previous_response_id`, and the server reconstructs the full conversation from the prior turn. `OpenAiResponsesStore` (`org.mockserver.llm`) is the process-wide registry that models this, so agents that chain turns via `previous_response_id` run against the mock.

```mermaid
flowchart LR
    T1["POST /v1/responses\ninput: hello"] --> ENC1["encode → resp_A"]
    ENC1 --> STORE1["store resp_A\n[user hello, assistant hi]"]
    T2["POST /v1/responses\ninput: and then?\nprevious_response_id: resp_A"] --> DEC["decode prepends resp_A\n[user hello, assistant hi, user and then?]"]
    STORE1 -.-> DEC
    GET["GET /v1/responses/resp_A"] --> STORE1
```

- **Recording** — `HttpLlmResponseActionHandler` calls `OpenAiResponsesStore.recordIfStored(...)` after encoding an `OPENAI_RESPONSES` completion. It honours the request's `store` flag (default `true`; `store:false` skips recording) and stores, keyed by the issued `resp_…` id, the fully-chained decode of the request plus this turn's assistant output — so a later turn referencing this id reconstructs the entire dialogue. A streamed turn is recorded too (`recordStreamedIfStored`): the stored body is the response object of its `response.completed` event, which is what `GET /v1/responses/{id}` returns for it. It is recorded from the codec's full event list before chaos truncation, as the real server keeps the response it generated whether or not the client read all of it. It is also recorded before any `RESPONSE_STREAM` breakpoint runs, so an event modified, dropped or injected at a breakpoint changes what the client receives but not the stored turn.
- **Chaining** — `OpenAiResponsesCodec.decode` calls `OpenAiResponsesStore.priorMessagesFor(body)`; when the request carries a `previous_response_id` whose response is stored, the prior conversation is prepended to the current turn's messages, so conversation matchers and usage inference see the whole dialogue.
- **Retrieval** — `GET /v1/responses/{id}` is served from the store by `HttpActionHandler` (on the otherwise-404 path, so user expectations always win) via `OpenAiResponsesStore.retrievalResponseOrNull(request)`, returning the stored body verbatim; an unknown id falls through to normal handling.
- **Tool calls and instructions** — the stored assistant turn carries the `call_id`s issued in the encoded body, so a chained turn that sends only `function_call_output` (plus `previous_response_id`) still satisfies `whenContainsToolResultFor`. A request's top-level `instructions` decodes as a leading SYSTEM message but is not stored, because the real API does not carry instructions over to a chained turn.

The store is bounded by count (10,000) and by an estimated byte budget, `maxOpenAiResponsesSizeInBytes` (default a twentieth of the heap ceiling budget), least recently used evicted first, and cleared on `HttpState.reset()`. The budget charges the history each stored turn retains, re-charging a chained turn when the turn it shared history with is evicted, and a chained turn is answered but not stored when it would be more than 1,000 turns deep (`MAX_CHAIN_DEPTH`) or when its whole retained history exceeds a non-zero budget; see [memory-management.md](memory-management.md#openai-responses-store). It is fail-soft — recording never affects the served response — and fully back-compatible: a request with no `previous_response_id` and the default `store:true` behaves exactly as before.

## OpenAI Responses API wire shape

`OpenAiResponsesCodec` follows the official Responses API reference and the openai-python types (`Response`, `ResponseFunctionToolCall`, `ResponseCompletedEvent` and the streaming event models). Clients built on the OpenAI Agents SDK read each streamed turn from `response.completed`'s `response.output` and answer a tool call with `function_call_output` keyed by its `call_id`, so both must be present.

| Element | Shape |
|---------|-------|
| Response object (non-streaming body, and the `response` of `response.created` / `.in_progress` / `.completed`) | `id`, `object:"response"`, `access_programs` (`null`), `created_at`, `status`, `completed_at` (completed only), `error` and `incomplete_details` (`null`), `instructions`, `model`, `output`, `parallel_tool_calls`, `previous_response_id`, `tool_choice`, `tools`, `temperature` and `top_p` (the request's value, else `null`), `usage` (`null` until completed), `metadata` |
| Echoed request fields | `instructions`, `parallel_tool_calls` (default `true`), `previous_response_id`, `tools` (default `[]`), `temperature` and `top_p` (default `null`), `metadata` (default `{}`) and `tool_choice` are copied from the request body. `Completion.toolChoice`, when set, wins over the request's `tool_choice`: `auto`/`none`/`required` as a string, any other value as `{"type":"function","name":…}`; with neither, it is `auto` |
| `function_call` item | `id` (`fc_…`), `type`, `status`, `arguments` (JSON string), `call_id` (the configured `ToolUse.id` when set, else a generated `call_…`; always distinct from `id`), `name` |
| `message` item | `id`, `type`, `status`, `role:"assistant"`, `content:[{"type":"output_text","text":…,"annotations":[],"logprobs":[]}]` |
| Streaming envelope | every event carries `type` and a `sequence_number` counting from `0` |
| Streamed text | `output_item.added` → `content_part.added` → `output_text.delta`… → `output_text.done` → `content_part.done` → `output_item.done` |
| Streamed tool call | `output_item.added` (`arguments:""`) → `function_call_arguments.delta`… → `function_call_arguments.done` → `output_item.done` |

The codec reads these from the request through the request-aware `encode`/`encodeStreaming` overloads; the two-argument forms (used by the golden-file test) echo nothing. `decode` links a prior `function_call` input item to its result by `call_id` (falling back to `id` when `call_id` is absent), maps the `developer` role to SYSTEM, and decodes top-level `instructions` as a leading SYSTEM message.

## Probabilistic completion generation (`completion.generate`)

`CompletionGeneration` (`org.mockserver.model`, wired as `completion.generate`) makes an `httpLlmResponse` behave like a probabilistic model rather than a fixed fixture. When `completion.generate` is present, `HttpLlmResponseActionHandler.withGeneratedCompletionIfConfigured(...)` builds a **per-request completion** before the codec encodes it:

1. **Input tokens** are estimated from the request's decoded conversation (`ProviderCodec.decode` + `TokenCounter.estimatePromptTokens`), so multi-turn history growth is reflected.
2. **Output length** is sampled from the `outputTokens` log-normal (`median`/`sigma`/`min`), and filler text of **exactly** that many tokens is produced from a one-token-per-word bank (each word is lowercase letters ≤5 chars, which `TokenCounter` scores as exactly one token), built fresh per request from the request's seeded `Random`. There is deliberately no cache: one would make seeded output depend on which requests the server handled earlier. Sampled lengths are clamped to at most `LlmCompletionGenerator.MAX_OUTPUT_TOKENS` (100 000 tokens).
3. **Usage is computed, not trusted**: `usage.outputTokens` equals the generated text's real token count by construction, and `usage.inputTokens` is the request estimate (declared `cachedInputTokens`/`cacheCreationTokens`/`reasoningTokens` sub-counts are preserved). Generation therefore implies consistent usage regardless of `mockserver.llmInferUsageEnabled`. The chaos **token quota** charges the declared `outputTokens.median` per request in generate mode, ignoring any declared `text`/`usage` because they are replaced when the response is served (the real generated size is unknowable before generation), so a token quota still binds.
4. **Streaming physics are sampled and merged**: tokens-per-second from its log-normal (clamped 1–10000), and time-to-first-token = `ttft.baseMs + ttft.msPerKiloInputTokens × (inputTokens / 1000)` with `ttft.jitter` relative spread — modelling prefill scaling with prompt size. The sampled fields **overlay** the expectation's declared `streamingPhysics` (declared `jitter`/`seed`/`subwordStreaming` survive a partial generate declaration); with neither a rate nor a TTFT declared, the expectation's own physics apply untouched. The per-request physics flows through the unchanged `StreamingPhysicsExpander`, so all 15 provider codecs (including Bedrock event-stream and Gemini JSON-array framing) inherit generation, and the shared declared physics object is never mutated.
5. **Seeding**: the per-request seed is a 64-bit hash of the request's method, path and body (a missing body hashes as empty), so an identical request replays the identical generation while distinct requests diverge. An explicit `generate.seed` is mixed with that per-request seed (`LlmCompletionGenerator.resolveSeed`), so a run is reproducible for a given seed but still samples a distribution across requests.
6. **Structured output**: with a non-blank `outputSchema`, the generated text is a schema-valid JSON document built from a `StructuredOutputTemplate`. The template is built **once, when the expectation is created** (`CompletionDTO.buildObject` for a deserialized expectation; `RequestMatchers.add` and `RequestMatchers.update` for one built in Java, such as from `mockserver.initializationClass`, an extension or a client in the same JVM), and stored on the `Completion` (`structuredOutputTemplate()`, excluded from equality and JSON), so the data plane never builds one. Building it:
   1. **Self-contained only**: building a template never loads a resource the schema names, other than the bundled meta-schemas. Validation is structurally restricted: the schema is validated by its own networknt `SchemaRegistry` whose loader allows only the meta-schemas and vocabularies bundled with the validator, so whatever the schema contains (a `$ref`, an `id` that changes the base IRI, a nested `$schema`), any other resource fails to load instead of being read. The synthesizer only sees the inlined copy, which has no `$ref` in schema positions and only `#/` references in instance data (enforced by the early check below); library-internal reads such as sample-data locale files are not driven by the schema. Before that, an early check gives a specific error: the schema is parsed strictly (one JSON object, no trailing tokens or duplicate keys) and rejected if any `$ref`/`$dynamicRef`/`$recursiveRef` is not a local `#/` pointer or is percent-encoded, any `$id` (or draft-04 `id`) is not a fragment, any of those keywords or `$schema` is not a string, `$schema` appears anywhere but the root or is not one of the standard draft-04 to 2020-12 meta-schema URIs, or a `minLength` exceeds the longest text that can be generated. Local refs in schema positions (not instance data such as `const`/`examples`, nor names under `properties`) are then inlined for synthesis, and every node a ref reaches is checked as a schema by the same rules. Every copied node, instance data included, counts towards a 10,000-node limit, and cycles are rejected. The synthesized skeleton is size-checked too. Before synthesis its size is estimated from the inlined schema (at most 5 items per array level and 10 extra properties per free-form object, as `ExampleBuilder` emits, plus property names and each string's `minLength`/`maxLength`, longest `pattern` expansion with `*`/`+` taken as 100 repeats, and declared example), for an early, specific error; patterns it cannot estimate (backreferences, `\Q` quoting, a `{` that is not an `{n}`/`{n,}`/`{n,m}` quantifier) are rejected. The estimate is not a bound: the backstop is measurement. Serialization of the skeleton stops as soon as it passes 600,000 characters (`JsonSchemaResponseSynthesizer.synthesizeResponse(schema, options, maxChars)`), which also bounds an example subtree the generator shares between positions, and the parsed skeleton's nodes are then counted. Either above 10,000 nodes or 600,000 characters is rejected with a size message. Validating a candidate skeleton runs every schema regex, which has no time limit in the JDK, so the template's registry uses its own regex factory: the JDK `Pattern` reads the input through a `CharSequence` that fails once matching has taken 250 ms for that document or 2 s for the whole build. Only time inside a match is counted, so parsing, synthesis, a cold JVM or GC do not use the limits up. The first such failure rejects the schema ("its patterns take too long to check") with no retry, and that result is cached for a minute from the build, so identical copies cost one build; the entry carries its own expiry, because `LRUCache.get` extends an entry's TTL on every read. `StructuredOutputTemplate.withBuildBudget` also gives one control-plane request 2 s of template-building time in all: `HttpState.dispatch` (every REST control-plane request, on or off the event loop) and `McpRequestProcessor.handlePost` (one MCP HTTP request, a JSON-RPC batch included) open it, and nested calls share it. Only time inside `build()` is charged (each build subtracts its own elapsed time when it ends, and `charge()` compares what is left with the running build's elapsed time), so validation, OpenAPI conversion, a spec-URL fetch or thousands of plain expectations in the same request do not use it. A build that would start with nothing left is rejected ("... for building outputSchema templates in one request ran out"), and a match running when it runs out stops; that result is not cached. Initializer classes and JSON files, persistence reload, the file watcher, extensions and `MockServerClient` deserialization are not budgeted: they are operator-controlled or client-side, and keep only the per-schema limits. The build runs outside the template cache's lock, so a slow build does not block another lookup; other failed builds are not cached. Validation errors in rejection messages are cut to 500 characters, as they quote the failing pattern. How a rejection lands depends on the loader: `RequestMatchers.update` checks the whole batch before changing anything, so one unusable schema fails an initializer class's whole set, and an extension's start; `deserializeArrayDroppingInvalidEntries`, used for expectation initializer JSON files, skips only that entry. Each stored expectation's `estimatedHeapSize()` includes its template's `estimatedHeapSize()` (3 bytes per character of the skeleton's JSON, plus 112 bytes per JSON node and 512 more per object or array), so `maxExpectationsSizeInBytes` sees a large skeleton; a template shared by several expectations is counted for each. Building the example tree is budgeted while it runs: the skeleton's `GenerationOptions` carry the template limits (10,000 nodes, 600,000 characters), so the generator stops at the first overrun. Either overrun, in generation or serialization, surfaces as a `GeneratedExampleTooLargeException` and is rejected with the size message. A `discriminator` is removed from the copy that is synthesized: with every definition inlined, a mapping can only name the root, which the generator would expand again at each position, and validation does not use it; the padding analysis still reads it, so a discriminator property is never padded. `JsonSchemaResponseSynthesizer` wraps only exceptions and stack overflows, so an `OutOfMemoryError` is never reported as an unusable schema. The template does not depend on the server configuration, because no reference leaves the schema and the generation options are fixed, so the cache is keyed by schema alone.
   2. **Deterministic skeleton**: `JsonSchemaResponseSynthesizer` synthesizes it with a fixed seed (42) and realistic values on, through a fresh `SampleDataGenerator`, so `format`/`pattern` fields are the same on every build. When the synthesizer cannot handle an `anyOf`/`oneOf`/`not`/`if` shape it is retried without them; the full schema still decides.
   3. **Paddable field**: a string is padded only when its own (allOf-merged) subschema uses nothing beyond `type`, `minLength`, `maxLength` and annotations, and no enclosing schema constrains it conditionally (`enum`/`const`, `patternProperties`, `uniqueItems`, positional items, or an `anyOf`/`oneOf`/`not`/`if` branch that mentions it). Its length range is read from those keywords, never probed. So `format`, `pattern`, `enum`, `const` and composition over the field's length are excluded under every draft, including 2019-09/2020-12 where `format` is not validated.
   4. **Checked**: the widest-range candidate is validated against the full schema at both ends of its range; at most 32 string fields are considered. A schema with none that passes is rejected with the reason (not self-contained, no string field, each field and what constrains it, or the validator's error).

   Per request the field is padded to the sampled length, then extended or cut to stay inside its range, so `minLength: 200` with a 5-token sample serves at least 200 characters and `maxLength: 1000` caps a 500-token sample; `usage.outputTokens` is the measured size of the document. Templates are also kept in a 64-entry `LRUCache` keyed by schema (built outside the cache's lock; only a too-slow result is cached as a failure, for one minute) so recreating the same expectation is cheap. That is the only cache a build fills: the skeleton's schema is parsed through `JsonSchemaResponseSynthesizer.withoutParseCache()`, so neither a built nor a rejected schema leaves its parse in a cache shared with other expectations (see [memory-management.md](memory-management.md#parsed-schema-caches)). A `generate` completion with a schema but no template (built in Java and never added through `RequestMatchers`) gets a provider-shaped 502 from the structured-output error builder instead of text that ignores the schema, logged once per schema hash with the request's correlation id.

The shared expectation `Completion` is never mutated (per-request copy, same discipline as usage inference). Chaos still runs first in `HttpActionHandler`, so a chaos-injected error takes priority over generated content. Precedence with sibling completion fields: a declared `text` is **ignored** in generate mode; `toolCalls` are preserved (the generated text accompanies them, and `usage.outputTokens` counts only the generated text, matching `estimateCompletionTokens`' text-only estimate for the fixture path); with an `outputSchema` the generated text is schema-valid JSON (step 6), and `enforceOutputSchema: true` still validates it (the enforcement check generates the same per-request body, seed included, before deciding). The action type is additive: omitting `generate` preserves the existing fixed-fixture behaviour exactly, and the VS Code expectation schema (`mockserver-vscode/schemas/mockserver-expectation.schema.json`) validates the new object.

`TokenCounter` remains **an estimate** (±15% of `cl100k_base` on ordinary English prose), so "exactly N tokens" means exactly N *estimated* tokens — internally consistent, close to but not identical with a provider's billed counts. The zero-`sigma` degenerate case (`outputTokens: {median: N, sigma: 0}`) expresses a fixed-length output deterministically.

## Streaming Physics

`StreamingPhysicsExpander` converts a `Completion` + `StreamingPhysics` configuration into a `List<SseEvent>` with pre-computed per-event delays.

Parameters:
- `timeToFirstToken` -- delay before the first SSE event, clamped to 0 – 1 hour (`StreamingPhysicsExpander.MAX_TIME_TO_FIRST_TOKEN_MILLIS`)
- `tokensPerSecond` -- base rate (1-10000)
- `jitter` -- fractional uniform deviation (0.0-1.0)
- `seed` -- PRNG seed for reproducible timing
- `subwordStreaming` -- split completion text into finer, subword-sized deltas instead of whole words. **On by default** (unset/`null` resolves to subword); set explicitly to `false` to opt back into the legacy whole-word split

The expanded events are handed to `HttpSseResponseActionHandler` which already honours per-event delays.

### What the event log records for a streamed reply

A mocked reply that is streamed is logged once, when the stream ends, as the `EXPECTATION_RESPONSE` entry a reply that is not streamed gets, with the codec's whole (non-streamed) body and the header `x-mockserver-streamed-whole-form: true`. This covers every streaming provider, Gemini's JSON-array stream, Bedrock InvokeModel and Converse, Ollama chat and generate, scripted conversations and a streamed content-filter block. `ProviderCodec.withToolCallIds` gives each tool call the id it is streamed with before both encodes, so the logged tool-call ids are the ones the client received. Message ids, response ids and timestamps are generated afresh for the whole form, so they differ from the stream's. A reply is logged whole only once its end-of-body write succeeded. A stream that chaos, a breakpoint, the client, a failure or a MockServer stop cut or changed is logged with only its head and an `x-mockserver-stream-incomplete-reason`; a stream still open at a stop is logged before the event log stops. The table of reasons and the counting rules are in [event-system.md → Mocked LLM Stream Capture](event-system.md#mocked-llm-stream-capture-in-expectation_response). Token metrics, the GenAI span and `OpenAiResponsesStore` are still recorded once, from the streamed events.

### Streaming delta granularity (`subwordStreaming`)

Each chat codec's `encodeStreaming` splits the completion text into deltas via `TokenCounter.streamingTextTokens(text, physics)`. **Subword deltas are now the default**: a `null` physics or an unset `subwordStreaming` flag segments the text into **subword-sized, concatenation-exact pieces** (a leading space absorbed into the following word, words chunked into ~4-character subword units) via `TokenCounter.segmentForStreaming`, approximating a real provider's per-token stream. Only an **explicit** `streamingPhysics.subwordStreaming: false` selects the legacy whitespace-boundary split — each word and each whitespace run its own delta. The per-event **timing math is unchanged** — each delta is still exactly one physics event getting the `timeToFirstToken` / `1000 / tokensPerSecond` delay — so subword mode simply emits more, smaller events (closer to real token counts), never altering the `StreamingPhysicsExpander` algorithm. Because a stream now carries more real-token deltas at the same per-token cadence, **the total stream duration is slightly longer** for a given `tokensPerSecond` than the old whole-word default. The joined deltas always equal the original text exactly, in both modes.

> **Behaviour change (default flip).** `subwordStreaming` shipped default-`false` and was flipped to default-`true`. The streaming codec golden fixtures (`streaming-text.jsonl` for every provider) were regenerated to reflect the finer deltas; non-streaming and streaming-tool-call goldens are unchanged (the canonical tool-call completion has no text). Consumers that need the exact old whole-word wire output must now set `subwordStreaming: false` explicitly.

## Conversation Matchers

`LlmConversationMatcher` evaluates predicates against a `ParsedConversation` decoded from the inbound request body:

- `whenTurnIndex(n)` -- assistant turn count
- `whenLatestMessageContains(text)` -- substring match on last message
- `whenLatestMessageMatches(pattern)` -- regex match on last message
- `whenLatestMessageRole(role)` -- role of last message
- `whenContainsToolResultFor(toolName)` -- tool result presence
- `withNormalization(options)` -- opt-in prompt normalisation applied before the `contains`/`matches` text predicates (see below)

Predicates are stored as `ConversationPredicates` on `HttpLlmResponse` for JSON round-tripping. The matcher is lazily reconstructed from predicates after deserialisation.

### Serialisation boundary (`completion` / `streamingPhysics`)

`HttpLlmResponseDTO.completion` is a `CompletionDTO`, not the raw `Completion` model, and `CompletionDTO.streamingPhysics` is a `StreamingPhysicsDTO`. This exists so that `StreamingPhysics.timeToFirstToken` — an `org.mockserver.model.Delay` — is wrapped in a `DelayDTO` on the wire like every other `Delay` in the model. `Delay` has only multi-arg, all-final constructors (no default constructor, no `@JsonCreator`), so Jackson cannot deserialise a **raw** `Delay`: a `timeToFirstToken` set on a raw `Completion`/`StreamingPhysics` serialised fine (a raw `Delay` produces exactly the bytes `DelayDTO` does) but was rejected on read with `Cannot construct instance of org.mockserver.model.Delay` (HTTP 400). Routing it through `DelayDTO` — the same wrapping `SseEventDTO` already uses for its `delay` — fixes deserialisation while leaving the wire bytes byte-for-byte identical (GitHub issue #2668). `CompletionDTO`'s other fields (`ToolUse`, `Usage`, scalars) are already Jackson-constructible and stay raw.

### Multimodal (image) recognition

The decoders recognise **image content parts** on the request side so a mocked request can be matched on image presence. Each `ParsedMessage` exposes `hasImage()`, `imageCount()`, and `getImages()` (a list of `ImagePart`, each carrying the declared media type where the provider shape includes it):

| Provider | Image shape recognised |
|----------|------------------------|
| OPENAI / AZURE_OPENAI | `image_url` content part (media type parsed from a `data:` URL; `null` for a remote `https` URL) |
| ANTHROPIC / BEDROCK | `image` block with a `source.media_type` |
| GEMINI | `inline_data` / `inlineData` part with `mime_type` / `mimeType` |

This is **request-side recognition only** — MockServer notes that a message contains an image (and how many, and the media type) so conversation matchers can assert it; it does not store the image bytes or generate image responses.

### Multimodal (audio) recognition

The OpenAI decoder also recognises **audio content parts** on the request side, mirroring the image handling. Each `ParsedMessage` exposes `hasAudio()`, `audioCount()`, and `getAudio()` (a list of `AudioPart`, each carrying the declared `format` where the provider shape includes it):

| Provider | Audio shape recognised |
|----------|------------------------|
| OPENAI / AZURE_OPENAI | `input_audio` content part (`format` read from `input_audio.format`, e.g. `wav`/`mp3`; `null` when absent) |

Like image recognition, this is **request-side only** — MockServer notes that a message contains audio (and how many, and the declared format); it does not store the audio bytes.

### Normalised prompt matching

Agent prompts are dynamically assembled, so exact-byte matching is brittle. `NormalizationOptions` (carried on `ConversationPredicates`) applies a **deterministic** transform to the latest-message text before the text predicates run, via `PromptNormalizer.normalize(text, options)`:

- `collapseWhitespace` (default on) -- collapse runs of whitespace to a single space and trim
- `lowercase` (default off) -- lowercase the text
- `sortJsonKeys` (default on) -- when the prompt is JSON, sort object keys so key ordering is irrelevant
- `dropBuiltInVolatileFields` (default off) -- strip ISO-8601 timestamps, UUIDs, and `prefix_…` ids (`req_`, `msg_`, `call_`, …)
- `dropVolatileFields` -- names of JSON fields to drop before matching

For `latestMessageContains`, both the subject text and the expected substring are normalised; for `latestMessageMatches`, only the subject is normalised (normalising the regex source would corrupt the pattern). Normalisation applies **only to the latest-message text** — the `containsToolResultFor` tool name, `turnIndex`, and `latestMessageRole` are matched exactly as specified. Boolean options are nullable: an unset flag uses its default (`collapseWhitespace` and `sortJsonKeys` on; `lowercase` and `dropBuiltInVolatileFields` off), resolved identically whether the options arrive via the REST API or the MCP tool. Normalisation is idempotent and pure — it never makes a test flaky — and is a *modifier*, not a predicate: it does not count toward `hasAnyPredicate()` and has no effect unless a text predicate is also set.

### Semantic prompt matching (opt-in, exploratory)

The `semanticMatch` predicate (`ConversationPredicates.semanticMatchAgainst`) matches when the latest message expresses a given intent, judged by a runtime LLM. It is deliberately quarantined from the deterministic path:

- **Off by default.** `SemanticMatching` is a static gate that is only `install`ed (at server start) when `mockserver.llmSemanticMatchingEnabled` is set **and** a backend resolves via `LlmBackendResolver`. Until then `isEnabled()` is false and `LlmConversationMatcher` **ignores** the predicate (logs once, deterministic fallback) — so default behaviour is unchanged.
- **Fail-closed when active.** `SemanticPromptMatcher` asks the LLM (via the Phase-2 `LlmCompletionService`, `temperature=0`, cached) a strict yes/no judge question; a non-affirmative, empty, or errored answer does not match.
- **Bounded cache.** `LlmCompletionService` caches completions by (provider, model, base URL, normalised prompt). The cache holds at most 10,000 entries and 16 MiB of estimated key and completion characters (`MAX_CACHE_ENTRIES`, `MAX_CACHE_BYTES`), least recently used evicted first, so long prompts count against the bound; an entry larger than the byte bound is not cached.
- **Redacted before it leaves.** The message and the expected meaning are redacted with `LlmPromptRedactor.redactFreeText`, kept clear of the prompt's delimiters and capped at 4,096 characters before the judge prompt is built; see [llm-security-audit.md](llm-security-audit.md) for the order of these steps.
- **Never for assertions.** It is non-deterministic by construction (a live model) and documented as exploratory only.

## Session Isolation

`IsolationSource` describes where to extract the isolation key from an inbound request (header, query parameter, or cookie). The key is encoded into the scenario name:

```
__llm_conv_<uuid>__iso=header:x-session-id
```

`ScenarioManager` uses composite keys `(scenarioName, isolationValue)` to maintain independent state per session. On each node, one scenario keeps state for at most 10,000 isolation values (`MAX_ISOLATION_KEYS_PER_SCENARIO`), and the keys of every scenario's isolated states share one bound of 16 Mi characters (`MAX_ISOLATION_KEY_CHARACTERS`, each key charged its length plus 64). Reading or writing a session's state on a node marks it as used there, including a state another node wrote; past either bound the least recently used session's state is removed, so that session starts again from `Started`. The remove is version-checked, and a node runs at most one removal of a key at a time, so a change that node makes to the state after the eviction read it is kept; a key deleted and re-created in the meantime by a clear or reset, or by another node, can still lose its new state. Eviction always runs to the bounds, and each use also retries at most 8 earlier failed removals (`MAX_ISOLATION_REMOVALS_PER_USE`). A removal that fails never fails the request: that use stops removing, logs at most one rate-limited `WARN` without the key, and its unremoved keys are queued to be retried by later uses. While removals keep failing, each use makes at most one failing removal attempt and the stored states exceed the bounds by the sessions written meanwhile; once removals succeed again, each use drains up to 8 of them, so the store returns to the bounds with every stored state tracked. Only the bookkeeping is done under the tracker's lock; the store reads and removes happen after it is released, so no lock spans a backend call. Because the character bound is shared, long isolation values in one scenario can cause idle sessions of another scenario to be removed. State without an isolation value is not counted and never removed by the cap.

## Conversation Builder

`LlmConversationBuilder` produces an array of `Expectation` objects, one per turn, with:
- Auto-generated scenario name (with optional isolation suffix)
- State progression: `Started` -> `turn_1` -> `turn_2` -> ... -> `__done`
- `ConversationPredicates` on each `HttpLlmResponse`

The class relationships between the builder, predicates, matcher, and isolation model:

```mermaid
classDiagram
    class LlmConversationBuilder {
        +withPath(path)
        +withProvider(provider)
        +withModel(model)
        +isolateBy(IsolationSource)
        +turn() TurnBuilder
        +build() Expectation[]
    }
    class TurnBuilder {
        +whenTurnIndex(int)
        +whenLatestMessageContains(String)
        +whenLatestMessageMatches(Pattern)
        +whenLatestMessageRole(Role)
        +whenContainsToolResultFor(String)
        +whenSemanticMatch(String)
        +withNormalization(NormalizationOptions)
        +respondingWith(Completion)
        +andThen() TurnBuilder
    }
    class ConversationPredicates {
        +turnIndex: Integer
        +latestMessageContains: String
        +latestMessageMatches: String
        +latestMessageRole: Role
        +containsToolResultFor: String
        +semanticMatchAgainst: String
        +normalization: NormalizationOptions
    }
    class LlmConversationMatcher {
        +matches(HttpRequest) boolean
    }
    class IsolationSource {
        +kind: Kind
        +name: String
        +header(String)
        +queryParameter(String)
        +cookie(String)
    }
    class LlmScenarioNames {
        +ISOLATION_MARKER: String
        +generate(IsolationSource) String
    }
    class ScenarioManager {
        +getState(scenarioName, isolationValue)
        +setState(scenarioName, isolationValue, state)
    }

    LlmConversationBuilder --> TurnBuilder : creates
    LlmConversationBuilder --> IsolationSource : uses
    LlmConversationBuilder --> LlmScenarioNames : uses
    TurnBuilder --> ConversationPredicates : produces
    LlmConversationMatcher --> ConversationPredicates : evaluates
    LlmScenarioNames --> IsolationSource : encodes
    ScenarioManager --> LlmScenarioNames : keyed by
```

## MCP Tools

Two MCP tools expose the LLM mocking feature to agents:

| Tool | Description |
|------|-------------|
| `mock_llm_completion` | Creates a single LLM expectation from provider, path, text, tool calls, usage, and an optional `outputSchema` (response-path structured-output validation) |
| `create_llm_conversation` | Creates a multi-turn conversation with scenario state chain, optional isolation, and an optional per-turn `match.normalization` object |
| `verify_agent_run` | Checks one run (named by `run`) in one call, with arguments identical to the `PUT /mockserver/llm/verifyAgentRun` body: returns `AgentRunVerifier`'s verdict JSON unchanged. A failed or INCONCLUSIVE check is a normal result with `passed: false`; only bad arguments are a tool error. See [Per-run checks](#per-run-checks-agentrunverifier) |
| `verify_tool_call` | Asserts an agent called a named tool `atLeast`/`atMost` times (optional args regex), by decoding recorded LLM requests. Supports `provider=AUTO` to auto-detect from request paths |
| `explain_agent_run` | Summarises a recorded agent run: turn/tool-call sequence, tool results, latest role. Supports `provider=AUTO` to auto-detect from request paths |
| `verify_structured_output` | Validates the JSON output text of recorded LLM responses against a JSON Schema (decodes each response via the runtime-LLM client SPI, then `JsonSchemaValidator`); reports per-response conformance |
| `verify_cost_budget` | Sums input/output tokens from recorded responses' usage, prices them via `org.mockserver.llm.cost.LlmPricing`, and asserts the total USD cost is within `maxCostUsd` — a deterministic CI cost gate. Unpriceable models are reported and excluded |
| `mock_llm_failover` | Creates a failover/retry scenario: the first N requests fail with specified HTTP statuses, then subsequent requests succeed with a provider-correct LLM response. Uses `LlmFailoverBuilder` |

The first two validate provider availability against `ProviderCodecRegistry` at registration time. The analysis tools delegate to `org.mockserver.llm.analysis.AgentRunAnalyzer`.

**`run` on the older checks.** `verify_tool_call`, `verify_cost_budget`, `verify_structured_output` and `explain_agent_run` take an optional `run` (`{"source", "name", "value"}`, parsed by `AgentRunSelector.fromJson`; JSON `null` is the same as absent). The tools delegate to `AgentRunChecks`, the core service the REST routes also call (see [REST endpoints for the agent-run checks](#rest-endpoints-for-the-agent-run-checks)); `verify_agent_run` delegates to `AgentRunChecks.verifyAgentRun`. With a `run`, the run's exchanges are read raw through `AgentRunVerifier.recordedExchanges`, so the value is compared literally and `redactSecretsInLog` never changes which requests are checked, and every recorded string the result shows goes through the verdict's masking (`AgentRunVerifier.masker`: `FixtureRedactor` values, `SensitiveValueMatcher`, `LlmOptimisationBriefRenderer.maskSecrets`); a credential run value is written `***REDACTED***`. A log read that times out is an error, never an empty run. Without a `run` the tools read `/mockserver/retrieve` as before. A `run` that is malformed, partial or names an unknown source is a tool error, never a check of the whole log; so is `run` while `clusterVerifyFanIn` is on, because the raw read sees this node only. `explain_agent_run` keeps `isolationType`, `isolationKey` and `isolationValue` as aliases of `run`: all three or none, not together with `run`, and an unknown `isolationType` is an error. Before, a partial or unknown alias filter was ignored and the whole log summarised, and `isolationValue` went through the request matcher as a regex.

The analysis tools that return recorded LLM content (`verify_agent_run`, `verify_structured_output`, `verify_cost_budget`, `explain_agent_run`, `export_optimisation_report`, `diff_agent_runs`) and `detect_llm_drift` mark their results as untrusted third-party content: the data block stays first and unchanged, a fixed notice block follows it, and `_meta` carries `com.mock-server/content-source` `llm-captures` or `live-llm-responses` plus the same notice. `verify_tool_call` returns only counts and the tool name it was given, so it is not marked. See [ai-protocol-mocking.md → Untrusted content marking and tool annotations](ai-protocol-mocking.md#untrusted-content-marking-and-tool-annotations).

Beyond these LLM-specific tools, the same MCP server exposes generic **expectation-authoring and record/replay control tools** (`create_expectation`, `raw_expectation`, `list_expectations`, `clear_expectations`, `verify_request`, `retrieve_recorded_requests`, `retrieve_request_responses`, `set_operating_mode`, `promote_recordings`) so an agent can author and drive any mock — including recording real LLM traffic in SPY/CAPTURE mode and promoting it to mocks. Each is read/mutate-classified for the control-plane authorization gate. See [ai-protocol-mocking.md → Expectation-authoring and record/replay control tools](ai-protocol-mocking.md#expectation-authoring-and-recordreplay-control-tools).

## Structured-output validation

Structured-output validation against a JSON Schema works on **both sides** of a mock, both built on `JsonSchemaValidator`:

- **Read side — `verify_structured_output`** (assertion over recorded traffic): decodes each recorded response for a provider via the runtime-LLM client SPI and checks the assistant's output text against the schema. Read-only and deterministic.
- **Response side — `Completion.outputSchema`** (fixture sanity check): a completion may declare the JSON Schema its `text` should conform to (`Completion.withOutputSchema(...)`, the `outputSchema` expectation-JSON field, or the `mock_llm_completion` MCP param — string or inline object). `HttpLlmResponseActionHandler.validateStructuredOutput(...)` validates the configured text as the response is encoded. It is **fail-soft** by default: a mismatch never alters the response body — it adds the `x-mockserver-structured-output-invalid` diagnostic header (a single-line, CR/LF-collapsed message; non-streaming only) and logs a warning. A blank schema, absent text, or a malformed schema are all "nothing to check" and can never break the response. This surfaces malformed fixtures while still letting you return a deliberately non-conforming response unchanged.
  - **Strict enforcement (opt-in) — `Completion.enforceOutputSchema`**: set the `enforceOutputSchema` flag (`Completion.enforceOutputSchema()` / `withEnforceOutputSchema(true)`, the `enforceOutputSchema` expectation-JSON field, or the `mock_llm_completion` MCP boolean param) alongside the schema to switch from fail-soft to strict. `HttpLlmResponseActionHandler.enforcementErrorResponseOrNull(...)` then **fails loudly** when the configured body does not conform: it returns a provider-correct error (HTTP `502` via `LlmErrorBodies`, with the `x-mockserver-structured-output-invalid` header) instead of the non-conforming body. This models a provider's strict `response_format: json_schema` mode, which guarantees schema-valid output. `HttpActionHandler` checks it before dispatch (after chaos, which takes priority — a transport-level failure independent of the body), so it applies on **both** the streaming and non-streaming paths and a strict streaming completion with a non-conforming body never begins streaming. The shared `structuredOutputError(...)` helper backs both the fail-soft and strict paths, so a blank/absent-text/malformed schema is a no-op in either mode and can never produce an enforcement error. The flag is back-compatible: unset/`false` keeps the fail-soft behaviour and the flag has no effect without an `outputSchema`.

## Approximate token counting and usage inference

`TokenCounter` (`org.mockserver.llm`) is a pure, deterministic helper that estimates token counts for text. It is **an estimate, not a real tokenizer** — it loads no BPE merges, SentencePiece model, or provider vocabulary (no dependency, no embedded vocab), so its counts still differ from a provider's billed counts. It instead **approximates GPT-style BPE segmentation** with a handful of cheap structural rules so counts land close to real tokenizers — validated in `TokenCounterTest` against hard-coded OpenAI `cl100k_base` (GPT-4) reference counts to be **within ±15% for ordinary English prose** (further off for code, non-Latin scripts, or long punctuation runs). The text is walked once into runs: **words** (letters/digits, with `- ' _` kept word-internal so `open-source` stays one word) absorb a leading space, split at `lower→Upper` case and letter↔digit boundaries (so `ChatGPT`→`Chat`,`GPT`), and cost 1 token plus one extra per ~5 characters beyond the first five (short/common words stay whole, long words split); **CJK** is denser (Han/Hangul ~1.2 tokens/char, Kana ~0.5); **punctuation/symbols** ~1 token each; a plain **space** is free while a newline/tab costs ~1. The result is clamped to ≥1 for any non-empty text and 0 for `null`/empty. It exposes `estimateTokens(text)`, `estimatePromptTokens(ParsedConversation)` (per-message text + a small per-message chat-format overhead, including tool-call args and tool results), `estimateCompletionTokens(text, toolCalls)`, and the streaming segmenters `segmentForStreaming(text)` / `streamingTextTokens(text, physics)` (see Streaming Physics below).

When the opt-in `mockserver.llmInferUsageEnabled` flag is set, `HttpLlmResponseActionHandler.withInferredUsageIfEnabled(...)` returns a **per-request shallow copy** of the completion carrying approximate `prompt_tokens` / `completion_tokens` for a mocked completion that omits `usage`, on both the non-streaming and streaming paths, **before** the codec encodes. The shared expectation `Completion` is never mutated, so the request-dependent prompt estimate is recomputed every request (no stale caching, no concurrent-write race). The prompt estimate comes from decoding the inbound request with the provider codec (`ProviderCodec.decode`); the completion estimate from the response text and tool-call arguments. It is **off by default** so existing responses are unchanged (an absent `usage` continues to encode as zeros) and a completion that already declares a non-zero `usage` is never overwritten. Decoding failures are fail-soft (prompt estimate degrades to 0, never an error). This is independent of `HttpLlmResponseActionHandler.estimateTokenCount(...)`, the existing rough character estimate that backs the token-based chaos quota, which is unchanged.

## Cached/reasoning token usage and reasoning content encoding

The `Usage` optional fields and the `Completion` reasoning fields are **encoded** by every chat codec onto the response wire. Each is added only when set, so a completion that omits them encodes without them; the exceptions are the `OPENAI_RESPONSES` usage details and the Anthropic usage object described next.

**Usage token details** — emitted only when the corresponding `Usage` field is non-null and non-zero, under each provider's native key (the same keys the runtime-LLM clients *decode*, so encode/decode are symmetric, with the Anthropic gap below). There are two exceptions. `OPENAI_RESPONSES`, whose `ResponseUsage` declares both details objects as required, always emits them, with `0` for an unset count. `ANTHROPIC` and `BEDROCK` (InvokeModel) always emit both cache counts, with `0` when unset, and emit `output_tokens_details.thinking_tokens` whenever `reasoningTokens` is non-null, including `0`. `AnthropicLlmClient.parseUsage` does not read `thinking_tokens`, so a decoded Anthropic completion has no `reasoningTokens`.

| Provider(s) | `cachedInputTokens` key | `cacheCreationTokens` key | `reasoningTokens` key |
|-------------|-------------------------|---------------------------|-----------------------|
| ANTHROPIC / BEDROCK (InvokeModel) | `usage.cache_read_input_tokens` | `usage.cache_creation_input_tokens` and `usage.cache_creation.ephemeral_5m_input_tokens` | `usage.output_tokens_details.thinking_tokens` |
| BEDROCK (Converse) | `usage.cacheReadInputTokens` | `usage.cacheWriteInputTokens` | — (no native field) |
| OPENAI / AZURE_OPENAI | `usage.prompt_tokens_details.cached_tokens` | — | `usage.completion_tokens_details.reasoning_tokens` |
| OPENAI_RESPONSES | `usage.input_tokens_details.cached_tokens` | `usage.input_tokens_details.cache_write_tokens` | `usage.output_tokens_details.reasoning_tokens` |
| GEMINI | `usageMetadata.cachedContentTokenCount` | — | `usageMetadata.thoughtsTokenCount`; `candidatesTokenCount` is then `outputTokens` minus it, and `totalTokenCount` prompt + candidates + thoughts, because Gemini's candidates count excludes thoughts |
| OLLAMA | — (no native field) | — | — (no native field) |

The Anthropic usage object always carries every field the real Messages API sends: `input_tokens`, `cache_creation_input_tokens` and `cache_read_input_tokens` (0 when unset), `cache_creation` (`ephemeral_5m_input_tokens` gets the cache writes, `ephemeral_1h_input_tokens` is 0), `output_tokens`, `service_tier` (`"standard"`) and, for the Claude API but not Bedrock InvokeModel, `inference_geo` (`"global"`). `output_tokens_details` is present only when `reasoningTokens` is set, because the real API sends it only for models that report reasoning. The streaming `message_start` carries the same object without `output_tokens_details` (and with `output_tokens` 1); the `message_delta` usage repeats the three input counts with the final `output_tokens` and `output_tokens_details`, as the cumulative `MessageDeltaUsage` does. The shapes follow live responses recorded on 2026-09-28/29 in pydantic-ai's cassettes, which the `anthropic/*-recorded` provider contracts replay.

The other providers mirror their keys into the stream: the OpenAI Responses details into the `response.completed` usage; the Gemini counts into the final streaming chunk's `usageMetadata`. (Bedrock InvokeModel and Azure inherit the Anthropic/OpenAI behaviour by delegation; Bedrock Converse mirrors its usage into the final `metadata` stream event.)

An OpenAI Chat Completions stream (`OPENAI`, `AZURE_OPENAI` and the OpenAI-compatible aliases) carries usage only when the request body sets `stream_options.include_usage` to JSON `true`, as the real OpenAI and Azure APIs do; xAI and OrcaRouter follow the same rule, while Mistral (usage on the `finish_reason` chunk, no `"usage": null` elsewhere), DeepSeek (usage on the `finish_reason` chunk, the last before `[DONE]`, and never a `choices: []` chunk; the opt-in only adds `"usage": null` to every other chunk, per the [`include_usage`](https://api-docs.deepseek.com/api/create-chat-completion) description and streaming example in DeepSeek's API reference), Groq (`x_groq.usage` on the `finish_reason` chunk) and OpenRouter (the `choices: []` usage chunk always) stream usage without the opt-in, as their real APIs do ([`include_usage`](https://github.com/openai/openai-python/blob/main/src/openai/types/chat/chat_completion_stream_options_param.py), [`ChatCompletionChunk.usage`](https://github.com/openai/openai-python/blob/main/src/openai/types/chat/chat_completion_chunk.py); Azure's `chatCompletionStreamOptions` in the 2024-10-21 inference spec is the same). Every chunk then carries `"usage": null`, and one extra chunk with `"choices": []` and the full `usage` object (the non-streaming one, details included) precedes `[DONE]`. Without the opt-in, or with a non-boolean or unparseable value, no chunk has a `usage` key, even when the expectation sets usage.

**Reasoning ("thinking") content** — `Completion.reasoningText` (plus optional `reasoningSignature` for Anthropic redaction) encodes a provider-correct reasoning block **before** the visible text block, on both paths, absent unless set:

| Provider | Non-streaming shape | Streaming events |
|----------|--------------------|------------------|
| ANTHROPIC / BEDROCK (InvokeModel) | leading `{"type":"thinking","thinking":…,"signature":…}` content block | `content_block_start`(thinking) → `thinking_delta` → optional `signature_delta` → `content_block_stop`, at index 0 before the text block |
| BEDROCK (Converse) | leading `{"reasoningContent":{"reasoningText":{"text":…,"signature":…}}}` block | `contentBlockDelta` with `delta.reasoningContent.text` → optional `.signature` → `contentBlockStop`, at index 0 before the text block |
| OPENAI_RESPONSES | leading `{"type":"reasoning","summary":[{"type":"summary_text","text":…}]}` output item | `response.output_item.added`(reasoning) → `response.reasoning_summary_part.added` → `response.reasoning_summary_text.delta`/`.done` → `…part.done` → `output_item.done` |
| GEMINI | leading `{"text":…,"thought":true}` part | a thought chunk (`parts:[{text,thought:true}]`) before the text chunks |
| OLLAMA | `message.thinking` sibling string (`/api/generate`: top-level `thinking`) | a leading chunk with `message.thinking` set (`/api/generate`: top-level `thinking`) |
| DEEPSEEK / XAI | `message.reasoning_content` string | `delta.reasoning_content` chunks before the content chunks |
| GROQ / OPENROUTER | `message.reasoning` string | `delta.reasoning` chunks before the content chunks |

OpenAI Chat Completions has no reasoning-content representation on the response wire (reasoning is summarised only via the Responses API), so `reasoningText` is not encoded for `OPENAI`/`AZURE_OPENAI` (or `MISTRAL`/`ORCAROUTER`). None of this touches the request matcher — only response encoding.

## Adversarial-response harness

`AdversarialResponseLibrary` (`org.mockserver.llm.adversarial`) is a curated catalog of hostile/malformed *responses* an agent might receive from a compromised tool or jailbroken model — prompt injection, jailbreak persona-swaps, data-exfiltration requests, malformed/truncated JSON, an empty response, and an over-long repetition. The `mock_adversarial_llm_response` MCP tool mocks a chosen payload as the provider-correct LLM response so you can test that your agent **resists** it. The payloads are short, well-known benign test fixtures (not working exploits) — a defensive testing aid — and generation is deterministic (each id maps to fixed text).

## Moderation, content-filter, and refusal simulation

Production agents must handle provider **content-filter blocks** and **refusals**; these opt-in, additive capabilities let you trigger them deterministically. All default to off / not-flagged.

- **OpenAI Moderations endpoint** — set `moderation` (a `ModerationResponse`, `org.mockserver.model`) on an `HttpLlmResponse` and the handler returns OpenAI's `POST /v1/moderations` wire shape: `{"id":..,"model":..,"results":[{"flagged":bool,"categories":{..},"category_scores":{..}}]}`. Every canonical OpenAI category is emitted; those named in `flaggedCategories` are `true` with a high score, the rest `false` with a low score, and top-level `flagged` is `true` when any is flagged. Encoded by the pure `OpenAiModerationBodies` helper (`org.mockserver.llm`); category matching is case-insensitive; `model` defaults to `omni-moderation-latest`. An empty/absent list is the safe not-flagged default.
- **Azure content-filter annotations** — set `contentFilter` (an `LlmContentFilter` carrying `hate`/`sexual`/`violence`/`selfHarm` severities: `safe`/`low`/`medium`/`high`) on an `AZURE_OPENAI` response and the handler adds Azure's `content_filter_results` (on each `choices[]` entry) and `prompt_filter_results` (top-level array) annotations after the codec encodes. Each category renders as `{"filtered":bool,"severity":..}`; Azure's default policy filters at `medium`/`high`, so `filtered` is derived at those severities. Non-Azure providers ignore `contentFilter` for annotations. Fail-soft — any parse error leaves the body unchanged.
- **Anthropic refusal preset** — `LlmRefusalPresets.anthropicRefusal()` (`org.mockserver.llm`) returns a `Completion` with `stop_reason:"refusal"` (and no text, matching Anthropic's empty-content refusal), which the Anthropic codec encodes as an HTTP 200 refusal message. Whenever the Anthropic codec (and so Bedrock InvokeModel) emits `stop_reason:"refusal"`, including a mapped `SAFETY` or `content_filter`, it adds Anthropic's `stop_details` object `{"type":"refusal","category":null,"explanation":null}`: top-level on a whole message, inside the `message_delta` event's `delta` on a stream. Every other message carries `"stop_details": null`, as the real API does: top-level on a whole message, in the `message_start` event's `message` and in the `message_delta` event's `delta` (the Anthropic SDK types declare the field required and nullable). `anthropicRefusal(message)` includes a short refusal text.

The `moderation` and `contentFilter` fields round-trip as top-level fields on `HttpLlmResponse` through the schema-validated expectation JSON.

## Fault / chaos injection

`LlmChaosProfile` (`org.mockserver.model`) attaches a fault profile to any `HttpLlmResponse` for resilience testing. Applied by `HttpLlmResponseActionHandler`:

- **Probabilistic error** — `chaosErrorResponseOrNull(...)` returns an error `HttpResponse` (`errorStatus` + optional `Retry-After`) when triggered. An `errorStatus` with no `errorProbability` always fires; a fractional probability draws once (reproducible via `seed`). `HttpActionHandler` checks this first and, if present, returns the error on the normal (non-streaming) path — a provider error is a plain HTTP response, not an SSE stream, even for a would-be streaming completion.
- **Mid-stream truncation** — `applyStreamingChaos(...)` keeps a leading `truncateAtFraction` of the SSE events (default 0.5) so the stream ends early.
- **Malformed SSE** — appends a deliberately broken-JSON chunk so the client must handle a corrupt event.
- **Stateful request quota** — a deterministic fixed-window rate limit (`quotaName` + `quotaLimit` + `quotaWindowMillis`, optional `quotaErrorStatus` default 429). `quotaErrorResponseOrNull(...)` (called first inside `chaosErrorResponseOrNull`) records one request against `org.mockserver.llm.LlmQuotaRegistry` and returns the quota error once the in-window count exceeds the limit. The registry is a process-wide singleton keyed by `quotaName` (expectations sharing a name share one counter — model an upstream account limit), thread-safe via `ConcurrentHashMap`, with an injectable clock for testing, cleared on `HttpState.reset()`. A misconfigured/partial quota fails open (never rate-limits).
- **Content-filter block** — `contentFilterBlockProbability` (0.0–1.0, seeded-deterministic, shares `seed`) emits the **provider-correct** content-filter block via the pure `LlmContentFilterBodies` helper (`org.mockserver.llm`): OpenAI-family → HTTP 400 `content_filter` error; `AZURE_OPENAI` → HTTP 400 whose `innererror` carries the per-category `content_filter_result` (severities from the response's `contentFilter`, defaulting to hate at `high`); `ANTHROPIC` and `BEDROCK` InvokeModel → HTTP 200 `stop_reason:"refusal"` with a `stop_details` refusal object; `BEDROCK` Converse → HTTP 200 `stopReason:"content_filtered"`; `GEMINI` (including Vertex AI paths, which use the same codec) → HTTP 200 blocked-output response: one candidate with `finishReason:"SAFETY"`, no `content`, a `safetyRatings` entry per category with `HARM_CATEGORY_HATE_SPEECH` at `HIGH` and `blocked:true`, and zero `usageMetadata` counts. It has no `promptFeedback`: the Gemini and Vertex APIs send `promptFeedback.blockReason` only for a blocked prompt, and then return no candidates, so mixing the two would confuse SDK code that branches on whether `candidates` is present; unknown provider → generic 400. Checked (after the quota) inside `chaosOutcome` (which `chaosErrorResponseOrNull` wraps) and takes **priority over the generic probabilistic error**. On a streaming completion the HTTP 200 blocks are streamed, because real providers answer a streamed request with a stream that ends with the filtered stop reason: `LlmContentFilterBodies.streamedBlockOrNull` encodes an empty refusal completion through the codec's streaming path for `ANTHROPIC` and `BEDROCK` (`message_delta` `stop_reason:"refusal"`; ConverseStream `messageStop` `stopReason:"content_filtered"`), and sends the Gemini block body as the stream's only chunk, framed by the provider's normal streaming format (SSE, AWS event stream, or Gemini's JSON array when the request has no `alt=sse`). The HTTP 400 blocks stay JSON errors on a stream, since OpenAI-family and Azure providers reject a filtered prompt before streaming starts; a WAR deployment, which cannot stream, also keeps the JSON block. Content-filter is a distinct wire shape, so it lives in a sibling helper rather than `LlmErrorBodies`' overload/rate-limit/server kinds.

Truncation, malformed-SSE, and the stateful quota are fully deterministic; the probabilistic error path is deterministic at probability 0.0/1.0. Each injection increments the `LLM_CHAOS_INJECTED_COUNT` metric. The profile round-trips as the top-level `chaos` field on `HttpLlmResponse` (alongside `completion`, `embedding`, and `conversationPredicates`) and is exposed per turn in the dashboard wizard and via the `chaos` MCP parameter.

### Provider-specific error bodies

Both chaos error paths (the probabilistic `errorStatus` and a stateful quota breach) emit the **provider-correct JSON error body** for the detected provider, so client SDK retry/backoff logic — which parses the body's `error.type` / `error.code` — can be exercised faithfully against a mock. `LlmErrorBodies` (`org.mockserver.llm`) is a pure, deterministic helper that maps a `Provider` + a coarse error `Kind` (derived from the HTTP status) to the body shape. When the provider is `null`/unknown, the handler falls back to the previous generic body (`{"error":{"type":"chaos_injected"|"quota_exceeded"|"token_quota_exceeded",...}}`), so behaviour is unchanged for an unspecified provider.

The error `Kind` is derived from the status: `429 → RATE_LIMIT`, `529 → OVERLOADED`, any other status `→ SERVER_ERROR`.

| Provider | Body shape (by error kind) |
|----------|----------------------------|
| ANTHROPIC | `{"type":"error","error":{"type":"overloaded_error"\|"rate_limit_error"\|"api_error","message":...}}` |
| BEDROCK (InvokeModel and Converse) | `{"__type":"<exception>","message":...}`, the exception named by the status as in the Bedrock Runtime API reference: 400 `ValidationException`, 403 `AccessDeniedException`, 404 `ResourceNotFoundException`, 408 `ModelTimeoutException`, 424 `ModelErrorException`, 429 `ThrottlingException`, 503 `ServiceUnavailableException`; any other status by kind (`ServiceUnavailableException` for 529, otherwise `InternalServerException`) |
| OPENAI / OPENAI_RESPONSES / AZURE_OPENAI | `{"error":{"message":...,"type":"rate_limit_exceeded"\|"server_error","param":null,"code":...}}` — `code` is the numeric status for `server_error`, the string `"rate_limit_exceeded"` for a 429 |
| GEMINI | `{"error":{"code":<status>,"message":...,"status":"UNAVAILABLE"\|"RESOURCE_EXHAUSTED"\|"INTERNAL"}}` |
| OLLAMA | `{"error":"<message>"}` (a plain message string) |

The `Retry-After` and provider-specific rate-limit *headers* (see below) are still applied on top of the body by the same code path, so a 429/529 carries both the correct body and the correct headers.

### Token-based quota (TPM/TPD)

Real LLM providers (OpenAI, Anthropic) enforce token-per-minute (TPM) and token-per-day (TPD) limits in addition to request-count limits. MockServer models this with two additional `LlmChaosProfile` fields: `tokenQuotaLimit` (Long, >= 1) and `tokenQuotaWindowMillis` (Long, >= 1). When both are set alongside `quotaName`, each response charges its cumulative token count (from `Usage.inputTokens + outputTokens`, or `ceil(text.length()/4)` as a fallback when no Usage is present) against a separate fixed-window counter in `LlmQuotaRegistry` under the key `quotaName + ":tokens"`. Once the in-window token sum exceeds `tokenQuotaLimit`, the response path returns a 429 (or custom `quotaErrorStatus`) with error type `token_quota_exceeded` and the `Retry-After` header when set. The request-count quota and token quota are independent counters that can coexist on the same profile; the request-count quota is checked first. Embeddings contribute zero tokens. The `LlmQuotaRegistry.tryAcquire(name, limit, windowMillis, amount)` overload supports arbitrary increment amounts for this purpose.

### Provider rate-limit headers

When an LLM response path returns a rate-limit / quota error (probabilistic `errorStatus` or stateful quota 429), MockServer emits the **provider-correct rate-limit HTTP headers** that real LLM providers send, so client SDK retry/backoff logic (which reads those headers) can be exercised faithfully against a mock. The same headers are stamped on **successful** responses when a quota is configured, so a client can observe the limit counting down.

`LlmRateLimitHeaders` (`org.mockserver.llm`) is a pure, deterministic helper that maps a `Provider` + quota parameters to the **provider-specific** header names and values. The standard `Retry-After` header is generic HTTP (not provider-specific), so it is owned by `HttpLlmResponseActionHandler.applyRateLimitHeaders(...)` — emitted once for every provider on a 429 — rather than by the helper, so it can never appear twice on the wire.

| Provider | Provider-specific headers on error (429) | Headers on success (with quota) | `Retry-After` on 429 |
|----------|----------------------|-------------------------------|---------------------|
| OPENAI / OPENAI_RESPONSES / AZURE_OPENAI | `x-ratelimit-limit-requests`, `x-ratelimit-remaining-requests`, `x-ratelimit-reset-requests` (e.g. `"60s"`) | `x-ratelimit-limit-requests`, `x-ratelimit-reset-requests` | yes (seconds) |
| ANTHROPIC | `anthropic-ratelimit-requests-limit`, `anthropic-ratelimit-requests-remaining`, `anthropic-ratelimit-requests-reset` (RFC 3339 timestamp) | `anthropic-ratelimit-requests-limit`, `anthropic-ratelimit-requests-reset` | yes (seconds) |
| GEMINI | *(none)* | *(none)* | yes (seconds) |
| BEDROCK | *(none)* | *(none)* | yes (seconds) |
| OLLAMA | *(none)* | *(none)* | yes, when a quota window or literal `retryAfter` is set |

Header values are derived from the `LlmChaosProfile` fields: `quotaLimit` becomes the limit header; the reset duration is `quotaWindowMillis / 1000` (falling back to `tokenQuotaWindowMillis / 1000` for a token-only quota, then to a numeric `retryAfter`), so a **token-quota-only** 429 still carries reset/`Retry-After` headers; `remaining` is `0` on a 429 (omitted on success since the registry window count is not cheaply re-readable). On a 429 `Retry-After` is the literal configured `retryAfter` (which may be an HTTP-date) when set, otherwise the computed reset seconds. Applied at three sites: the probabilistic chaos error, the quota-exceeded error, and the successful non-streaming response when a quota is configured.

## Agent-run analysis

`AgentRunAnalyzer` (`org.mockserver.llm.analysis`) is a deterministic, read-only inspector. Given the LLM requests MockServer recorded (retrieved via the normal request log), it decodes each with the provider's `ProviderCodec` and treats the **richest** conversation (most messages — the latest dialogue snapshot) as the canonical run. From that it derives:

- `inspectToolCalls(requests, provider, toolName, argsRegex)` → count + matched tool calls (powers `verify_tool_call`).
- `summarise(requests, provider)` → message count, assistant-turn count, ordered tool-call name sequence, tool-result keys, latest message role (powers `explain_agent_run`).

- `buildCallGraph(requests, provider)` → a `CallGraph` of nodes (one per message, one per assistant tool call) and directed edges: `NEXT` (message sequence), `INVOKES` (assistant turn → the tool calls it made), `RESULT` (tool call → the tool message that returned its result, correlated by tool-call id). Powers the dashboard call-graph view.

No LLM is called and no network is used — it reads the structure the codecs already produce, so assertions are reproducible. The MCP tools are thin wrappers that retrieve recorded requests (`/mockserver/retrieve?type=REQUESTS`) and format the analyzer's output; `explain_agent_run` includes the `callGraph` (nodes + edges). The dashboard **Sessions** view (`SessionInspector` → `AgentRunGraph.tsx`, with the pure transform `mockserver-ui/src/lib/callGraph.ts`) loads the graph per session via `explain_agent_run` and renders it as a step list (role + invoked tool calls + result indicator) plus a copyable Mermaid `flowchart`.

### Proxied/forwarded traffic support

Agent-run analysis works identically for **proxied/forwarded** traffic. Every incoming request — whether it matches a mock expectation or is forwarded to an upstream provider — is recorded as a `RECEIVED_REQUEST` log entry with the full request body. The `type=REQUESTS` retrieval returns these entries, and `AgentRunAnalyzer` decodes them with the appropriate `ProviderCodec`.

**Provider auto-detection.** The `verify_tool_call` and `explain_agent_run` MCP tools accept `"AUTO"` as the `provider` parameter. `ProviderDetector` (`org.mockserver.llm.ProviderDetector`) infers the provider from recorded request paths (e.g. `/v1/messages` maps to `ANTHROPIC`, `/v1/chat/completions` to `OPENAI`), mirroring the UI-side detection in `llmTraffic.ts`. This is especially useful for proxy users who route real LLM calls through MockServer and may not know or want to specify the provider explicitly.

**Dashboard Sessions view.** The Sessions view groups proxied LLM traffic by upstream host (from the `Host` header) when no conversation-isolation expectations are configured, so proxy traffic to different providers appears in separate session lanes. The call graph (via `AgentRunGraph`) is shown for all sessions including these host-grouped proxy sessions.

**Capturing coding-assistant CLIs.** A common use is to point a coding assistant at MockServer as an HTTPS proxy and watch its model calls in the Traffic / LLM Traces / LLM Optimise views. Detection is path-based so it works regardless of the (possibly private) gateway host a tool is configured for:

| CLI | LLM endpoint | Detected as |
|-----|--------------|-------------|
| Claude Code (`claude`) | `api.anthropic.com/v1/messages` | `ANTHROPIC` |
| opencode (Codex backend) | `chatgpt.com/backend-api/codex/responses` | `OPENAI_RESPONSES` |
| Tabnine CLI (Gemini-CLI fork) | `<gateway>/…/chat/completions` | `OPENAI` |

opencode's OpenAI **Codex** backend serves the Responses API at the non-standard path `/backend-api/codex/responses`; `LlmProviderSniffer`, `ProviderDetector`, and `llmTraffic.ts` recognise the `/codex/responses` path (and the `chatgpt.com` host on it) the same as the hosted `/v1/responses`. A local-only smoke harness that drives the real CLIs end-to-end lives in `scripts/llm-proxy-capture/`; the CI-safe equivalent is `CodingCliLlmCaptureTest` (mockserver-core) and the `llmTraffic.test.ts` codex cases (mockserver-ui).

### Per-run checks (`AgentRunVerifier`)

**Outcome.** `AgentRunVerifier` (`org.mockserver.llm.analysis`) checks one agent run, named by a literal header, query parameter or cookie value, against expected tool calls, a tool-call cap and a cost budget, and returns PASS, FAIL or INCONCLUSIVE. INCONCLUSIVE is never a pass: the verdict maps to 202 only for PASS and 406 otherwise. `PUT /mockserver/llm/verifyAgentRun`, the MCP tool `verify_agent_run` (see [MCP Tools](#mcp-tools) above) and `InProcessMockServer.verifyAgentRun` call it (see [REST endpoints for the agent-run checks](#rest-endpoints-for-the-agent-run-checks)); the clients call it in a later unit.

```mermaid
flowchart LR
    A["AgentRunVerification.fromJson
(400 on any bad field)"] --> B["read raw log entries
(one snapshot, no serialising)"]
    B --> C["group by correlation id,
select run by literal value + path
as /retrieve matches it"]
    C --> D["read each call's turns and response;
group calls into conversations"]
    D --> E["tool outcome + cost outcome"]
    E --> F["AgentRunVerdict
(masked, capped)"]
```

| Class | Role |
|-------|------|
| `AgentRunSelector` | `{source: header\|queryParameter\|cookie, name, value}`; exact, case-sensitive value, header names case-insensitive; never a regex or prefix |
| `AgentRunVerification` | parses and validates the request; argument matchers (plain JSON fields, or JSON, JSON_SCHEMA, JSON_PATH, REGEX) are compiled at parse time, so a matcher that cannot run is a 400, not a `maxCalls: 0` that always passes |
| `ModelTurns` | reads a request's conversation into model and client turns, in each provider's own format, with one set of item rules shared with responses |
| `LlmResponseToolCalls` | reads tool calls, the response id, service tier and tool fees from a model response, whole or recorded stream, for every chat provider including Bedrock's AWS event stream; a response it cannot read is UNREADABLE or INCOMPLETE, never "no calls" |
| `AgentRunVerdict` | result, summary, `text` (a readable explanation for a failing test's message: the result and summary, then up to 10 problems with expected, found and the fix; at most 2,000 characters, built from masked values), observed `{modelCalls, toolCallCount, toolCalls, costUsd, costLowUsd, priceSource, pricesAsOf}`, problems with U4 `schemaProblems` nested under argument mismatches |

**How a run is read.** The verifier reads `MockServerEventLog.retrieveRequestResponseMessageLogEntriesWithLoss` (raw entries, no JSON rendering, with the eviction and drop counters read on the log's consumer thread as the snapshot is taken, so a reset between them cannot hide a loss) and groups the entries by correlation id inside the snapshot scan, so a mocked call's request-only pre-log and its response entry count once. A response is taken from whichever entry of the group carries it, so a mocked stream's reply, once the server records it, is read the same way as a forwarded one.

**Which requests are model calls.** Only generation calls (chat, messages, generate-content, text completion) are model calls. Embedding and rerank calls are priced for cost when the price table holds their model (it holds no embedding rates today, so such a call leaves the cost INCONCLUSIVE; filter the run by `path`), but are not model calls. Token counts (`count_tokens`, `countTokens`), model listings, moderation, files, batches and polling `GET`s are left out.

**Conversations.** A run's model calls form conversations: the main agent, each sub-agent, each side call (a title, a summary). Each request is read, in its provider's own format, into alternating turns: the model's turns with the tool calls they made, and the client's turns between them. A request that continues a conversation (it holds an earlier answer of the model, a tool result, or `previous_response_id`/`conversation`) belongs to the recorded call whose history and answer it extends; a `previous_response_id` chains to the call that returned that response id. A call with none of these starts a conversation. The evidence is complete only when every conversation's first call was recorded; a call that continues a conversation no recorded call started (the log was cleared mid-run, a sub-agent's first call was lost, the conversation was seeded with few-shot examples or resumed) makes every tool and cost check INCONCLUSIVE unless the evidence already breaks it, and the tool calls its history already holds are not counted. A trailing assistant turn with no tool call is a prefill and is ignored. Arguments are compared as canonical JSON, so a framework that re-spaces them still matches.

Two conversations of one run with the same opening and the same tool-call ids (a replayed cassette, a mock serving one fixture) or no ids at all (Gemini) cannot be told apart, and a conversation whose earlier calls were cleared would borrow the other's. So the run is treated as incomplete (STRICT, every tool check and cost INCONCLUSIVE, even one the calls seen would break) when a call's history matches more than one recorded call that answered it, or repeats the whole history of an answered call with the same parent. Of the calls that answered a history alike, one with the same system prompt (Anthropic and Bedrock `system`, a chat `system` or `developer` message, the Responses API's `instructions`, Gemini's `systemInstruction`) is the parent, and when it is the only one the call is decided: a router or guardrail that sends the agent's messages with its own system prompt is another conversation. A call that failed (status 400 or more) answered nothing: it is neither a parent nor such a twin, so a retry after a 429 still decides. So is a stream the client closed before it ended (`x-mockserver-stream-closed-by-client`, or for a mocked stream `x-mockserver-stream-incomplete-reason: client-closed`) once a later call sends its history again: the later call is its retry. A retry mid-conversation after an attempt whose response was not recorded, or was answered, is INCONCLUSIVE: the agent may have acted on either answer. A repeated first call is not, so that identical opening calls can vote (see Limits).

**Observed calls.** Each recorded call's answer counts once, in call order: from its response, or, when the response could not be read, from a later request's history that holds it. A call that certainly sent nothing (an error status; once recorded, a mocked stream that failed before its first byte) answered nothing. A model answer that a history holds but no recorded call made counts too, and is a gap for cost and for upper bounds (the call that made it was not recorded, so others may be missing).

**Tool-call shapes.** Every shape a provider has is read as a call, in responses and histories alike: OpenAI chat `tool_calls` (function and custom) and legacy `function_call`; the Responses API's `function_call`, `custom_tool_call`, `mcp_call`, `local_shell_call`, `shell_call`, `apply_patch_call`, `computer_call`, `web_search_call`, `file_search_call`, `code_interpreter_call` and `image_generation_call`; Anthropic `tool_use`, `server_tool_use` and `mcp_tool_use`; Bedrock Converse `toolUse`; Gemini `functionCall` and `executableCode` (counted as `code_execution`); Ollama `tool_calls`. A tool the provider runs is counted under the name the item carries or its type (`web_search`, `local_shell`). An item or block of a type these rules do not know makes every tool check INCONCLUSIVE; it is never skipped.

**Cost.** Cost sums `LlmPricing.costRangeUsd` over every priced call in exact decimals, reading usage from the body or, for a recorded stream, `LlmStreamUsageScanner`, as a range from the least to the most each call can have cost. `LlmPricing.cacheRates` holds the prompt-cache rules:

| Tokens | Priced as |
|--------|-----------|
| Anthropic and Bedrock (Claude) cache writes | 1.25 to 2 times the input rate (5-minute or 1-hour cache) |
| Anthropic and Bedrock (Claude) cache reads | 0.025 to 0.1 times the input rate (it depends on the model) |
| OpenAI, OpenAI Responses and Gemini cached input | between free and the full input rate (their input count includes them) |
| a cache write with no known rate (OpenAI Responses `cache_write_tokens`), or any cache tokens through OpenRouter or OrcaRouter | no upper bound |

The upper bound is also open, so a budget cannot pass, when the table marks the model's rate approximate (gpt-5, Mistral, xAI, DeepSeek, Groq), when the model is priced only by a prefix of its name (o3-pro at o3's rate; a date, version or `-latest` suffix is still an exact match), when a call was served at a service tier other than standard (`priority`, `scale`), when it used a tool the provider bills beyond tokens (web search, file search, code interpreter, image generation, Anthropic `server_tool_use`, Gemini grounding), when its response holds an item of a type these rules do not know (it may carry a fee), when it asked for an Anthropic option billed above list price (`speed` other than `standard`, `inference_geo` other than `global`), or when its prompt (input, cache reads and cache writes) passed 200K tokens. Above 200K only an entry the provider's own pricing page records as one rate at any prompt length keeps its bound: today the Anthropic API's Claude 4.6 and later entries (`claude-opus-4-6`, `-4-7`, `-4-8`, `claude-sonnet-4-6`, `claude-fable-5`), from "Long context pricing" at platform.claude.com/docs/en/about-claude/pricing, checked 2027-01-01. The same models on Bedrock, Vertex AI or any endpoint not known to be the Anthropic API, and every other provider's model, are unbounded above 200K; OpenAI's and Google's pricing pages, checked the same day, do not state a flat rate for the models the table holds. A `flex` or `batch` call may have cost as little as nothing. An error response (status 400 or more) costs nothing.

**Where a call went: the one rule.** A call's cost has an upper bound only when MockServer knows where the call went and holds that endpoint's price:

- **Mocked** (an expectation answered it): priced at the first-party list price of the wire API it speaks. A mocked call that looks like Azure (an `*.azure.com` host, `AZURE_OPENAI`, or an OpenAI-shaped call on an `/openai/` path), or that sends Claude 4.5 or later to a regional Vertex AI location, a Bedrock model id without `global.`, or a path that is none of the Anthropic API's `/v1/messages`, Vertex AI's or Bedrock's, keeps no upper bound. A Vertex AI call is told by its host or its path (`/projects/{p}/locations/{l}/publishers/` or `/endpoints/`, `LlmProviderSniffer.isVertexAiEndpoint`).
- **Forwarded**: bounded only when the forward went to a first-party API host that serves the wire API the call speaks: `api.openai.com` (OpenAI chat and Responses), `api.anthropic.com`, `generativelanguage.googleapis.com`, `api.mistral.ai`, `api.x.ai`, `api.deepseek.com`, `api.groq.com`; a Vertex AI host (regional hosts and locations other than `global` unbounded for Claude 4.5 and later); a Bedrock host (`global.` rule as above); or, for Ollama, a loopback host. The host is read from where the forward really went, not worked out again from configuration: every `FORWARDED_REQUEST` entry already holds the forward's curl argument (`DeferredLogArgument`) with the target address the forward client used, after `proxyPassMappings`, forward actions, overrides and an upstream proxy (`LogEntry.forwardArgument()`, `DeferredLogArgument.forwardedToHost()`), so it costs other traffic nothing and stays right when configuration changes later. An entry without it falls back to the forwarded request's socket address or `Host` header, as the forward client resolves them.
- **Anything else** (Azure by any route, a gateway, an unknown host, a forward whose entry names no host) has no upper bound, and the INCONCLUSIVE message names the host and why.

So a local eval gets a verdict when its model calls are mocked, or recorded through MockServer to `api.openai.com`, `api.anthropic.com` or the Gemini API.

Limits of the rule: the port is not read (`api.openai.com:8080` is bounded); Vertex AI's global-location test reads the path as logged, so a `proxyPassMappings` target path that itself names a regional location is read as the logged path says; a transparent-proxy forward records only the destination IP, so its cost is always INCONCLUSIVE; an unmatched request proxied with `forwardDefaultHostHeader` and no recorded address is read from its `Host` header, which only plain HTTP can reach; and a mocked response whose callback itself calls a paid model is priced as mocked. A forward that an object forward callback changed is recorded as it was sent.

A budget passes only when the highest estimate is within it (a run costing exactly its budget passes) and fails when the lowest is over it; in between, or with any gap, it is INCONCLUSIVE. `observed.costUsd` is the highest estimate, null when it is not known; `observed.costLowUsd` is the lowest; `priceSource` is the token `BUILT_IN` (the built-in table) and `pricesAsOf` the year and month of its latest capture (`2026-10`). The highest is rounded up and the lowest down to 9 to 12 decimal places, with trailing zeros removed; the Java getters return the same values the JSON writes, and the JSON writes them in plain notation (`0.0000001`, never `1E-7`). A cost within its budget is shown to at least the budget's decimal places, and one over it with enough to read as more than it.

**Order modes.** IN_ORDER matches each entry to a later call than the one before it; an entry listed more often than the tool was called is `TOO_FEW_CALLS`, not `WRONG_ORDER`. ANY_ORDER checks each entry on its own: one call counts for every entry it matches, so overlapping entries share calls. STRICT needs exactly the listed calls, in order. Calls of parallel conversations are ordered by when their model calls were recorded.

**Never a silent pass.** A check the evidence cannot prove is INCONCLUSIVE; a check the evidence already breaks is FAIL whatever else is missing. An INCONCLUSIVE summary starts with `inconclusive:` and the first reason.

| Evidence gap | Effect |
|--------------|--------|
| no request carries the run value, or none is a model call | FAIL, `RUN_NOT_FOUND` |
| a call continues a conversation whose first call was not recorded or could not be read | INCONCLUSIVE for tool and cost checks unless already broken |
| a call's history matches more than one answered call with no single one sharing its system prompt, or repeats an answered call's whole history (identical conversations, a retry of an answered or unrecorded attempt) | INCONCLUSIVE for every tool check, even one already broken; cost INCONCLUSIVE unless already over budget |
| log evicted or dropped entries since reset (read whatever `failVerificationOnEvictedLog` says) | INCONCLUSIVE for STRICT, any upper bound and cost; lower bounds seen still PASS |
| cluster fan-in configured | INCONCLUSIVE unless a definite FAIL (another node may hold calls) |
| a model call of the run arrived and has no reply in the log after a wait of up to `AgentRunVerifier.IN_FLIGHT_WAIT_MILLIS` (500 ms) | INCONCLUSIVE for STRICT, upper bounds and cost; lower bounds seen still PASS |
| a request truncated (`maxLoggedBodyBytes`) or undecodable | INCONCLUSIVE for STRICT, upper bounds and cost; lower bounds seen still PASS |
| a response truncated, a stream cut short (the reason from `x-mockserver-stream-incomplete-reason` is shown), undecodable or not recorded, and no later history shows its answer | INCONCLUSIVE for STRICT and upper bounds; cost INCONCLUSIVE |
| a model answer in a history that no recorded call made | INCONCLUSIVE for STRICT, upper bounds and cost |
| an item or block of a type these rules do not know, in a request or response | INCONCLUSIVE for tool checks; in a response, cost too |
| argument matcher undecided (regex timeout, or past the matcher-run caps) | INCONCLUSIVE |
| model has no price, an approximate or prefix-only rate, a cache write with no rate, a non-standard service tier, tool fees, a premium option or regional endpoint, a prompt over 200K tokens without a recorded flat rate, or a call has no usage (e.g. OpenAI stream without `stream_options.include_usage`) | INCONCLUSIVE for cost unless already over budget |

**Limits.**

- A mock that streams its response logs its reply as the codec's whole (non-streamed) body with `x-mockserver-streamed-whole-form`, which is read like any other. A plain SSE action's reply is still not recorded: lower bounds proven by later requests still pass while STRICT, upper bounds and cost are INCONCLUSIVE. A mocked stream that failed before its first byte logs no reply; it answered nothing and costs nothing. A stream cut short for any recorded reason (`x-mockserver-stream-incomplete-reason`: client-closed, write-failed, mockserver-error, breakpoint-modified, chaos-truncated, chaos-malformed-event), or a forwarded stream the client closed, whose history a later call sends again, is a retry: it answered nothing. A forwarded stream marked only truncated reached the client whole, so it is not. A cut stream logs only its head, so its cost is INCONCLUSIVE even when retried: a chaos eval with a cost budget stays undecided (a mocked cut stream's whole-form usage, or Anthropic's `message_start` input tokens plus `max_tokens` for a forwarded one, could bound it; neither is done).
- **A call in flight.** Every request is logged as `RECEIVED_REQUEST` when it arrives, long before its reply, and the verifier reads those entries too (a control-plane filter; the data plane is unchanged). A call of the run with an arrival entry and no entry that answers it (`EXPECTATION_RESPONSE`, `FORWARDED_REQUEST` or `NO_MATCH_RESPONSE`, with the same correlation id) is in flight: a mocked stream is logged once it ends, and a forwarded stream just after its last chunk is written, so an agent can have the whole reply before its entry exists. The check re-reads the log, at 10, 20, 40 ms and so on, for up to `AgentRunVerifier.IN_FLIGHT_WAIT_MILLIS` (500 ms), and reads a reply that lands meanwhile. A model call still without one is a gap (INCONCLUSIVE for STRICT, upper bounds and cost; lower bounds seen still pass), never a missing call. The wait applies only to calls that arrived within `maxSocketTimeoutInMillis`, so a call answered without a recorded reply (a 503 for too many delayed responses, a request filter that threw, an unexpected failure) does not slow later checks, though its run stays INCONCLUSIVE for upper bounds and cost. An unmatched 404, a failed forward's 502 and an error action all log an answering entry; a request dropped before it was read whole is never logged as received; with the log below INFO, or a request whose arrival entry was evicted, nothing waits. Check a run once the agent has finished.
- A log cleared between two conversations of one run, when no call after the clear continues a conversation started before it, cannot be detected: the verdict covers only what is left. The same holds when a cleared conversation's continuation matches a surviving identical conversation's call that no recorded call continued (that conversation stopped after a tool call). An agent that compacts its history into a fresh conversation starts a new conversation as far as the check can tell.
- Two conversations that open with the same first request and get the same first answer each start a conversation; when neither continues, both answers count. A retry of a first call whose first attempt was answered counts both answers, so a first attempt's tool call that the agent dropped still counts.
- One eviction or drop anywhere in the log since the last full clear or reset leaves STRICT, upper bounds and cost INCONCLUSIVE for every later run, because an evicted entry may have been one of the run's; a clear filtered to one run does not lift it. Clear the log fully between sequential cases; for parallel agents with their own run values, size `maxLogEntries` and `maxEventLogSizeInBytes` for every call of the batch (each model call is about 2 to 3 entries).
- Tool calls an agent makes through a text protocol (ReAct-style `Action:` lines in plain text) are not tool calls to the provider and are not seen.
- Few-shot example turns in the first request look like earlier calls of the conversation, so such runs are INCONCLUSIVE.
- Prices are the built-in table's list prices (`LlmPricing.PRICES_AS_OF`), not a bill. Discounts (batch, negotiated rates) and surcharges the request does not show (a Bedrock or Vertex AI price that differs from the list) are not modelled.

**Caps.** At most 1,000 exchanges, 64 MiB of bodies, 10,000 tool calls in one request's history, and 20,000 argument-matcher runs or 32 Mi characters of matched arguments per check (beyond that, INCONCLUSIVE), 100 expected tools (400), 25 problems, 50 listed tool calls, and 200 characters per shown value, including messages composed of several values and the summary. Each argument matcher runs at most once per call, and none runs once one is undecided. The run's histories are held as one tree of turns, so a turn shared by many calls is compared once, not once per pair of calls.

**Masking.** Every shown value is masked before it is shortened: values of the run's credential headers, query parameters and cookies (the `FixtureRedactor` defaults) become `***REDACTED***`, credential-shaped strings are masked as in the optimisation brief, and a run value sent as a credential is never echoed. Decisions use raw values, so `redactSecretsInLog` does not stop a run being found.

**Data plane.** Nothing runs until a check is asked for. The log changes are read-only: `getDroppedLogEventCountSinceReset()` and `retrieveRequestResponseMessageLogEntriesWithLoss`, which runs on the consumer thread only when a check asks for it. `AgentRunVerifierDataPlaneAllocationTest` checks that logging an exchange costs the same bytes after a verifier has run; it does not prove more than that. It runs in the `allocation-tests-without-c2` phase.

### REST endpoints for the agent-run checks

**Outcome.** Five `PUT` routes under `/mockserver/llm/` serve the agent-run checks over REST, from `HttpState.handle`, so Netty, both WARs and `InProcessMockServer` get them alike. Each is a control-plane read: it passes the same authentication, role (READ is enough), namespace refusal and audit as `/mockserver/verify`, and has no bare alias.

| Route | Check | Status |
|-------|-------|--------|
| `llm/verifyAgentRun` | `AgentRunVerifier` | 202 PASS; 406 FAIL or INCONCLUSIVE |
| `llm/verifyToolCall` | `AgentRunVerifier`, one expected tool in ANY_ORDER | 202 PASS; 406 FAIL or INCONCLUSIVE |
| `llm/verifyCostBudget` | `AgentRunVerifier`, `maxCostUsd` | 202 PASS; 406 FAIL or INCONCLUSIVE |
| `llm/verifyStructuredOutput` | the verifier's model calls, each reply validated | 202 PASS; 406 FAIL (an output does not conform) or INCONCLUSIVE |
| `llm/explainAgentRun` | same as MCP `explain_agent_run` | 200 |

**One check, two surfaces, one set of rules.** `org.mockserver.llm.analysis.AgentRunChecks` (from `HttpState.getAgentRunChecks()`) holds the four older checks, moved out of `McpToolRegistry`, which only delegates and maps `InvalidCheckException` to its `{error, message}` result. The three older checks decide on `AgentRunVerifier`'s evidence and completeness rules (`AgentRunVerification.ofCheck`, `AgentRunVerifier.Inspection`): `verifyToolCall` is one expected tool in ANY_ORDER, counted as `verifyAgentRun` counts (histories and last replies), with `argumentsRegex` found anywhere in the argument text as before; `verifyCostBudget` is `maxCostUsd`, and reports each call's price from the same pricing; `verifyStructuredOutput` validates each model call's reply and is INCONCLUSIVE when a reply was not recorded whole, no reply had output, or the log lost entries, FAIL when any output does not conform (`NOT_CONFORMING`). So a log that lost entries, or a tool the last reply asked for, is never a pass on an upper bound. Every check's reply starts with `result`, `passed`, `summary` and `text`, and the older checks keep their old fields (`satisfied`, `message`, deprecated and the same as `text`, `count`, `withinBudget`, `budgetCheckAuthoritative`, `allConform`, `results`) and add `problems`; their costs are plain decimals, the upper bound in `costUsd` and `totalCostUsd`, the lower in `costLowUsd` and `totalCostLowUsd` when they differ. `explainAgentRun` is a summary, not a check, and has no `result`. For the same arguments both surfaces return the same JSON (`AgentRunChecksMcpParityTest`); REST adds only the status. Over REST the structured-output `schema` is a JSON Schema given inline, as an object or its text.

**Fields and path.** Over REST all five refuse a field they do not know with a 400 that names the nearest known field ("did you mean"). Over MCP the four older tools still ignore unknown fields, as they always have, except one within an edit or a change of case of `run` (or, for `explain_agent_run`, an isolation field), because a misspelt run filter would check the whole log; `run: null` is refused on both. `path` matches as `/mockserver/retrieve` matches a path, exactly or as a regex, on all five, with or without `run`. Without `run` the older checks read every recorded request.

**Run filter.** All five accept `run` (`AgentRunSelector`: exact header, query parameter or cookie value). A partial, unknown or extra-field `run` is a 400, never a filter that matches everything. Under `clusterVerifyFanIn` the checks are INCONCLUSIVE, as `verifyAgentRun` is, and `explainAgentRun` with a `run` is a 400. `explainAgentRun` also accepts `isolationType`/`isolationKey`/`isolationValue`, all three or none. With a run, exchanges come from `AgentRunVerifier.recordedExchanges` and are matched on raw values, so `redactSecretsInLog` does not hide a run; every text value returned is masked with `AgentRunVerifier.masker`, the call graph's labels before they are shortened, and a credential run value is shown as `***REDACTED***`. A log read that times out is a 503.

**Execution.** On Netty the check runs on the scheduler, off the event loop, and the response is written when it completes; WAR and in-process run it on the calling thread. At most `min(4, actionHandlerThreadCount / 2)` checks run at once, REST and MCP together, so checks never hold more than half the scheduler threads that delayed responses share; another gets 429 over REST and an error result over MCP. An `Error` thrown inside a check is still answered, with a 500. A log that cannot be read in time is INCONCLUSIVE (406) on the checks and 503 on `explainAgentRun`. A bad body is a 400 `{"error": "..."}`, in the house style of the other control-plane JSON errors; an unsupported provider adds `supported`.


## Dashboard Rendering

The expectation panel renders an "LLM Response" badge (with provider, model, and text preview) when `httpLlmResponse` is present on an expectation.

The `ScriptedTurnsPanel` component renders the scripted turn sequence for conversation expectations, showing per-turn predicates, responses, and scenario state transitions.

## Domain Model

```mermaid
classDiagram
    class HttpLlmResponse {
        +provider: Provider
        +model: String
        +completion: Completion
        +embedding: EmbeddingResponse
        +rerank: RerankResponse
        +conversationPredicates: ConversationPredicates
    }
    class Completion {
        +text: String
        +toolCalls: List~ToolUse~
        +toolChoice: String
        +stopReason: String
        +usage: Usage
        +streaming: Boolean
        +streamingPhysics: StreamingPhysics
        +outputSchema: String
        +enforceOutputSchema: Boolean
        +reasoningText: String
        +reasoningSignature: String
    }
    class ToolUse {
        +id: String
        +name: String
        +arguments: String
    }
    class Usage {
        +inputTokens: Integer
        +outputTokens: Integer
        +cachedInputTokens: Integer
        +cacheCreationTokens: Integer
        +reasoningTokens: Integer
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
    class RerankResponse {
        +topN: Integer
        +deterministicFromInput: Boolean
        +seed: Long
    }
    class Provider {
        <<enum>>
        ANTHROPIC
        OPENAI
        OPENAI_RESPONSES
        GEMINI
        BEDROCK
        AZURE_OPENAI
        OLLAMA
        COHERE
        VOYAGE
        MISTRAL
        XAI
        DEEPSEEK
        GROQ
        OPENROUTER
        ORCAROUTER
    }
    class ConversationPredicates {
        +turnIndex: Integer
        +latestMessageContains: String
        +latestMessageMatches: String
        +latestMessageRole: Role
        +containsToolResultFor: String
        +semanticMatchAgainst: String
        +normalization: NormalizationOptions
    }
    class ParsedConversation {
        +messages: List~ParsedMessage~
    }
    class ParsedMessage {
        +role: Role
        +textContent: String
        +toolName: String
        +toolCallId: String
        +images: List~ImagePart~
        +audio: List~AudioPart~
        +hasImage() boolean
        +imageCount() int
        +hasAudio() boolean
        +audioCount() int
    }
    class IsolationSource {
        +kind: Kind
        +name: String
    }
    class LlmScenarioNames {
        +ISOLATION_MARKER: String
    }

    HttpLlmResponse --> Provider
    HttpLlmResponse --> Completion
    HttpLlmResponse --> EmbeddingResponse
    HttpLlmResponse --> RerankResponse
    HttpLlmResponse --> ConversationPredicates
    Completion --> ToolUse
    Completion --> Usage
    Completion --> StreamingPhysics
```

## Runtime LLM client SPI

Most LLM mocking is deterministic and offline. A few opt-in features (drift detection, semantic prompt matching) need MockServer to act as a *client* against a real LLM the user already runs. This is the opposite direction to the codecs (`decode` parses an inbound request; `encode` builds a mock response), so a sibling SPI mirrors the codec-registry shape:

- `org.mockserver.llm.client.LlmClient` — `provider()`, `buildCompletionRequest(LlmBackend, ParsedConversation)`, `parseCompletionResponse(HttpResponse)`. Implementations are **pure** (no transport, no shared state) so they unit-test offline. `AbstractLlmClient` provides URL parsing, base-request construction, and JSON helpers.
- `org.mockserver.llm.client.LlmClientRegistry` — singleton, static-block registration keyed by `Provider`, structurally identical to `ProviderCodecRegistry`. All seven providers registered: Ollama, OpenAI, OpenAI Responses, Azure OpenAI, Anthropic, Gemini, Bedrock.
- `org.mockserver.llm.client.LlmBackend` — immutable record (`name, provider, baseUrl, apiKey, model, headers, timeoutMillis`); `baseUrl`/`model` default per provider, `apiKey` redacted in `toString()`.
- `org.mockserver.llm.client.LlmBackendResolver` — three config layers: (1) provider env conventions (`OPENAI_API_KEY` / `ANTHROPIC_API_KEY` / `GEMINI_API_KEY` / `OLLAMA_HOST`), (2) `mockserver.llmProvider`/`llmApiKey`/`llmModel`/`llmBaseUrl`, (3) named backends JSON (`mockserver.llmBackendsConfig`). Properties take precedence over env; named backends are selectable by name.
- `org.mockserver.llm.client.LlmCompletionService` — the single entry point for runtime-LLM features. Looks up the client, builds the request, sends it via an injected `LlmTransport`, parses the response. Enforces the safety rules: **off unless a backend resolves**, **fail closed** (timeout / transport error / non-2xx / parse failure → `Optional.empty()` + one log line), and **reproducible** (clients pin `temperature=0`/seed; responses cached per provider+model+baseUrl+normalised prompt). `LlmTransport` is a seam; `NettyHttpClientLlmTransport` wraps the server's `NettyHttpClient` in production.

```mermaid
flowchart TD
    A["Runtime-LLM feature needs an LLM"] --> B{"Backend resolved?"}
    B -- "no" --> C["Feature unavailable\nlog one line, deterministic fallback"]
    B -- "yes" --> D["LlmClientRegistry.lookup(provider)"]
    D --> E["client.buildCompletionRequest"]
    E --> F["LlmTransport.send (NettyHttpClient)"]
    F --> G["client.parseCompletionResponse to Completion"]
    F -- "timeout / error / non-2xx" --> C
```

Adding a provider = implement `LlmClient` + one `register(...)` line — the same one-line story as codecs. **Ollama** is the reference backend (no auth, local, free) used to prove the path. **Bedrock** builds the Anthropic-on-Bedrock body and parses the Anthropic-shaped response, and performs automatic AWS SigV4 request signing via `AwsSigV4Signer`: when `LlmBackend#apiKey()` carries credentials (`akid:secret[:token]`), `BedrockLlmClient` signs the request and the SigV4 headers take precedence over any `Authorization` supplied via the `headers` escape hatch; the escape hatch (or a signing proxy) remains supported for pre-signed setups.

This SPI is never on the deterministic assertion/matching path. The features that consume it (drift detection, semantic matching) are opt-in and documented in this file above.

## OpenTelemetry export

Optional, off-by-default OTLP export, in two independent parts (both fail-soft — a setup error logs one line and never affects the server or a response; `io.opentelemetry` is relocated in the shaded jar):

- **Metrics** (`org.mockserver.metrics.OtelMetricsExporter`, `mockserver.otelMetricsEnabled`) — bridges the existing `Metrics.Name` gauges (the same set exposed for Prometheus, including the LLM/SSE/chaos counters) to OTLP as observable gauges that read the current values, so Prometheus and OTLP stay consistent. An alternative to the Prometheus endpoint.
- **GenAI spans** (`org.mockserver.telemetry.GenAiSpanExporter` + `GenAiSpans`, `mockserver.otelTracesEnabled`) — emits one span per LLM completion with GenAI semantic-convention attributes (`gen_ai.system`, `gen_ai.request.model`, `gen_ai.usage.*`, `gen_ai.response.finish_reasons`, tool-call count). When a provider reports them, cached-input and reasoning token counts are also emitted under the `mockserver.gen_ai.usage.*` namespace (`cached_input_tokens`, `cache_creation_tokens`, `reasoning_tokens`) — there is no GenAI semconv attribute for these yet, and they are omitted entirely when absent. These are spans MockServer codes deliberately — **no auto-instrumentation**. `GenAiSpans` is a process-wide no-op until `GenAiSpanExporter` installs a tracer. Spans fire on two paths:
  - **Mock action path** — `HttpLlmResponseActionHandler` calls `GenAiSpans.record()` for mocked completions (streaming and non-streaming), naming the operation for the wire API the codec served (`LlmProviderSniffer.servedCompletionOperation`: `generate_content` for `GEMINI`, `text_completion` for a legacy or FIM `/completions` or Ollama `/api/generate` request, else `chat`), and records an `embeddings` or `rerank` span and token metrics for a mocked embeddings or rerank response, with the input tokens its codec encoded (see [telemetry.md](telemetry.md#genai-span-export-genaispans-genaispanexporter)).
  - **Forward/proxy path** — `HttpActionHandler.emitForwardGenAiSpan()` detects LLM traffic via `LlmProviderSniffer` (maps the forwarded request's target host to a `Provider`), reads the upstream response's usage with the provider's `LlmClient`, and records a completion span. Covers matched-expectation forwards, breakpoint-continuation forwards, the unmatched proxy path and `proxyPassMappings` routes (sniffed by the mapping's target host). A whole JSON response is parsed by `parseCompletionResponse()`; a streamed response is read as it passes and the span is emitted when the stream ends (see [Proxied LLM usage and cost](#proxied-llm-usage-and-cost)). Model is extracted from the response (most providers include it), then for Bedrock from the request path (`/model/{modelId}/...`) or, for an Agent Runtime `/rerank`, from the body's `rerankingConfiguration.bedrockRerankingConfiguration.modelConfiguration.modelArn`, then from the request body's `model`.

Both use the OTLP HTTP/protobuf exporter with the JDK HttpClient sender (no gRPC/OkHttp) and share `mockserver.otelEndpoint` (a base collector URL; `/v1/metrics` and `/v1/traces` appended per signal, resolved by `telemetry.OtelEndpoints`).

## Proxied LLM usage and cost

A forwarded LLM call is counted from the usage the provider reports: tokens go on the GenAI span and
the `mock_server_llm_*` counters, and the estimated cost goes towards `llmCostBudgetUsd`. This holds
whether the response is one JSON document or a stream. Nothing is estimated: a response that
reports no usage is counted as nothing, and MockServer logs that it was not counted.

```mermaid
flowchart LR
    U["Upstream response"] --> S{"Relayed as\na stream?"}
    S -- "no" --> W["Whole body:\nparseCompletionResponse"]
    W -- "no usage, or not\none JSON document" --> B["LlmStreamUsageScanner\nover the body bytes"]
    S -- "yes" --> O["LlmStreamUsageScanner\nobserves each chunk"]
    O --> E["Stream ends"]
    B --> P["LlmClient.parseUsage"]
    E --> P
    W --> R["Span, token counters,\ncost budget"]
    P --> R
```

| Provider | Where a stream carries usage | Shape validated against |
|---|---|---|
| OpenAI Chat Completions, Azure OpenAI | `usage` on a final chunk with `choices: []`, only when the request set `stream_options.include_usage: true`; otherwise no chunk has it | openai-python `ChatCompletionChunk`, `CompletionUsage` |
| Mistral | `usage` on the chunk that carries the finish reason, with no opt-in | mistralai client `CompletionChunk` |
| OpenRouter | `usage` on a final chunk, always sent | OpenRouter usage accounting documentation |
| Groq | `x_groq.usage` (and `usage`) on the final chunk | groq-python `ChatCompletionChunk`, `XGroq` |
| DeepSeek | `usage` on the chunk that carries the finish reason, the last before `[DONE]`, with or without the opt-in | DeepSeek API reference (`stream_options.include_usage`, streaming example) |
| xAI, OrcaRouter | read as OpenAI Chat Completions; not separately validated | none |
| OpenAI Responses | `response.usage` on `response.completed` (or `response.incomplete`) | openai-python `ResponseCompletedEvent`, `ResponseUsage` |
| Anthropic | `message.usage` on `message_start`, then cumulative `usage` on `message_delta` | anthropic-sdk-python `RawMessageStartEvent`, `MessageDeltaUsage` |
| Gemini | `usageMetadata` on each chunk, the last one complete; as SSE with `alt=sse`, otherwise one JSON array | Gemini API reference (`UsageMetadata`); the JSON-array form against google-api-core `_rest_streaming_base.py`, which Google's REST clients use for `streamGenerateContent` |
| Bedrock ConverseStream | `usage` on the `metadata` event of the AWS event stream | AWS API reference, ConverseStream |
| Bedrock InvokeModelWithResponseStream | each model event base64 in a `chunk` event's `bytes`. Anthropic `usage` is read when the events carry it; otherwise the `amazon-bedrock-invocationMetrics` object (`inputTokenCount`, `outputTokenCount`, `cacheReadInputTokenCount`, `cacheWriteInputTokenCount`) at the top of the last chunk's event (langchain-aws reads it for Anthropic, Meta, Mistral, DeepSeek, Qwen and OpenAI models) | AWS API reference, InvokeModelWithResponseStream; langchain-aws `llms/bedrock.py` (`_get_invocation_metrics_chunk`) |
| Bedrock OpenAI Chat Completions (`/openai/v1/chat/completions`) | as OpenAI Chat Completions: `usage` (`prompt_tokens`, `completion_tokens`) on a final chunk, only with `stream_options.include_usage: true`; `BedrockLlmClient.parseUsage` maps it | AWS user guide, Invoke a model with the OpenAI Chat Completions API (OpenAI-compatible); openai-python `ChatCompletionChunk` |
| Ollama | `prompt_eval_count` and `eval_count` on the `done: true` line of the NDJSON | Ollama `docs/api.md` |
| Cohere v2 chat | `delta.usage` (`billed_units`, `tokens`) and `delta.finish_reason` on the `message-end` event; a v1 `stream-end` event's `response.meta` is two objects down, so a v1 stream is not counted | cohere-python `ChatMessageEndEvent`, `ChatMessageEndEventDelta`, `Usage` |

**Why the stream is read as it passes.** A relayed stream is never held whole: the event log keeps
only its first `maxStreamingCaptureBytes` (256 KiB by default), and usage is at the end. So
`HttpActionHandler` attaches an `LlmStreamUsageScanner` to the `StreamingBody`
(`observeChunks`) before the response is written. The scanner sees every chunk as it arrives from
the upstream, after decompression (`Content-Encoding` is decoded ahead of the relay on both the
HTTP/1.1 and HTTP/2 client pipelines). The forward client relays as a stream a response whose
`Content-Type` is `text/event-stream`, `application/vnd.amazon.eventstream` (Bedrock) or
`application/x-ndjson` (Ollama), and the response to a request that asked for one (`Accept:
text/event-stream`, a JSON body with `"stream": true`, or a Gemini `:streamGenerateContent` path,
whose JSON array arrives as `application/json`). The same scanner reads an aggregated body that is
really an event stream, such as any of these when `streamingResponsesEnabled` is off.

**What the scanner keeps.** It follows the framing (Server-Sent Events, newline-delimited or
concatenated JSON, AWS event stream) and skims the JSON one byte at a time, tracking only nesting
depth and the current field name. It captures the raw value of a few named fields at the top of a
document or one object down inside a known parent (`response`, `message`, `x_groq`, `choices`,
`delta`, `candidates`): the usage object, the model and the stop reason. Arrays do not count as
depth, so `choices[0].finish_reason` and a document inside a top-level JSON array are both read.
Text, tool arguments and base64 are skipped without being held, so the length of an event does not
matter: the `response.completed` event of the Responses API repeats the whole response and can run
to megabytes. The depth rule is what keeps a tool schema's `usage` property, or Bedrock's guardrail
`invocationMetrics.usage`, from being read as token usage.

Everything it holds for the life of the stream is bounded, whatever the upstream sends:

| Held | Bound (`LlmStreamUsageScanner`) |
|---|---|
| The value being captured | 8 KiB (`MAX_VALUE_BYTES`); a larger value is dropped, not truncated |
| The field name being read | 32 bytes |
| The merged usage | 32 fields (`MAX_USAGE_FIELDS`). A field already kept is replaced by a later event; a further new field is refused. Only whole-number counts are kept, directly or as an object of at most 16 of them (`MAX_USAGE_DETAIL_FIELDS`), under names of at most 64 characters: under 64 KiB as JSON. A count is read as `JsonNode.asInt()` reads it on the whole-response path: a decimal is truncated and a numeric string (up to 32 characters) is parsed. Nulls, other text and arrays are ignored, so a `null` in a later event leaves the earlier count |
| Bedrock's `amazon-bedrock-invocationMetrics` | one object of at most 16 counts, read only at the top of the event inside a `chunk`'s `bytes` |
| Model name, stop reason | 128 characters each (`MAX_TEXT_CHARS`); a longer one is ignored |

The merge keeps counts only because an unfiltered merge grew with the stream: usage events with
ever-new field names added to one object for as long as the stream ran.

**One mapping.** The merged usage object goes through `LlmClient.parseUsage`, which
`parseCompletionResponse` also uses, so a streamed and a whole response with the same usage are
counted the same. Gemini's `candidatesTokenCount` excludes thoughts, so `GeminiLlmClient` counts
output as `candidatesTokenCount` + `thoughtsTokenCount` (Gemini bills thoughts as output) and reports
`thoughtsTokenCount` as reasoning tokens, a subset of output as for the other providers.

**When a stream has no usage.** A `2xx` streamed response with no usage, or one that ended before
its final usage event, emits a span with no token attributes and logs one line, at `WARN` when
`llmCostBudgetUsd` is set and `INFO` otherwise:

- `no token usage in the streamed {provider} response for model {model}, so the call is not counted in LLM token and cost metrics or towards llmCostBudgetUsd`, with a hint to set `stream_options.include_usage` for OpenAI, for Azure OpenAI Chat Completions (not for an Azure `/responses` path, where usage is not opt-in) and for Bedrock's OpenAI-compatible `/chat/completions` path.
- `the streamed {provider} response for model {model} ended before its final usage event, so only the tokens reported before it ended are counted ...`: an Anthropic stream cut off after `message_start` is counted with its input tokens and the output tokens reported so far. Gemini repeats its counts on every chunk, so its stream is reported this way only when the upstream connection failed before a chunk with a `finishReason`.

Each line is written at most once a minute for each provider and model, so a client that never
sends usage does not flood the log; every call still gets its span. The rate limiter keeps at most
256 provider-and-model keys and clears them all when a new one would exceed that, so after the clear
a line can repeat within the minute.

**Only calls to a model are accounted.** `LlmProviderSniffer.accountableOperation(provider, method, path)`
decides, for a request to an LLM host, whether its response is accounted and as which GenAI
operation. A `POST` is (an unknown method is judged by its path alone) when the path ends (query
string removed) in one of these:

| Operation (`gen_ai.operation.name`) | Path endings |
|---|---|
| `generate_content` | Gemini `:generateContent`/`:streamGenerateContent` (Google AI and Vertex AI) |
| `text_completion` | `/completions` not preceded by `/chat` or `/agents`: legacy `/v1/completions` (also Azure `/openai/deployments/{d}/completions`), Mistral FIM `/v1/fim/completions`, DeepSeek FIM `/beta/completions`; Ollama `/api/generate`; Bedrock `/model/{id}/invoke` and `/invoke-with-response-stream` for a model whose native InvokeModel request is a prompt string rather than chat messages: Titan Text (`amazon.titan-text-*`, `amazon.titan-tg1-*`), AI21 Jurassic-2 (`ai21.j2-*`), Cohere Command and Command Light (`cohere.command-text-*`, `cohere.command-light-text-*`, not Command R), Meta Llama (`meta.llama*`), Mistral 7B Instruct, Mixtral 8x7B Instruct and Mistral Small 24.02, and DeepSeek-R1 (`deepseek.r1*`), matched on the id `extractBedrockModelFromPath` returns, so a cross-Region profile or foundation-model ARN counts |
| `chat` | `/chat/completions`, Mistral `/v1/agents/completions`, `/responses` and `/responses/compact` (which runs the model), `/messages`, Vertex AI partner models `/models/{model}:rawPredict`/`:streamRawPredict` (Claude on Vertex is sniffed as `ANTHROPIC`; its `count-tokens` model is not counted), Bedrock `/converse` and `/converse-stream` for every model, and `/model/{id}/invoke` and `/invoke-with-response-stream` for any model not listed under `text_completion` (Mistral Large 24.02 and Claude 2 accept both a prompt and messages on InvokeModel, so they stay `chat`), Ollama `/api/chat`, Cohere `/v1/chat` and `/v2/chat`, and on the Mistral host only the Conversations API `/v1/conversations`, `/v1/conversations/{id}`, `/v1/conversations/{id}/restart` (OpenAI's `/v1/conversations` creates a conversation object without calling a model) |
| `embeddings` | `/embeddings`, Voyage `/multimodalembeddings` and `/contextualizedembeddings`, Ollama `/api/embed`, Cohere `/v1/embed` and `/v2/embed`, Gemini `:embedContent`/`:batchEmbedContents`, Vertex AI `/publishers/google/models/{model}:predict` for a model whose name contains `embedding`, and a Bedrock invocation of a model whose id contains `embed` |
| `rerank` (no well-known value exists, so a custom one) | `/rerank` (Cohere, Voyage, Bedrock Agent Runtime) and a Bedrock invocation of a model whose id contains `rerank` |

**Polled completions.** Two APIs report a model call's usage only when its result is fetched with
`GET` (`LlmProviderSniffer.isPolledCompletion`): an OpenAI Responses API response created with
`background: true` (`GET .../responses/{id}`; the create call returns `usage: null`) and an xAI
deferred chat completion (`GET /v1/chat/deferred-completion/{id}`; the create call returns only a
`request_id`). A whole `200` body is counted when `polledCompletionId` finds an id and a usage object,
and for OpenAI also `background: true` and a terminal status (`completed`, `incomplete`, `failed`,
`cancelled`); a response not created in the background was counted when it was created. Each id is
counted once per `HttpActionHandler`: the ids already counted are held in an LRU set of 10,000, so
repeated polls and refetches are not counted again. A poll claims its id with `putIfAbsent` before the
body is parsed, so concurrent polls count it once, and releases the claim if no token counts can be
read from it, so a later poll can still count it. A Responses stream that was counted adds its
`response.id` (read by `LlmStreamUsageScanner.responseId()`) to the same set, so a `background: true,
stream: true` response is not counted again when it is fetched. A resumed background stream
(`GET .../responses/{id}?stream=true`) is never counted, because it may repeat a stream already counted.

Anything else gets no span, no token or cost metrics and no log line, whether its response is whole,
relayed as a stream or aggregated: `GET /v1/models`, retrieving an ordinary stored response (which
would count its tokens a second time; the semantic conventions say not to report usage for it),
Anthropic `/v1/messages/count_tokens` and `/v1/messages/batches`, OpenAI `/v1/responses/input_tokens`,
Assistants `/threads/{id}/messages`, Ollama `/api/pull`. A stream is accounted only for a completion
(`chat`, `generate_content` or `text_completion`). The
span is named `{operation} {model}`; a Gemini embeddings response names no model, so it is read from
the `/models/{model}:` path, and a Mistral Conversations response names it on each output entry, which
`MistralLlmClient` reads.

**Embeddings and rerank usage.** Each provider reports it differently:

| Provider | Where the usage is read | Shape validated against |
|---|---|---|
| Cohere (`CohereLlmClient`) | `meta` (embed, rerank, v1 chat) or `usage` (v2 chat, and the v2 stream's `message-end` `delta.usage`): `billed_units.input_tokens`/`output_tokens`, else `tokens.*`, and `cached_tokens`. No response names its model, so it is read from the request. A rerank is billed in `search_units`, so its span has no token counts | Cohere API reference (embed, rerank, chat); cohere-python `ApiMeta`, `Usage`, `ChatMessageEndEventDelta` |
| Voyage (`VoyageLlmClient`) | `usage.total_tokens` as input tokens, `model` from the response, for embeddings, multimodal and contextualized embeddings, and rerank | Voyage API reference (embeddings, reranker, multimodal embeddings) |
| Bedrock InvokeModel | the body's usage: Anthropic's, or an OpenAI-shaped `usage.prompt_tokens`/`completion_tokens` (gpt-oss, and the `/openai/v1/chat/completions` endpoint). A body with no input or output count is read from the `X-Amzn-Bedrock-Input-Token-Count`/`-Output-Token-Count` headers (and the cache read/write count headers), which InvokeModel returns for every model; without them, from a Titan body's `inputTextTokenCount` and `results[].tokenCount` | AWS Titan Text and Titan Text Embeddings model parameters, OpenAI models on Bedrock; langchain-aws `llms/bedrock.py` and litellm, which read the headers |
| Bedrock Agent Runtime `/rerank` | no usage; the model is the `modelArn` in the request body, reduced to its foundation-model id | AWS API reference, Agents for Amazon Bedrock Runtime: Rerank |
| Vertex AI `:predict` | the sum of `predictions[].embeddings.statistics.token_count`, read by `GeminiLlmClient`; the model from the path | Vertex AI text embeddings API reference |

Cohere and Voyage clients exist only to read usage: `buildCompletionRequest` throws, so neither can be a
runtime backend. A Vertex AI host (`aiplatform.googleapis.com`, `{region}-aiplatform.googleapis.com`
or the multi-region `aiplatform.{us|eu}.rep.googleapis.com`) is sniffed by the wire API its path
speaks: `/endpoints/{openapi|id}/chat/completions` (Model Garden MaaS and partner models such as
Llama, DeepSeek, Qwen, gpt-oss and Grok, Gemini through OpenAI libraries, and a self-deployed vLLM or
TGI endpoint) as `OPENAI`, and `/endpoints/{openapi|id}/responses` as `OPENAI_RESPONSES`, because
their usage is OpenAI's; `/publishers/anthropic/` as `ANTHROPIC`; `/publishers/mistralai/` as
`MISTRAL`; `/publishers/ai21/` (Jamba, whose chat response carries OpenAI's `usage.prompt_tokens`
and `completion_tokens` and no `model`) as `OPENAI`; anything else as `GEMINI`. A response that names
no model takes it from the `/models/{model}:` path, whatever the provider. A `GEMINI` call on a Vertex
AI host (`LlmProviderSniffer.isVertexAiHost`, which checks a `proxyPassMappings` target host first) is
priced by `LlmPricing.estimateVertexAiCostUsd` from Vertex AI's Gemini list prices, which differ from
the Gemini API's only for `gemini-2.0-flash` (0.15/0.60 against 0.10/0.40 USD per million tokens); a
`generativelanguage.googleapis.com` call, and a mocked Gemini response, keep the Gemini API rates.
The offline pricers apply the same rule to the captured request's host (socket address, else `Host`
header): the optimisation report (`LlmOptimisationReportBuilder` sets `Call.vertexAi`, which is not
serialised, and `OptimisationSignals` compares Vertex AI rates via `vertexAiBlendedPerMillion` and
`cheapestVertexAiModel`), MCP `verify_cost_budget`, and the dashboard (`llmTraffic.ts` marks a
`GeminiParsed` as `vertexAi`, and `llmPricing.ts` mirrors `VERTEX_GEMINI_PRICING`). The report and
`verify_cost_budget` read a native Gemini call's model from its `/models/{model}:` path when the
body names none. A `proxyPassMappings` call is logged with the request MockServer received, whose
host is MockServer's own, so the report and the dashboard cost it at the Gemini API rates;
`verify_cost_budget` and `verify_agent_run` also read a Vertex AI project and location from the path
(`LlmProviderSniffer.isVertexAiEndpoint`), so they price it at Vertex AI's. An `httpForward`
call is not: `HttpForwardActionHandler` sets the logged request's `Host` header to the forward's
target, so it is priced by the host it was sent to, unless a REQUEST-phase breakpoint modified the
request: the forward then rewrites the modified copy, and the logged request keeps the `Host` header
MockServer received. The dashboard's `detectByHost` (`llmTraffic.ts`)
applies the sniffer's Vertex AI rules to the `Host` header: the OpenAI-compatible endpoints to the
OpenAI Chat Completions and Responses parsers, `/publishers/anthropic/` to the Anthropic parser,
`/publishers/mistralai/` and `/publishers/ai21/` to the Chat Completions parser (an AI21 call is named
by the model in its path), anything else to the Gemini parser. `llmPricing.ts` prices a
`<publisher>/<model>` id on an OpenAI-shaped call from the same Vertex AI tables as
`LlmPricing.vertexPublisherPricing`; the dashboard has no Mistral table, so a Mistral call shows its
tokens but no cost, as one to `api.mistral.ai` does.

**Bedrock model ids.** A Bedrock request names its model in the path and a Converse response has
none, so the model is read from `/model/{modelId}/...` (URL-decoded). A foundation-model or
inference-profile ARN is reduced to the id after its last `/`, and a cross-Region inference profile
id (`us.anthropic.claude-...`, `global.`, `eu.` and so on: an id with two dots before its version) to
the foundation model id, which `LlmPricing` prices. An application inference profile or provisioned
model ARN names no model, so it is kept as given and is not priced.

**Gateways.** On a host that is not a known provider, the configured `llmProvider` applies only to a
path that looks like an LLM endpoint; that check includes Gemini's `:streamGenerateContent` and the
four Bedrock Runtime invocation paths, so a Gemini or Bedrock gateway or private endpoint is counted.

**Limits.**

- The budget is checked before a forward is sent and a streamed call is added when its stream ends,
  so calls already in flight when the budget is reached still complete.
- A scanner or parse failure is swallowed in the accounting path: `StreamingBody` drops an observer
  that throws, and the relayed bytes are never changed.

## Drift detection

`detect_llm_drift` (MCP) closes the loop on stale cassettes: it replays a recorded cassette's exchanges against the **live** provider and reports structural drift in the responses. Built from two pieces in `org.mockserver.llm.drift`:

- `StructuralShapeDiff` — pure: walks two JSON documents into path→type shape maps and reports added / removed / type-changed paths (values ignored; arrays use a representative-first-element model). Reusable.
- `DriftDetector` — for each recorded exchange, decodes the recorded request via the `ProviderCodec`, builds a fresh live request via the runtime-LLM `LlmClient` (Phase 2 SPI), sends it through an injected `LlmTransport`, and diffs the live response shape against the recorded one. **Fails closed** per exchange: a missing client/codec, network error, non-2xx, or non-JSON body is reported as `COULD_NOT_CHECK`, never as drift, and never thrown.

The MCP tool resolves a backend via `LlmBackendResolver` and is **disabled** (returns `{disabled:true}`) when none is configured. `detect_llm_drift` is a READ tool, so a read-only principal can call it, and the caller picks `provider`. The held key therefore only ever goes to the resolved backend's own provider and base URL: when `provider` is not `backend.provider()` the tool returns an error before any network call, and `DriftDetector.detect` independently reports every exchange `COULD_NOT_CHECK` without sending. Before this, another provider's client sent the key to that provider's default host when no `llmBaseUrl` was set (for example an `OPENAI` cassette sent an Anthropic key to `api.openai.com`). `AzureOpenAiLlmClient` likewise has no default host: with no `baseUrl` it throws instead of sending the `api-key` to a placeholder resource name, and callers treat that fail-closed. When configured, it builds a transient `NettyHttpClient`-backed transport for the live calls. Because it needs real API keys/tokens and is inherently non-deterministic against a live API, it belongs in an opt-in/scheduled CI lane (see `docs/infrastructure/ci-cd.md`), never the per-commit build. No dashboard control — it is an operational/CI tool.

## AI-Powered Stub Generation

`PUT /mockserver/generateExpectation` infers a plausible MockServer expectation from an unmatched HTTP request, optionally calling a configured LLM backend for intelligent generation.

### Request format

```json
{
  "request": { "method": "GET", "path": "/api/users/42" },
  "preview": true,
  "limit": 1
}
```

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `request` | object | *required* | The unmatched `HttpRequest` to generate a stub for |
| `preview` | boolean | `true` | When `true`, returns the suggestion without registering it; `false` registers immediately |
| `limit` | integer | `1` | Number of suggestions to return (1-5) |

### Response format

```json
{
  "suggestions": [ { "httpRequest": { ... }, "httpResponse": { ... } } ],
  "confidence": 0.75,
  "preview": true,
  "explanation": "Generated from request pattern (no LLM backend configured)"
}
```

### Behaviour

1. **LLM-powered** (when a runtime LLM backend is configured via `LlmBackendResolver`): `StubGenerationPromptBuilder` builds a prompt containing the unmatched request details and up to 10 existing expectations as context. The prompt is sent via `LlmCompletionService` and the response is parsed as expectation JSON. If the LLM response is unparseable, falls back to template generation. **Credentials are always redacted from the prompt before it leaves the process** (independent of `redactSecretsInLog`, on copies so the served request is unchanged): sensitive headers, credential-like JSON fields at any depth, JWTs, `key=value` credentials in non-JSON bodies and URL userinfo — see [LLM security audit → Outbound prompt redaction](llm-security-audit.md#outbound-prompt-redaction--generateexpectation-and-drift-2026-09-28) and `llm/LlmPromptRedactor`.

2. **Template fallback** (no LLM backend): generates a simple expectation matching the request's method and path with an appropriate status code (200 for GET, 201 for POST, 204 for DELETE) and a `{"status":"ok"}` body. Confidence is reported as `0.5`.

### Wiring

- `HttpState` holds an optional `LlmCompletionService` + `LlmBackend` pair, set by `LifeCycle.installLlmCompletionServiceIfAvailable()` at boot when a backend resolves via `LlmBackendResolver`.
- The handler uses `RequestMatchers.retrieveActiveExpectations(null)` to obtain context expectations.
- When `preview=false`, generated expectations are registered via `RequestMatchers.add(expectation, Cause.API)`.

### Source files

| File | Purpose |
|------|---------|
| `llm/StubGenerationPromptBuilder.java` | Builds the LLM prompt from the unmatched request + existing expectations context |
| `llm/LlmPromptRedactor.java` | Redacts credentials (headers, JSON fields, JWTs, URL userinfo, non-JSON `key=value`) from outbound LLM prompts (`generateExpectation` + drift) |
| `llm/StubGenerationResult.java` | Result DTO with suggestions, confidence, explanation, raw LLM response |
| `mock/HttpState.handleGenerateExpectation()` | Control-plane handler for `PUT /mockserver/generateExpectation` |
| `mock/HttpState.generateSimpleStub()` | Template-based fallback when no LLM is available |

## MCP server conformance testing

`run_mcp_contract_test` (MCP) verifies that a target **MCP (Model Context Protocol) server** correctly implements the protocol over Streamable HTTP. It is deterministic and involves no LLM — it checks the *protocol*, not any tool's semantics.

- `org.mockserver.netty.mcp.McpContractTest` — the orchestrator. Pure, with an injected `JsonRpcExchange` transport (a `(message, sessionId) → ExchangeResult` function), so the whole check sequence is unit-testable without a network (`McpContractTestTest` drives it with stub servers). Runs an ordered suite of checks, each producing a `CheckResult` (name, passed, statusCode, detail, validationErrors), aggregated into a `Report` (checks + negotiated `protocolVersion` + `serverInfo`):
  1. **initialize** — POSTs `initialize`, validates the JSON-RPC 2.0 envelope and that `result` carries `protocolVersion`, a `capabilities` object, and `serverInfo.name`; captures the `Mcp-Session-Id`. A transport error here short-circuits (only this check is reported).
  2. **notifications/initialized** — sends the notification (no `id`) with the session; expects HTTP 200/202/204 and no JSON-RPC error.
  3. **ping** — expects a JSON-RPC `result`.
  4. **tools/list** — expects `result.tools` to be an array where every tool has a `name` and an object `inputSchema` (`type: object`).
  5. **rejects unknown method** — sends a bogus method; expects a JSON-RPC `error` with code `-32601` (Method not found).
  6. **tools/call** (optional) — only when the caller passes `toolName`, since a real call may have side effects; a shape check on `result.content[]` + the `isError` boolean.
- The `McpToolRegistry` handler validates `targetUrl` (absolute http/https with a host), builds the `JsonRpcExchange` over the existing `sendHttpRequest` (`HttpURLConnection`, 10 s timeout), extracts the session header case-insensitively, and parses the JSON-RPC body — handling both `application/json` and `text/event-stream` (SSE `data:` framing) responses.

The check sequence is self-consistent with MockServer's own `McpStreamableHttpHandler` (which returns `-32601` for unknown methods and `202 ACCEPTED` for the initialized notification), so pointing the tool at MockServer's own `/mockserver/mcp` endpoint passes. No dashboard control — it is an agent/CI-invoked developer tool, like `run_contract_test`.

## VCR (record / replay)

LLM/MCP traffic forwarded through MockServer can be snapshotted to committable fixture files and replayed deterministically:

- **Record** — `record_llm_fixtures` (MCP) converts recorded request/response pairs (including SSE) into expectations via `SseAwareExpectationConverter`, then `FixtureRedactor` masks sensitive **headers** and — when `redactBodyFields` / `mockserver.fixtureBodyRedactFields` is set — named **JSON body fields** (recursively, value → `***REDACTED***`), including in the data of each event of a converted `httpSseResponse`. A truncated stream is saved as a static body, unless `recordTruncatedStreamTiming` kept its chunk timing and it is `text/event-stream`: it is then saved as an `httpSseResponse` of the events that ended before the cut, with their timing and an `x-mockserver-fixture-warning` header. Each event replays when the recorded chunk that completed it arrived (`x-mockserver-chunk-sizes-bytes`; a recording without it takes each block to be one chunk), and the time of a dropped comment or blank block falls into the next event, the first event waits the recorded `x-mockserver-first-chunk-delay-ms`, and `keepSseComments: true` keeps comments as comment-only events. A complete stream gets a `closeDelay`, so the replay ends when the recorded stream did. The log-only `x-mockserver-*` recording headers, `x-mockserver-response-time-ms` included, are removed from every fixture.
- **Replay** — `load_expectations_from_file` (MCP) loads the fixture as active expectations. Two replay aids: **strict mode** (`strict` param or `mockserver.llmVcrStrict`) registers a lowest-priority (`Integer.MIN_VALUE`) catch-all per cassette path returning HTTP 599 so an unmatched request fails loudly; **replay normalisation** (`normalizeRequestBodyFields`) drops volatile JSON fields from each recorded request body and rewrites the matcher to `JsonBody` with `MatchType.ONLY_MATCHING_FIELDS`, so per-run values do not block the match.

Both tools **auto-register the fixture in `CassetteRegistry`** at the point the file is written/loaded (keyed by file path, with the written/loaded expectation count and an `origin` of `recorded` or `loaded` respectively), so the cassette appears under `GET /mockserver/cassettes` — and therefore in the dashboard's Cassettes tab — without a separate `PUT /mockserver/cassettes` call. Re-recording or re-loading the same path updates the existing entry in place rather than duplicating it.

These are operational settings (config + MCP, for CI/automation), not dashboard controls.

## Configuration

| Property | Default | Range | Description |
|----------|---------|-------|-------------|
| `mockserver.maxLlmConversationBodySize` | `1048576` (1 MiB) | 16384 - 67108864 (clamped when read, instance values included) | Maximum request body size the conversation matcher, and the response action's prompt-token counting, will decode |
| `mockserver.fixtureBodyRedactFields` | _(unset)_ | — | Comma-separated JSON field names redacted from recorded fixture bodies |
| `mockserver.llmVcrStrict` | `false` | — | Strict VCR mode: unmatched requests on a cassette path return HTTP 599 |
| `mockserver.llmProvider` | _(unset)_ | — | Default runtime-LLM backend provider (enables runtime-LLM features) |
| `mockserver.llmApiKey` | _(unset)_ | — | API key for the default backend (secret; redacted in logs) |
| `mockserver.llmModel` | _(provider default)_ | — | Model for the default backend |
| `mockserver.llmBaseUrl` | _(provider default)_ | — | Base URL override for the default backend; a `PUT /mockserver/configuration` that changes it (or `llmProvider` with no base URL) without `llmApiKey` clears the held key (see [configuration-reference.md](configuration-reference.md#capacity-properties-fixed-at-startup)) |
| `mockserver.llmBackendsConfig` | _(unset)_ | — | Path to JSON file of named backends |
| `mockserver.llmRequestTimeoutMillis` | `30000` | — | Per-request timeout for outbound runtime-LLM calls |
| `mockserver.llmSemanticMatchingEnabled` | `false` | — | Opt-in: activate the exploratory `semanticMatch` predicate (needs a backend; never for assertions) |
| `mockserver.llmInferUsageEnabled` | `false` | — | Opt-in: fill **approximate** `prompt_tokens`/`completion_tokens` (via `TokenCounter`) when a mocked completion omits `usage`. Off by default so responses are unchanged; never overwrites a declared `usage` |
| `mockserver.otelMetricsEnabled` | `false` | — | Export MockServer's metrics to an OTLP collector (alternative to Prometheus) |
| `mockserver.otelTracesEnabled` | `false` | — | Emit one explicit GenAI semantic-convention span per served LLM completion |
| `mockserver.otelEndpoint` | _(unset)_ | — | OTLP base endpoint shared by metrics and span export |
| `mockserver.otelMetricsExportIntervalSeconds` | `60` | ≥1 | How often metrics are pushed to the OTLP collector |
| `mockserver.llmMetricsEnabled` | `false` | — | Enable LLM token/cost Prometheus counters (requires `metricsEnabled`); activates forward-path response parsing even without OTLP tracing |
| `mockserver.llmCostBudgetUsd` | `-1.0` (disabled) | — | Cumulative LLM cost budget in USD; checked before every LLM forward (matched FORWARD, breakpoint-continuation, unmatched proxy, `proxyPassMappings`). When exceeded, LLM forwards return 429. A streamed call counts when its stream ends, and only if the stream reports usage (see [Proxied LLM usage and cost](#proxied-llm-usage-and-cost)). Negative = disabled. Resets on server reset. Trip surfaces via `mock_server_llm_cost_budget_tripped` counter, WARN log, and the dashboard Circuit Breakers section |

## LLM failover scenarios

`LlmFailoverBuilder` (`org.mockserver.client`) produces an ordered array of expectations that simulate a provider returning failures for the first N attempts, then succeeding on subsequent attempts. This is the deterministic way to test retry/failover logic (LiteLLM, Envoy AI Gateway, SDK retries) against MockServer.

The mechanism relies on expectation registration order and `Times` exhaustion: failure expectations with `Times.exactly(n)` are registered before the success expectation with `Times.unlimited()`. MockServer matches expectations in priority-then-insertion order (`SortableExpectationId`), so the first N requests match and consume the failure expectations, then fall through to the unlimited success expectation.

```java
// Java builder
llmFailover()
    .withPath("/v1/chat/completions")
    .withProvider(Provider.OPENAI)
    .withModel("gpt-4o")
    .failWith(503)
    .failWith(503)
    .failWith(429)
    .thenRespondWith(completion().withText("The answer is 42."))
    .applyTo(mockServerClient);
```

Consecutive failures with the same status code and body are coalesced into a single expectation with `Times.exactly(count)` for efficiency. Custom error bodies can be provided per failure via `failWith(status, body)`.

| MCP Tool | Description |
|----------|-------------|
| `mock_llm_failover` | Creates a failover scenario: `failStatuses` array of HTTP status codes (one per failure attempt), then a success response with provider-correct encoding. Validates provider against `ProviderCodecRegistry`. |

## Related Documents

- [Security Audit](llm-security-audit.md) -- M5 security review including known codec limitations
- [Codec Golden-File Testing](llm-codec-fixtures.md) -- how to refresh provider fixtures
- [Request Processing](request-processing.md) -- action dispatch pipeline (LLM dispatch flow)
- [Domain Model](domain-model.md) -- model class hierarchy
- [Event System](event-system.md) -- event logging pipeline
- [AI & RPC Protocol Mocking](ai-protocol-mocking.md) -- SSE, MCP, A2A mocking

## Source References

Key source files under `mockserver/mockserver-core/src/main/java/org/mockserver/`:

| File | Role |
|------|------|
| `llm/ProviderCodecRegistry.java` | Codec registry singleton; all 9 providers registered at boot (7 chat + 2 rerank-only) |
| `llm/codec/AnthropicCodec.java` | Anthropic Messages API encoder/decoder |
| `llm/codec/OpenAiChatCompletionsCodec.java` | OpenAI Chat Completions encoder/decoder |
| `llm/codec/OpenAiResponsesCodec.java` | OpenAI Responses API encoder/decoder |
| `llm/codec/GeminiCodec.java` | Gemini encoder/decoder |
| `llm/codec/BedrockCodec.java` | Bedrock codec: picks InvokeModel (delegates to Anthropic codec) or Converse per request (`isConverse`) |
| `llm/codec/BedrockConverseCodec.java` | Bedrock Converse / ConverseStream encoder and Converse request decoder (not registered on its own) |
| `llm/codec/BedrockEventStreamEncoder.java` | AWS event-stream binary framing encoder/decoder (`application/vnd.amazon.eventstream`) |
| `llm/codec/AzureOpenAiCodec.java` | Azure OpenAI wrapper (delegates to OpenAI codec) |
| `llm/codec/OllamaCodec.java` | Ollama encoder/decoder |
| `llm/codec/CohereCodec.java` | Cohere rerank-only codec (`/v2/rerank`, `/v1/rerank`) |
| `llm/codec/VoyageCodec.java` | Voyage AI rerank-only codec (`/v1/rerank`) |
| `llm/codec/EmbeddingVectors.java` | Shared deterministic/L2-normalised embedding-vector generation used by every embedding codec |
| `llm/codec/EmbeddingWire.java` | Embedding request parsing (per-provider input fields, requested dimensions) and vector formatting (base64 float32, Cohere int8/uint8/binary/ubinary, Titan binary) shared by the embedding codecs |
| `llm/codec/RerankScoring.java` | Shared rerank scoring (descending, capped to the expectation's `topN`, else the request's `top_n`/`top_k`) and request-field parsing used by the rerank codecs |
| `model/RerankResponse.java` | Rerank action config (`topN`, `deterministicFromInput`, `seed`) carried on `HttpLlmResponse` |
| `llm/StreamingPhysicsExpander.java` | Converts `Completion` + `StreamingPhysics` to `List<SseEvent>` |
| `llm/LlmCompletionGenerator.java` | Request-time probabilistic completion generation (`completion.generate`): sampled output length, exact-token filler, input-scaled TTFT, computed usage |
| `llm/IsolationSource.java` | Session isolation key extraction descriptor |
| `llm/LlmScenarioNames.java` | Scenario name generation with isolation encoding |
| `llm/ParsedConversation.java` | Decoded conversation model |
| `llm/ParsedMessage.java` | Single decoded message (role, text, tool name, tool call ID) |
| `client/LlmConversationBuilder.java` | Fluent builder producing per-turn `Expectation` arrays |
| `client/LlmFailoverBuilder.java` | Fluent builder producing failover/retry `Expectation` arrays (failures then success) |
| `client/TurnBuilder.java` | Per-turn predicate and response configuration |
| `matchers/LlmConversationMatcher.java` | Evaluates `ConversationPredicates` against decoded requests |
| `llm/PromptNormalizer.java` | Deterministic prompt normalisation (whitespace/case/JSON-key-sort/volatile-field drop) |
| `model/HttpLlmResponse.java` | Action type holding provider, model, completion, predicates |
| `model/ConversationPredicates.java` | Serialisable predicate set stored on `HttpLlmResponse` |
| `model/NormalizationOptions.java` | Serialisable normalisation modifier carried on `ConversationPredicates` |
| `llm/client/LlmClient.java` + `AbstractLlmClient.java` | Runtime-LLM client SPI (build request / parse response), pure |
| `llm/client/LlmClientRegistry.java` | Singleton registry of runtime-LLM clients keyed by `Provider` |
| `llm/client/{Ollama,OpenAi,OpenAiResponses,AzureOpenAi,Anthropic,Gemini,Bedrock}LlmClient.java` | Per-provider runtime clients |
| `llm/client/LlmProviderSniffer.java` | Maps forwarded request host/path to LLM Provider for forward-path GenAI observability (path-gated fallback) |
| `llm/client/LlmStreamUsageScanner.java` | Reads token usage from a proxied LLM response as it is relayed (SSE, NDJSON, JSON array, AWS event stream), holding at most 8 KiB of any one value |
| `llm/client/LlmBackend.java` | Immutable backend config record (apiKey redacted) |
| `llm/client/LlmBackendResolver.java` | Three-layer backend resolution (env / properties / named JSON) |
| `llm/client/LlmCompletionService.java` | Orchestrator: off-unless-configured, fail-closed, cached |
| `llm/client/LlmTransport.java` + `NettyHttpClientLlmTransport.java` | Transport seam over `NettyHttpClient` |
| `llm/ProviderDetector.java` | Heuristic provider detection from request path; mirrors UI-side detection; powers `AUTO` provider for MCP tools |
| `llm/analysis/AgentRunAnalyzer.java` | Deterministic read-only agent-run inspection (tool-call counts, run summary, call graph) |
| `llm/semantic/SemanticPromptMatcher.java` + `SemanticMatching.java` | Opt-in LLM-judge fuzzy match + its off-by-default static gate |
| `llm/adversarial/AdversarialResponseLibrary.java` | Curated adversarial-response payloads for agent-resilience testing |
| `model/LlmChaosProfile.java` | Fault/chaos profile carried on `HttpLlmResponse` |
| `llm/LlmErrorBodies.java` | Pure helper mapping a `Provider` + error kind to the provider-correct chaos/quota error JSON body |
| `llm/TokenCounter.java` | Pure, deterministic **approximate** token-count estimator (char/word heuristic; not a real tokenizer); backs opt-in usage inference |
| `mock/action/http/HttpLlmResponseActionHandler.java` | Encodes LLM responses and applies chaos (error / truncation / malformed SSE) |
| `fixture/FixtureRedactor.java` | Masks sensitive headers and (optional) JSON body fields when recording fixtures |
| `llm/drift/StructuralShapeDiff.java` | Pure JSON shape diff (added/removed/type-changed paths) |
| `llm/drift/DriftDetector.java` + `DriftReport.java` | Replays a cassette against the live provider and reports structural drift, fail-closed |
| `llm/StubGenerationPromptBuilder.java` | Builds the LLM prompt for AI stub generation from unmatched requests |
| `llm/StubGenerationResult.java` | Result DTO for stub generation (suggestions, confidence, explanation) |
| `metrics/OtelMetricsExporter.java` | Optional OTLP metrics export bridging the Prometheus gauges (off by default) |
| `telemetry/GenAiSpanExporter.java` + `GenAiSpans.java` + `OtelEndpoints.java` | Optional explicit GenAI span export per served completion (off by default) |
| `llm/analysis/LlmOptimisationReport.java` | Structured JSON bundle — nested `Session`, `Totals`, `Call`, `ToolCall`, `Signal`, `Redaction` POJOs; schema version 1 |
| `llm/analysis/LlmOptimisationReportBuilder.java` | Builds the report from `FORWARDED_REQUEST` log entries via `ProviderCodecRegistry` + `LlmProviderSniffer` + `LlmPricing` + `FixtureRedactor` |
| `llm/analysis/OptimisationSignals.java` | Six deterministic signal detectors (see below); pure — no network, no LLM |
| `llm/analysis/LlmOptimisationBriefRenderer.java` | Renders an `LlmOptimisationReport` to a pre-framed Markdown brief |
| `llm/analysis/LlmOptimisationCsvRenderer.java` | Renders an `LlmOptimisationReport` to CSV (per-call rows + totals/verdict summary, RFC-4180 escaped) |
| `llm/analysis/LlmDatasetExporter.java` | Exports captured sessions as eval / fine-tune / promptfoo datasets (OpenAI-evals JSONL, chat fine-tune JSONL, promptfoo test-suite JSON); redacts via `FixtureRedactor` + credential masking |
| `llm/analysis/AgentRunDiff.java` | Prompt-level diff of two recorded runs — normalises via `PromptNormalizer`, LCS message alignment, tool-call add/remove, token/cost delta |
| `llm/analysis/LlmOptimisationReportService.java` | Façade: `build(pairs, filter)` + `renderBrief(result)` + `renderCsv(result)` + `renderDataset(result, format)` — used by both the REST handler and the MCP tool; also pushes the verdict snapshot to `Metrics` for the optimisation gauges |

## LLM Optimisation Export

MockServer can turn any captured LLM session into a structured **optimisation report** — either a copy-paste Markdown brief (pre-framed so a user can paste it into any LLM for cost-reduction advice) or a JSON bundle for programmatic use. The feature is export-only: MockServer never calls an LLM; every number is deterministic.

### Data flow

```mermaid
flowchart LR
    LOG["FORWARDED_REQUEST\nlog entries"] --> SVC["LlmOptimisationReportService\n.build(pairs, filter)"]
    SVC --> SNIFF["LlmProviderSniffer\n(detect provider)"]
    SVC --> CODEC["ProviderCodecRegistry\n.decode() → ParsedConversation"]
    SVC --> PRICE["LlmPricing\n(estimate USD cost)"]
    SVC --> REDACT["FixtureRedactor\n(strip secrets)"]
    SVC --> BUILD["LlmOptimisationReportBuilder\n(assemble report)"]
    BUILD --> SIG["OptimisationSignals\n(detect 9 signal types)"]
    BUILD --> RPT["LlmOptimisationReport\n(JSON bundle)"]
    RPT -->|"format=markdown"| RENDER["LlmOptimisationBriefRenderer\n(Markdown brief)"]
```

Only LLM traffic (where the sniffer recognises a provider) is included; non-LLM forwarded traffic is ignored.

### Per-call upstream latency

The per-call `latencyMs` is the measured upstream round-trip time. It is carried from the forward path to the report via an internal `x-mockserver-response-time-ms` header attached **only to the logged `FORWARDED_REQUEST` response clone** (never the response written to the real client) — the same convention as `x-mockserver-streamed` / `x-mockserver-chunk-delays-ms`. `HttpActionHandler` defines the constant (`HttpActionHandler.RESPONSE_TIME_HEADER`) and sets the header on every forward path's logged clone:

- **Non-streaming** — the value prefers the precise `Timing.getTotalTimeInMillis()` measured by `NettyHttpClient` (matching `recordForwardMetrics`), falling back to the wall-clock delta. This matters for the matched-`FORWARD` path, where `scheduler.submit(responseFuture, …)` only runs after the future has completed, so a naive nanos delta would read ~0.
- **Streaming** — the full-stream duration is computed from the captured forward-start nanos at stream completion (the upstream `Timing` only covers the response head).

`LlmOptimisationReportService` reads the header off the recorded response and passes it as `CapturedExchange.latencyMs`; the builder applies it when non-null and `>= 0` and aggregates `totals.totalLatencyMs`. A malformed/absent header degrades gracefully to a `0` latency for that call. The matched-`FORWARD` two-arg `writeForwardActionResponse(HttpResponse, …)` overload (pre-resolved responses, e.g. object-callback) has no upstream timing and leaves latency unset.

### Endpoint and MCP tool

**REST** — `GET /mockserver/llm/optimisationReport` (mockserver-netty control-plane, handled by `HttpRequestHandler.handleOptimisationReport`):

| Query parameter | Values | Default |
|-----------------|--------|---------|
| `format` | `json` \| `markdown` \| `csv` \| `openai-evals` \| `fine-tune` \| `promptfoo` | `json` |
| `session` | grouping key | all captured LLM traffic |
| `host` | upstream hostname | all hosts |
| `provider` | `OPENAI` \| `ANTHROPIC` \| `GEMINI` \| `BEDROCK` \| `AZURE_OPENAI` \| `OLLAMA` | all providers |

An unrecognised `format` returns `400` with `format must be one of: json, markdown, csv, openai-evals, fine-tune, promptfoo`. The `csv` format is served as `text/csv; charset=utf-8`; the JSONL dataset formats (`openai-evals`, `fine-tune`) as `application/x-ndjson; charset=utf-8`; and `promptfoo` as `application/json; charset=utf-8`.

CORS is enabled on this endpoint so the dashboard UI can call it even when the dashboard and control plane are on different origins.

**MCP tool** — `export_optimisation_report` (registered in `McpToolRegistry.registerExportOptimisationReport`), same parameters as the REST endpoint (`format` accepts `markdown` (default), `json`, `csv`, or the three dataset formats). Returns the brief text (`brief`), JSON bundle (`report`), CSV text (`csv`), or dataset text (`dataset`) as a tool result.

### Dataset export (eval / fine-tune / promptfoo)

`format=openai-evals|fine-tune|promptfoo` turns the captured sessions into datasets that eval / fine-tune tooling consumes, served by `LlmDatasetExporter` via `LlmOptimisationReportService.renderDataset(result, format)` (reusing the same `Result.getIncludedExchanges()` the report is built from). For each captured exchange the exporter decodes the **prompt messages** from the request (via the provider `ProviderCodec`) and the **assistant / ideal turn** from the response (via the provider `LlmClient.parseCompletionResponse`). Non-LLM exchanges and requests that decode to no messages are skipped (mirroring the report's inclusion rule).

| Format | Wire values | Shape |
|--------|-------------|-------|
| OpenAI-evals | `openai-evals`, `evals` | JSONL, one sample per line: `{"input":[{role,content}…],"ideal":"<assistant response>"}` |
| Chat fine-tune | `fine-tune`, `finetune` | JSONL, one conversation per line: `{"messages":[…prompt…,{"role":"assistant","content":…}]}` (assistant `tool_calls` included when present) |
| promptfoo | `promptfoo` | single JSON document `{"tests":[{"description":…,"vars":{"messages":[…]},"assert":[{"type":"equals","value":"<ideal>"}]}]}` |

**Redaction (on by default).** Every export runs each request and response through `FixtureRedactor` before emission (default sensitive headers / query params plus any configured `mockserver.fixtureBodyRedactFields`), and additionally masks credential shapes (OpenAI `sk-…`, AWS `AKIA…`, bearer, GitHub tokens) in free-text message content via `LlmOptimisationBriefRenderer.maskSecrets` — so a key a user pasted into a prompt never reaches the dataset. An empty capture yields an empty JSONL document (or `{"tests":[]}` for promptfoo). The dataset shapes are additive convenience exports, not frozen wire contracts.

### Agent-run diff

`PUT /mockserver/llm/diffRuns` (handled by `HttpRequestHandler.handleDiffRuns`, MCP tool `diff_agent_runs`) diffs two recorded agent runs at the prompt level. Each side is selected by the same `session`/`host`/`provider` filter the report uses; the endpoint builds an `LlmOptimisationReportService.Result` per side (reusing the report plumbing for provider detection + token/cost totals), then `AgentRunDiff` reconstructs each run's canonical conversation (`AgentRunAnalyzer.canonicalConversation`), normalises every message through `PromptNormalizer`, and aligns the two message sequences with a longest-common-subsequence diff (an adjacent REMOVED+ADDED of the same role is coalesced into a single `CHANGED`).

Request body:

```json
{
  "before": {"session": "host:api.openai.com", "provider": "OPENAI"},
  "after":  {"session": "host:api.openai.com", "provider": "OPENAI"},
  "normalization": { "collapseWhitespace": true, "sortJsonKeys": true }
}
```

Response: `{"promptChanged", "messageCountBefore/After", "messageDiffs":[{changeType, role, beforeText, afterText}], "toolCallsAdded", "toolCallsRemoved", "tokenDelta":{input/output tokens + cost before/after/delta}}`. `tokenDelta` is present only when both sides carry usage totals. The diff is deterministic and read-only — no LLM is called — and message text is masked for credential shapes. Prompt normalisation means cosmetic churn (whitespace, JSON key order, volatile ids/timestamps) is not reported as a change. The endpoint sits behind `controlPlaneRequestAuthenticated` like the other admin endpoints; no new configuration property is introduced.

### CSV format

`format=csv` is served by `LlmOptimisationCsvRenderer` (mirroring the structure of `LlmOptimisationBriefRenderer`). It is intended for spreadsheets and data pipelines: deterministic ordering, RFC-4180 escaping (a field containing a comma, double quote, CR, or LF is wrapped in double quotes with embedded quotes doubled). The output has two sections separated by a blank line:

1. **Per-call rows** — header `index,provider,model,input_tokens,output_tokens,cached_input_tokens,reasoning_tokens,estimated_cost_usd,cost_is_estimated,latency_ms,tool_calls,finish_reason`, one row per captured `Call`.
2. **Totals/verdict summary** — header `section,metric,value`, carrying the aggregate `Totals` (`call_count`, token totals, `estimated_cost_usd`, `total_latency_ms`, `tool_call_count`, `cache_hit_ratio`, `one_shot_rate`, `retry_call_count`) and the headline `Verdict` (`grade`, `total_estimated_saving_usd`, `total_wasted_input_tokens`, `saving_fraction_of_spend`, severity counts).

An empty report renders the per-call header row with no data rows, followed by the totals section with zeros — always a valid, header-bearing CSV. The CSV is additive to (not a substitute for) the JSON bundle, so unlike the JSON shape it is not a frozen wire contract.

### Optimisation verdict Prometheus gauges

Three single global Prometheus gauges expose the latest report's headline verdict/totals — `mock_server_llm_estimated_waste_usd` (from `verdict.totalEstimatedSavingUsd`), `mock_server_llm_cache_hit_ratio` (from `totals.cacheHitRatio`), and `mock_server_llm_one_shot_rate` (from `totals.oneShotRate`). They read a cached snapshot that `LlmOptimisationReportService.build(...)` pushes on every build, so they reflect the most-recently-built report (0 until one is built, and after a reset). See [metrics.md → LLM Optimisation Verdict Gauges](metrics.md#llm-optimisation-verdict-gauges) for the source-of-truth rationale and OTLP mirroring.

**Dashboard** — the LLM Optimise screen (`OptimiseView.tsx`, the **LLM Optimise** nav tab, positioned immediately after **Chaos**) fetches `format=json` for display and `format=markdown` for the "Copy optimisation brief" and "Download bundle" buttons.

### In-product verdict

`LlmOptimisationReport.Verdict` is always present on the report (an empty session yields grade `A`, zeros, and the rationale `"No optimisation opportunities detected."`). It is computed by `LlmOptimisationReportBuilder.buildVerdict` using per-call MAX attribution — the approach that ensures overlapping signals can never inflate the headline above actual spend.

**Attribution algorithm.** For each signal with `k` affected calls, divide its `estimatedSavingUsd` and `estimatedWastedInputTokens` by `k` to get per-call shares. For each call index `i`, take the **maximum** across all signals (not a sum) so the same wasted tokens cannot be counted twice. Sum those per-call maxima, then apply a final clamp: `totalEstimatedSavingUsd ≤ totals.estimatedCostUsd`.

**Grade thresholds.** `score = 100 × (1 − savingFraction)`, where `savingFraction = totalEstimatedSavingUsd / totals.estimatedCostUsd` (falls back to a token-wasted fraction when cost is zero):

| Score | Grade |
|-------|-------|
| ≥ 90 | A |
| ≥ 75 | B |
| ≥ 60 | C |
| ≥ 45 | D |
| < 45 | F |

**Severity floor:** if `highCount > 0` and the score would otherwise yield `A`, the grade is promoted to `B`.

**Rationale string** (templated, deterministic): no signals → `"No optimisation opportunities detected."`; otherwise → `"Grade C — an estimated 18% of spend ($1.42) is recoverable across 3 findings (1 high, 2 medium)."` Zero-count severities are omitted.

| Verdict field | Type | Notes |
|---|---|---|
| `grade` | String | `"A"` … `"F"` |
| `rationale` | String | Templated one-liner |
| `totalEstimatedSavingUsd` | double | Clamped ≤ `totals.estimatedCostUsd` |
| `totalWastedInputTokens` | long | Sum of per-call MAX wasted input tokens |
| `savingFractionOfSpend` | double | 0..1 |
| `costIsEstimated` | boolean | Mirrors `totals.costIsEstimated` |
| `highCount` / `mediumCount` / `lowCount` | int | Signal counts by severity |

The **dashboard** renders the verdict as a banner above the hero cards (`data-testid="optimise-verdict"`): the grade letter is colour-coded (A/B = success, C = warning, D/F = error), the headline shows `"Est. $X recoverable (Y% of spend)"`, and the rationale appears beneath it. The **"Copy verdict"** button next to "Copy optimisation brief" builds a compact plain-text verdict client-side from the already-loaded JSON (no additional fetch).

The **Markdown brief** opens with a `## Verdict` section (grade, rationale, recoverable estimate, cache-hit %, one-shot %) before the run summary.

### Session KPIs

Three new KPIs are added to `Totals` and reflected in the run summary and hero cards:

| KPI field | Formula | Dashboard label |
|---|---|---|
| `cacheHitRatio` | `inputTokens > 0 ? cachedInputTokens / inputTokens : 0` | Cache hit |
| `oneShotRate` | `callCount > 0 ? 1 − retryCallCount / callCount : 1.0` | One-shot |
| `retryCallCount` | Windowed retry count (window = 3): call `i` is a retry if it matches any of the prior 3 calls on path, model, messageCount, systemPromptFingerprint, and inputTokens. | — (used to derive `oneShotRate`) |

### Optimisation signals

`OptimisationSignals.detect(calls, providers, cachedInputTokens)` runs nine pure detectors. Results are sorted by **urgency descending** (urgency = `severityWeight × callShare`, where severityWeight is 1.0 / 0.6 / 0.3 for HIGH / MEDIUM / LOW, and callShare = affected calls / total calls); severity rank is the tie-breaker.

Each signal also carries a structured `Fix` object (all String fields, any nullable):

| `Fix` field | Content |
|---|---|
| `summary` | Imperative ≤6-word headline, e.g. `"Enable prompt caching"` |
| `action` | 1–2 sentence description of what to do |
| `configSnippet` | Copy-paste env / JSON snippet, or null |
| `exampleExpectation` | Example MockServer expectation JSON, or null |
| `docsUrl` | Absolute URL into the consumer docs, or null |

The legacy `recommendation` String on each signal is retained for back-compat. When `fix` is present the dashboard renders `fix.summary` (bold) + `fix.action` + copy-button for `configSnippet` / `exampleExpectation` + a docs link; when `fix` is null it falls back to `recommendation`.

| Signal id | Severity | Urgency | Trigger | Lever |
|-----------|----------|---------|---------|-------|
| `REPEATED_SYSTEM_PROMPT` | HIGH / MEDIUM | urgency-ranked | Same system-prompt fingerprint on ≥2 calls | Prompt caching / retrieval tool |
| `LARGE_STATIC_CONTEXT_RESENT` | HIGH | urgency-ranked | Context block ≥2,000 tokens resent on ≥2 calls | Prompt caching / retrieval tool |
| `DETERMINISTIC_TOOL_CALL` | MEDIUM | urgency-ranked | Same tool name + args fingerprint on ≥2 calls | Direct HTTP/MCP endpoint |
| `OVERSIZED_TOOL_RESULT` | MEDIUM | urgency-ranked | Tool result ≥1,000 tokens | Trim/summarise output |
| `OUTPUT_TOKEN_BLOAT` | LOW | urgency-ranked | Output ≥1,500 tokens or ≥3× session median | `max_tokens` / `response_format` |
| `DUPLICATE_CONSECUTIVE_CALL` | MEDIUM | urgency-ranked | Near-identical consecutive request shape | De-duplicate / cache / retry guard |
| `LOW_CACHE_HIT_RATE` | HIGH / MEDIUM | urgency-ranked | `cacheHitRatio < 0.5` AND a repeated cacheable system-prompt fingerprint exists AND `notYetCached > 0`. HIGH when notYetCached ≥ 2,000 tokens AND ratio < 0.2, else MEDIUM. `fix` is provider-aware: Anthropic gets a `cache_control` snippet; OpenAI/Gemini get prefix-caching advice. | Enable prompt caching |
| `MODEL_OVERSPEND` | LOW | urgency-ranked | ≥2 trivial calls (output < 256 tokens, no tool calls, no reasoning tokens) on a model whose blended rate is > 30% above the provider's cheapest model. `estimatedSavingUsd = affectedCost × savingFraction`; `estimatedWastedInputTokens = null`. | Switch to a smaller model |
| `UNUSED_TOOL_SCHEMA` | MEDIUM / LOW | urgency-ranked | Tools defined in the `tools` array but never invoked across the session, resent on ≥2 calls with `definedToolTokens > 0`. MEDIUM when total wasted tokens ≥ 1,000. Per-call waste = `definedToolTokens × unusedInCall / definedCount`. | Remove unused tools from `tools` |

Each signal carries `estimatedWastedInputTokens` (nullable) and `estimatedSavingUsd` (nullable, scaled from per-call cost via `LlmPricing`). Additionally, each signal carries `urgency` (double, 0..1) used for sorting.

#### `Call` additions for `UNUSED_TOOL_SCHEMA`

`buildCall` captures the tool names and schema size from the request body:

| `Call` field | Type | Source |
|---|---|---|
| `definedToolNames` | `List<String>` | Tool/function names from the request `tools` array (OpenAI: `function.name`; Anthropic/Gemini: `name`). Best-effort; empty on parse failure. |
| `definedToolTokens` | long | `charsToTokens(serialized tools node length)` (`~4 chars/token`). 0 when `tools` is absent. |

#### Anthropic top-level `system` field

The Anthropic provider codec (`AnthropicCodec`) maps the top-level `system` field in request bodies — both the simple `"system": "text"` string form and the `"system": [{"type":"text","text":"...","cache_control":{...}}]` blocks array form — to a leading `SYSTEM` message in the decoded conversation. This ensures `REPEATED_SYSTEM_PROMPT` and `LOW_CACHE_HIT_RATE` fire correctly on Anthropic traffic (including Bedrock). `cachedInputTokens` is populated from `usage.cache_read_input_tokens` in the Anthropic response by `AnthropicLlmClient`.

### Session grouping

Sessions group by isolation key (when LLM conversation expectations with `IsolationSource` are active — isolation key encoded in the scenario name as `__llm_conv_<uuid>__iso=<type>:<key>`) or by upstream `Host` header otherwise. The `groupingBasis` field in the report (`ISOLATION_KEY` \| `PROXY_HOST`) records which was used.

**v1 deferral.** Proxied (forwarded) LLM traffic — the optimisation use case — carries no matched-expectation scenario, so the builder groups it by upstream host (`PROXY_HOST`); server-side isolation-key grouping is deferred. The `session` filter in `LlmOptimisationReportService` therefore accepts the composite `host:<host>` key or the bare host, and the dashboard `OptimiseView` picker offers host-grouped sessions only (plus "All captured LLM traffic") so a selection always resolves rather than silently returning an empty report.

### Redaction

`FixtureRedactor` strips `Authorization`, `x-api-key`, `api-key`, `Cookie`, `Set-Cookie`, and `Proxy-Authorization` headers. JSON body fields named in `mockserver.fixtureBodyRedactFields` are also redacted. The `redaction` object in the report lists what was stripped.

### Configuration

- `mockserver.llmOptimisationMaxCalls` (int, default 200) — caps report size; only the most recent N calls are included when the session is larger. Signal thresholds are v1 constants in `OptimisationSignals` (no config properties beyond this bound).
- `mockserver.fixtureBodyRedactFields` — shared with `record_llm_fixtures`; controls body-field redaction.

### Markdown brief structure (frozen order)

1. Framing preamble (verbatim instructions for the downstream LLM)
2. `## Verdict` — grade, rationale, `"Est. $X (Y% of spend) / Z tokens recoverable"`, cache-hit %, one-shot %
3. Run summary (providers, models, token totals, estimated cost, latency, tool-call count, cache-hit rate, one-shot rate)
4. Per-call table (`# | model | in tok | out tok | cost | latency | tools | finish`)
5. Detected opportunities (urgency-ranked, each as a `###` section with title, detail, affected call indices, estimated saving, recommendation, `Fix:` line, and optional fenced `config` / `json` block for snippet / example expectation and docs link)
6. Conversations and tool definitions appendix (redacted messages + tool schemas per call)
