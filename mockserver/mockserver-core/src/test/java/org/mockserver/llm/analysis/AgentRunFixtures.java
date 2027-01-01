package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.llm.ProviderCodec;
import org.mockserver.llm.ProviderCodecRegistry;
import org.mockserver.llm.StreamingFormat;
import org.mockserver.llm.codec.BedrockEventStreamEncoder;
import org.mockserver.log.model.LogEntry;
import org.mockserver.model.Completion;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.SseEvent;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.ToolUse.toolUse;
import static org.mockserver.model.Usage.usage;

/**
 * Agent runs as each provider puts them on the wire: requests written in the provider's own request format, and
 * responses encoded by the provider's live codec (the same encoders the codec golden files pin), whole or streamed in
 * the framing the server uses for that provider.
 */
final class AgentRunFixtures {

    static final String RUN_HEADER = "x-eval-run";
    private static final ObjectMapper MAPPER = ObjectMapperFactory.createObjectMapper();

    enum Wire {
        OPENAI(Provider.OPENAI, "gpt-4o", "/v1/chat/completions"),
        AZURE_OPENAI(Provider.AZURE_OPENAI, "gpt-4o", "/openai/deployments/gpt-4o/chat/completions"),
        MISTRAL(Provider.MISTRAL, "mistral-large-latest", "/v1/chat/completions"),
        XAI(Provider.XAI, "grok-2", "/v1/chat/completions"),
        DEEPSEEK(Provider.DEEPSEEK, "deepseek-chat", "/v1/chat/completions"),
        GROQ(Provider.GROQ, "llama-3.3-70b-versatile", "/openai/v1/chat/completions"),
        OPENROUTER(Provider.OPENROUTER, "openai/gpt-4o", "/api/v1/chat/completions"),
        ORCAROUTER(Provider.ORCAROUTER, "gpt-4o", "/v1/chat/completions"),
        OPENAI_RESPONSES(Provider.OPENAI_RESPONSES, "gpt-4o", "/v1/responses"),
        ANTHROPIC(Provider.ANTHROPIC, "claude-sonnet-4-20250514", "/v1/messages"),
        BEDROCK_INVOKE(Provider.BEDROCK, "anthropic.claude-sonnet-4-20250514-v1:0", "/model/anthropic.claude-sonnet-4-20250514-v1:0/invoke"),
        BEDROCK_CONVERSE(Provider.BEDROCK, "anthropic.claude-sonnet-4-20250514-v1:0", "/model/anthropic.claude-sonnet-4-20250514-v1:0/converse"),
        GEMINI(Provider.GEMINI, "gemini-1.5-pro", "/v1beta/models/gemini-1.5-pro:generateContent"),
        GEMINI_SSE(Provider.GEMINI, "gemini-1.5-pro", "/v1beta/models/gemini-1.5-pro:generateContent"),
        OLLAMA(Provider.OLLAMA, "llama3.1", "/api/chat");

        final Provider provider;
        final String model;
        final String path;

        Wire(Provider provider, String model, String path) {
            this.provider = provider;
            this.model = model;
            this.path = path;
        }

        String path(boolean stream) {
            if (!stream) {
                return path;
            }
            switch (this) {
                case BEDROCK_INVOKE:
                    return path.replace("/invoke", "/invoke-with-response-stream");
                case BEDROCK_CONVERSE:
                    return path.replace("/converse", "/converse-stream");
                case GEMINI:
                case GEMINI_SSE:
                    return path.replace(":generateContent", ":streamGenerateContent");
                default:
                    return path;
            }
        }
    }

    /**
     * One turn of a conversation history.
     */
    static final class Turn {
        final String role;
        final String text;
        final String id;
        final String name;
        final String arguments;

        private Turn(String role, String text, String id, String name, String arguments) {
            this.role = role;
            this.text = text;
            this.id = id;
            this.name = name;
            this.arguments = arguments;
        }
    }

    static Turn user(String text) {
        return new Turn("user", text, null, null, null);
    }

    static Turn call(String id, String name, String arguments) {
        return new Turn("call", null, id, name, arguments);
    }

    static Turn result(String id, String name, String text) {
        return new Turn("result", text, id, name, null);
    }

    static Completion toolCallCompletion(String id, String name, String arguments) {
        return completion().withToolCall(toolUse(name).withId(id).withArguments(arguments)).withUsage(usage().withInputTokens(1000).withOutputTokens(500));
    }

    static Completion textCompletion(String text) {
        return completion().withText(text).withUsage(usage().withInputTokens(1000).withOutputTokens(500));
    }

    // --- requests, in each provider's own request format ---

    static HttpRequest modelRequest(Wire wire, String runValue, boolean stream, Turn... history) {
        ObjectNode body;
        switch (wire) {
            case OPENAI_RESPONSES:
                body = responsesBody(wire, stream, history);
                break;
            case ANTHROPIC:
            case BEDROCK_INVOKE:
                body = anthropicBody(wire, stream, history);
                break;
            case BEDROCK_CONVERSE:
                body = converseBody(history);
                break;
            case GEMINI:
            case GEMINI_SSE:
                body = geminiBody(history);
                break;
            case OLLAMA:
                body = ollamaBody(wire, stream, history);
                break;
            default:
                body = openAiChatBody(wire, stream, history);
                break;
        }
        HttpRequest request = request(wire.path(stream)).withMethod("POST")
            .withHeader("content-type", "application/json")
            .withBody(body.toString());
        if (runValue != null) {
            request.withHeader(RUN_HEADER, runValue);
        }
        if (stream && wire == Wire.GEMINI_SSE) {
            request.withQueryStringParameter("alt", "sse");
        }
        return request;
    }

    private static ObjectNode openAiChatBody(Wire wire, boolean stream, Turn... history) {
        ObjectNode body = MAPPER.createObjectNode().put("model", wire.model);
        if (stream) {
            body.put("stream", true);
            body.putObject("stream_options").put("include_usage", true);
        }
        ArrayNode messages = body.putArray("messages");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    messages.addObject().put("role", "user").put("content", turn.text);
                    break;
                case "call":
                    ObjectNode assistant = messages.addObject().put("role", "assistant");
                    assistant.putNull("content");
                    ObjectNode call = assistant.putArray("tool_calls").addObject().put("id", turn.id).put("type", "function");
                    call.putObject("function").put("name", turn.name).put("arguments", turn.arguments);
                    break;
                default:
                    messages.addObject().put("role", "tool").put("tool_call_id", turn.id).put("content", turn.text);
                    break;
            }
        }
        return body;
    }

    private static ObjectNode responsesBody(Wire wire, boolean stream, Turn... history) {
        ObjectNode body = MAPPER.createObjectNode().put("model", wire.model).put("stream", stream);
        ArrayNode input = body.putArray("input");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    input.addObject().put("type", "message").put("role", "user").put("content", turn.text);
                    break;
                case "call":
                    input.addObject().put("type", "function_call").put("call_id", turn.id).put("name", turn.name).put("arguments", turn.arguments);
                    break;
                default:
                    input.addObject().put("type", "function_call_output").put("call_id", turn.id).put("output", turn.text);
                    break;
            }
        }
        return body;
    }

    private static ObjectNode anthropicBody(Wire wire, boolean stream, Turn... history) {
        ObjectNode body = MAPPER.createObjectNode();
        if (wire == Wire.ANTHROPIC) {
            body.put("model", wire.model).put("stream", stream);
        } else {
            body.put("anthropic_version", "bedrock-2023-05-31");
        }
        body.put("max_tokens", 1024);
        ArrayNode messages = body.putArray("messages");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    messages.addObject().put("role", "user").put("content", turn.text);
                    break;
                case "call":
                    ObjectNode block = messages.addObject().put("role", "assistant").putArray("content").addObject()
                        .put("type", "tool_use").put("id", turn.id).put("name", turn.name);
                    block.set("input", json(turn.arguments));
                    break;
                default:
                    messages.addObject().put("role", "user").putArray("content").addObject()
                        .put("type", "tool_result").put("tool_use_id", turn.id).put("content", turn.text);
                    break;
            }
        }
        return body;
    }

    private static ObjectNode converseBody(Turn... history) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode messages = body.putArray("messages");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    messages.addObject().put("role", "user").putArray("content").addObject().put("text", turn.text);
                    break;
                case "call":
                    ObjectNode toolUse = messages.addObject().put("role", "assistant").putArray("content").addObject().putObject("toolUse")
                        .put("toolUseId", turn.id).put("name", turn.name);
                    toolUse.set("input", json(turn.arguments));
                    break;
                default:
                    ObjectNode toolResult = messages.addObject().put("role", "user").putArray("content").addObject().putObject("toolResult")
                        .put("toolUseId", turn.id);
                    toolResult.putArray("content").addObject().put("text", turn.text);
                    break;
            }
        }
        return body;
    }

    private static ObjectNode geminiBody(Turn... history) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode contents = body.putArray("contents");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    contents.addObject().put("role", "user").putArray("parts").addObject().put("text", turn.text);
                    break;
                case "call":
                    ObjectNode functionCall = contents.addObject().put("role", "model").putArray("parts").addObject().putObject("functionCall")
                        .put("name", turn.name);
                    functionCall.set("args", json(turn.arguments));
                    break;
                default:
                    contents.addObject().put("role", "user").putArray("parts").addObject().putObject("functionResponse")
                        .put("name", turn.name).putObject("response").put("result", turn.text);
                    break;
            }
        }
        return body;
    }

    private static ObjectNode ollamaBody(Wire wire, boolean stream, Turn... history) {
        ObjectNode body = MAPPER.createObjectNode().put("model", wire.model).put("stream", stream);
        ArrayNode messages = body.putArray("messages");
        for (Turn turn : history) {
            switch (turn.role) {
                case "user":
                    messages.addObject().put("role", "user").put("content", turn.text);
                    break;
                case "call":
                    ObjectNode function = messages.addObject().put("role", "assistant").put("content", "")
                        .putArray("tool_calls").addObject().putObject("function").put("name", turn.name);
                    function.set("arguments", json(turn.arguments));
                    break;
                default:
                    messages.addObject().put("role", "tool").put("content", turn.text);
                    break;
            }
        }
        return body;
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(text, e);
        }
    }

    // --- responses, from the provider's codec ---

    static HttpResponse modelResponse(Wire wire, HttpRequest request, Completion completion, boolean stream) {
        ProviderCodec codec = ProviderCodecRegistry.getInstance().lookup(wire.provider).orElseThrow();
        if (!stream) {
            return codec.encode(completion, wire.model, request);
        }
        List<SseEvent> events = codec.encodeStreaming(completion, wire.model, null, request);
        StreamingFormat format = codec.streamingFormat(request);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> arrayElements = new ArrayList<>();
        for (SseEvent event : events) {
            String data = event.getData() != null ? event.getData() : "";
            switch (format) {
                case NDJSON:
                    bytes.writeBytes((data + "\n").getBytes(StandardCharsets.UTF_8));
                    break;
                case JSON_ARRAY:
                    arrayElements.add(data);
                    break;
                case AWS_EVENT_STREAM:
                    bytes.writeBytes(BedrockEventStreamEncoder.encodeChunk(data));
                    break;
                case AWS_CONVERSE_EVENT_STREAM:
                    bytes.writeBytes(BedrockEventStreamEncoder.encodeEvent(event.getEvent() != null ? event.getEvent() : "contentBlockDelta", data));
                    break;
                default:
                    StringBuilder sse = new StringBuilder();
                    if (event.getEvent() != null && !event.getEvent().isEmpty()) {
                        sse.append("event: ").append(event.getEvent()).append('\n');
                    }
                    sse.append("data: ").append(data).append("\n\n");
                    bytes.writeBytes(sse.toString().getBytes(StandardCharsets.UTF_8));
                    break;
            }
        }
        if (format == StreamingFormat.JSON_ARRAY) {
            bytes.writeBytes(("[" + String.join(",", arrayElements) + "]").getBytes(StandardCharsets.UTF_8));
        }
        String contentType = format == StreamingFormat.NDJSON ? "application/x-ndjson"
            : format == StreamingFormat.JSON_ARRAY ? "application/json"
            : format == StreamingFormat.SSE ? "text/event-stream" : BedrockEventStreamEncoder.CONTENT_TYPE;
        HttpResponse response = response().withStatusCode(200).withHeader("content-type", contentType);
        return format == StreamingFormat.AWS_EVENT_STREAM || format == StreamingFormat.AWS_CONVERSE_EVENT_STREAM
            ? response.withBody(bytes.toByteArray())
            : response.withBody(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
    }

    // --- log entries ---

    static LogEntry exchange(HttpRequest request, HttpResponse response) {
        return new LogEntry()
            .setType(EXPECTATION_RESPONSE)
            .setCorrelationId(UUID.randomUUID().toString())
            .setHttpRequest(request)
            .setHttpResponse(response)
            .setMessageFormat("returning response:{}for request:{}");
    }

    /**
     * A request whose response was never recorded.
     */
    static LogEntry requestOnly(HttpRequest request) {
        return new LogEntry()
            .setType(EXPECTATION_RESPONSE)
            .setCorrelationId(UUID.randomUUID().toString())
            .setHttpRequest(request)
            .setMessageFormat("received request:{}");
    }

    /**
     * The entry a mock that streams its response writes: the request, and no response.
     */
    static LogEntry streamedByMock(HttpRequest request) {
        return new LogEntry()
            .setType(EXPECTATION_RESPONSE)
            .setCorrelationId(UUID.randomUUID().toString())
            .setHttpRequest(request)
            .setMessageFormat("returning streaming LLM response for request:{}for action:{}from expectation:{}");
    }

    /**
     * A run of three model calls: search, then book, then {@code finalCompletion}.
     */
    static List<LogEntry> searchThenBook(Wire wire, String runValue, boolean stream, Completion finalCompletion) {
        Turn question = user("Book a hotel in Paris");
        Turn search = call("c1", "search", "{\"city\":\"Paris\"}");
        Turn searchResult = result("c1", "search", "Ritz, Crillon");
        Turn book = call("c2", "book", "{\"hotel\":\"Ritz\",\"nights\":2}");
        Turn bookResult = result("c2", "book", "booked b1");
        HttpRequest first = modelRequest(wire, runValue, stream, question);
        HttpRequest second = modelRequest(wire, runValue, stream, question, search, searchResult);
        HttpRequest third = modelRequest(wire, runValue, stream, question, search, searchResult, book, bookResult);
        return new ArrayList<>(Arrays.asList(
            exchange(first, modelResponse(wire, first, toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), stream)),
            exchange(second, modelResponse(wire, second, toolCallCompletion("c2", "book", "{\"hotel\":\"Ritz\",\"nights\":2}"), stream)),
            exchange(third, modelResponse(wire, third, finalCompletion, stream))
        ));
    }

    private AgentRunFixtures() {
    }
}
