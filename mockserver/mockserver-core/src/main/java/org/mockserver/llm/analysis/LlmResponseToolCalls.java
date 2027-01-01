package org.mockserver.llm.analysis;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.mockserver.llm.codec.BedrockEventStreamEncoder;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.model.ToolUse;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The tool calls a recorded LLM response asked for, read from each provider's own response shape, whole or streamed.
 * A response this cannot read with certainty is reported as such and never as one with no tool calls: an unknown
 * shape, a body cut short or still compressed, a stream with no end, or a body that was never recorded.
 */
final class LlmResponseToolCalls {

    enum Status {
        READ, NOT_RECORDED, INCOMPLETE, UNREADABLE
    }

    static final class Result {
        private final Status status;
        private final List<ToolUse> calls;
        private final String reason;
        // facts the cost needs and the tool checks use, read from the same body
        String unknownShape;
        String responseId;
        String serviceTier;
        String toolFees;

        private Result(Status status, List<ToolUse> calls, String reason) {
            this.status = status;
            this.calls = calls;
            this.reason = reason;
        }

        static Result read(List<ToolUse> calls) {
            return new Result(Status.READ, Collections.unmodifiableList(calls), null);
        }

        static Result not(Status status, String reason) {
            return new Result(status, Collections.emptyList(), reason);
        }

        Status getStatus() {
            return status;
        }

        boolean isRead() {
            return status == Status.READ;
        }

        List<ToolUse> getCalls() {
            return calls;
        }

        String getReason() {
            return reason;
        }

        private Result with(ModelTurns rules) {
            if (unknownShape == null) {
                unknownShape = rules.unknownShape;
            }
            return this;
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // the header unit-streamlog adds to a mocked stream's reply when it logs the reply in its whole form
    static final String STREAMED_WHOLE_FORM_HEADER = "x-mockserver-streamed-whole-form";
    static final String STREAM_INCOMPLETE_REASON_HEADER = "x-mockserver-stream-incomplete-reason";
    // true once MockServer logs a mocked stream's reply; a mocked stream with no reply then failed before it started
    static final boolean MOCKED_STREAMS_LOGGED = RecordingHeaders.ALL.contains(STREAMED_WHOLE_FORM_HEADER);

    private LlmResponseToolCalls() {
    }

    /**
     * @param streamedBy {@code "llm"} or {@code "sse"} when a mock streamed this response and logged no reply, else null
     */
    static Result read(Provider provider, HttpResponse response, String streamedBy) {
        if (response == null) {
            return Result.not(Status.NOT_RECORDED, notRecordedReason(streamedBy));
        }
        String cut = cutShort(response);
        if (cut != null) {
            return Result.not(Status.INCOMPLETE, cut);
        }
        Integer status = response.getStatusCode();
        if (status != null && status >= 400) {
            // an error response asks for no tool call
            return Result.read(Collections.emptyList());
        }
        if (provider == Provider.BEDROCK) {
            Result eventStream = bedrockEventStream(response.getBodyAsRawBytes());
            if (eventStream != null) {
                return eventStream;
            }
        }
        String body = response.getBodyAsString();
        if (body == null || body.trim().isEmpty()) {
            return Result.not(Status.UNREADABLE, "its body is empty");
        }
        Documents documents;
        try {
            documents = documents(body);
        } catch (Exception e) {
            return Result.not(Status.UNREADABLE, "its body is not JSON or a stream of JSON events");
        }
        if (documents.values.isEmpty()) {
            return Result.not(Status.UNREADABLE, "its body has no JSON");
        }
        try {
            switch (provider) {
                case ANTHROPIC:
                    return anthropic(documents);
                case BEDROCK:
                    return documents.single() && documents.first().path("output").has("message") ? bedrockConverse(documents.first()) : anthropic(documents);
                case OPENAI_RESPONSES:
                    return openAiResponses(documents);
                case GEMINI:
                    return gemini(documents);
                case OLLAMA:
                    return ollama(documents);
                case OPENAI:
                case AZURE_OPENAI:
                case MISTRAL:
                case XAI:
                case DEEPSEEK:
                case GROQ:
                case OPENROUTER:
                case ORCAROUTER:
                    return openAiChat(documents);
                default:
                    return Result.not(Status.UNREADABLE, provider + " responses are not read for tool calls");
            }
        } catch (RuntimeException e) {
            return Result.not(Status.UNREADABLE, "its body is not a " + provider + " response");
        }
    }

    /**
     * Why an exchange has no recorded response.
     */
    static String notRecordedReason(String streamedBy) {
        if (streamedBy == null) {
            return "no response was recorded";
        }
        if ("sse".equals(streamedBy)) {
            return "a mock's SSE action streamed it, and MockServer does not record what an SSE action streams";
        }
        return MOCKED_STREAMS_LOGGED
            ? "a mock's stream failed before it sent its first byte"
            : "a mock streamed it, and MockServer did not record what it streamed";
    }

    /**
     * Why the recorded body is not the whole response, or null when it is.
     */
    static String cutShort(HttpResponse response) {
        if (response.containsHeader(MockServerEventLog.TRUNCATED_BODY_HEADER)) {
            return "its body was cut to maxLoggedBodyBytes when it was logged";
        }
        if (response.containsHeader(RecordingHeaders.STREAM_TRUNCATED)) {
            String reason = response.getFirstHeader(STREAM_INCOMPLETE_REASON_HEADER);
            return reason.isEmpty() ? "only the start of the stream was recorded" : "only the start of the stream was recorded (" + reason + ")";
        }
        if (response.containsHeader(RecordingHeaders.STREAM_CLOSED_BY_CLIENT)) {
            return "the client closed the stream before it ended";
        }
        if (response.containsHeader(RecordingHeaders.STREAM_CLOSED_BY_STOP)) {
            return "MockServer stopped before the stream ended";
        }
        if (RecordingHeaders.isStillContentEncoded(response)) {
            return "its body was recorded still compressed";
        }
        return null;
    }

    // --- documents: one JSON value, or the events of a stream ---

    static final class Documents {
        final List<JsonNode> values = new ArrayList<>();
        boolean streamed;
        boolean doneMarker;

        boolean single() {
            return !streamed && values.size() == 1;
        }

        JsonNode first() {
            return values.get(0);
        }
    }

    static Documents documents(String body) throws Exception {
        Documents documents = new Documents();
        String trimmed = body.trim();
        if (trimmed.startsWith("[")) {
            JsonNode array = OBJECT_MAPPER.readTree(trimmed);
            array.forEach(documents.values::add);
            documents.streamed = true;
            return documents;
        }
        if (trimmed.startsWith("{")) {
            try (JsonParser parser = OBJECT_MAPPER.getFactory().createParser(trimmed)) {
                while (parser.nextToken() != null) {
                    documents.values.add(OBJECT_MAPPER.readTree(parser));
                }
            }
            documents.streamed = documents.values.size() > 1;
            return documents;
        }
        // Server-Sent Events: the data lines of each event, joined
        documents.streamed = true;
        StringBuilder data = null;
        for (String line : trimmed.split("\r\n|\r|\n", -1)) {
            if (line.isEmpty()) {
                data = addEvent(documents, data);
            } else if (line.startsWith("data:")) {
                String value = line.substring(5);
                value = value.startsWith(" ") ? value.substring(1) : value;
                data = data == null ? new StringBuilder(value) : data.append('\n').append(value);
            } else if (!line.startsWith(":") && !line.startsWith("event:") && !line.startsWith("id:") && !line.startsWith("retry:")) {
                throw new IllegalArgumentException("not a Server-Sent Events line");
            }
        }
        addEvent(documents, data);
        return documents;
    }

    private static StringBuilder addEvent(Documents documents, StringBuilder data) throws Exception {
        if (data != null) {
            String text = data.toString().trim();
            if ("[DONE]".equals(text)) {
                documents.doneMarker = true;
            } else if (!text.isEmpty()) {
                documents.values.add(OBJECT_MAPPER.readTree(text));
            }
        }
        return null;
    }

    // --- per provider ---

    private static Result openAiChat(Documents documents) {
        ModelTurns rules = ModelTurns.forResponse();
        if (documents.single() && documents.first().path("choices").isArray() && firstChoice(documents.first()).has("message")) {
            JsonNode body = documents.first();
            JsonNode message = firstChoice(body).path("message");
            List<ToolUse> calls = new ArrayList<>();
            for (JsonNode call : message.path("tool_calls")) {
                String type = call.path("type").asText("function");
                if ("function".equals(type)) {
                    calls.add(ModelTurns.call(call.path("function").path("name").asText(""), call.path("function").path("arguments")));
                } else if ("custom".equals(type)) {
                    calls.add(ModelTurns.freeformCall(call.path("custom").path("name").asText(""), call.path("custom").path("input")));
                } else {
                    return unknown("a tool call of type " + type);
                }
            }
            if (message.path("function_call").isObject()) {
                calls.add(ModelTurns.call(message.path("function_call").path("name").asText(""), message.path("function_call").path("arguments")));
            }
            Result result = Result.read(calls).with(rules);
            result.serviceTier = text(body.path("service_tier"));
            result.toolFees = chatToolFees(message, body.path("usage"));
            return result;
        }
        // index -> {type, name, arguments}
        Map<Integer, String[]> byIndex = new TreeMap<>();
        String[] legacy = null;
        boolean finished = documents.doneMarker;
        boolean recognised = false;
        String tier = null;
        String fees = null;
        for (JsonNode chunk : documents.values) {
            if (!chunk.path("choices").isArray()) {
                continue;
            }
            recognised = true;
            tier = tier != null ? tier : text(chunk.path("service_tier"));
            fees = fees != null ? fees : chatToolFees(MissingNode.getInstance(), chunk.path("usage"));
            JsonNode choice = firstChoice(chunk);
            if (choice.isMissingNode()) {
                continue;
            }
            JsonNode delta = choice.path("delta");
            fees = fees != null ? fees : chatToolFees(delta, MissingNode.getInstance());
            if (delta.path("function_call").isObject()) {
                legacy = legacy != null ? legacy : new String[]{"function", "", ""};
                legacy[1] += delta.path("function_call").path("name").asText("");
                legacy[2] += delta.path("function_call").path("arguments").asText("");
            }
            int position = 0;
            for (JsonNode call : delta.path("tool_calls")) {
                int index = call.path("index").isInt() ? call.path("index").asInt() : position;
                position++;
                String[] part = byIndex.computeIfAbsent(index, ignored -> new String[]{"function", null, ""});
                if (call.path("type").isTextual()) {
                    part[0] = call.path("type").asText();
                }
                JsonNode body = "custom".equals(part[0]) ? call.path("custom") : call.path("function");
                if (part[1] == null && body.path("name").isTextual() && !body.path("name").asText().isEmpty()) {
                    part[1] = body.path("name").asText();
                }
                JsonNode arguments = "custom".equals(part[0]) ? body.path("input") : body.path("arguments");
                if (arguments.isTextual()) {
                    part[2] += arguments.asText();
                }
            }
            if (choice.hasNonNull("finish_reason")) {
                finished = true;
            }
        }
        if (!recognised) {
            return Result.not(Status.UNREADABLE, "its body is not an OpenAI chat completion");
        }
        if (!finished) {
            return Result.not(Status.INCOMPLETE, "the stream has no finish_reason or [DONE]");
        }
        List<ToolUse> calls = new ArrayList<>();
        for (String[] part : byIndex.values()) {
            if ("function".equals(part[0])) {
                calls.add(ToolUse.toolUse(part[1] == null ? "" : part[1]).withArguments(part[2]));
            } else if ("custom".equals(part[0])) {
                calls.add(ModelTurns.freeformCall(part[1], com.fasterxml.jackson.databind.node.TextNode.valueOf(part[2])));
            } else {
                return unknown("a tool call of type " + part[0]);
            }
        }
        if (legacy != null) {
            calls.add(ToolUse.toolUse(legacy[1]).withArguments(legacy[2]));
        }
        Result result = Result.read(calls);
        result.serviceTier = tier;
        result.toolFees = fees;
        return result;
    }

    private static String chatToolFees(JsonNode message, JsonNode usage) {
        for (JsonNode annotation : message.path("annotations")) {
            if ("url_citation".equals(annotation.path("type").asText())) {
                return "the model searched the web";
            }
        }
        if (usage.path("num_sources_used").asInt(0) > 0) {
            return "the model used live search sources";
        }
        return null;
    }

    private static Result unknown(String shape) {
        Result result = Result.not(Status.UNREADABLE, "it holds " + shape + ", which this check does not read");
        result.unknownShape = shape;
        return result;
    }

    private static String text(JsonNode node) {
        return node.isTextual() && !node.asText().isEmpty() ? node.asText() : null;
    }

    private static JsonNode firstChoice(JsonNode body) {
        JsonNode choices = body.path("choices");
        for (JsonNode choice : choices) {
            if (!choice.has("index") || choice.path("index").asInt() == 0) {
                return choice;
            }
        }
        return MissingNode.getInstance();
    }

    private static Result openAiResponses(Documents documents) {
        JsonNode response = null;
        String responseId = null;
        if (documents.single() && documents.first().path("output").isArray()) {
            response = documents.first();
        } else {
            for (JsonNode event : documents.values) {
                String type = event.path("type").asText("");
                if (responseId == null && event.path("response").path("id").isTextual()) {
                    responseId = event.path("response").path("id").asText();
                }
                if (("response.completed".equals(type) || "response.incomplete".equals(type) || "response.failed".equals(type))
                    && event.path("response").path("output").isArray()) {
                    response = event.path("response");
                }
            }
            if (response == null) {
                Result incomplete = Result.not(Status.INCOMPLETE, "the stream has no response.completed event");
                incomplete.responseId = responseId;
                return incomplete;
            }
        }
        if (response.path("id").isTextual()) {
            responseId = response.path("id").asText();
        }
        String status = response.path("status").asText("completed");
        if ("in_progress".equals(status) || "queued".equals(status)) {
            Result incomplete = Result.not(Status.INCOMPLETE, "the response was still " + status);
            incomplete.responseId = responseId;
            return incomplete;
        }
        ModelTurns rules = ModelTurns.forResponse();
        List<ToolUse> calls = new ArrayList<>();
        String fees = null;
        for (JsonNode item : response.path("output")) {
            String type = item.path("type").asText("");
            if (!rules.responsesModelItem(item, calls)) {
                Result unknown = unknown(rules.unknownShape);
                unknown.responseId = responseId;
                return unknown;
            }
            if (fees == null && ModelTurns.RESPONSES_FEE_ITEMS.contains(type)) {
                fees = "the response holds a " + type + ", which the provider bills beyond tokens";
            }
        }
        Result result = Result.read(calls);
        result.responseId = responseId;
        result.serviceTier = text(response.path("service_tier"));
        result.toolFees = fees;
        return result;
    }

    private static Result anthropic(Documents documents) {
        ModelTurns rules = ModelTurns.forResponse();
        if (documents.single() && documents.first().path("content").isArray()) {
            JsonNode body = documents.first();
            List<ToolUse> calls = new ArrayList<>();
            for (JsonNode block : body.path("content")) {
                rules.anthropicModelBlock(block, calls);
                if (rules.unknownShape != null) {
                    return unknown(rules.unknownShape);
                }
            }
            Result result = Result.read(calls);
            result.serviceTier = text(body.path("usage").path("service_tier"));
            result.toolFees = anthropicToolFees(body.path("content"), body.path("usage"));
            return result;
        }
        Map<Integer, String[]> byIndex = new TreeMap<>();
        boolean recognised = false;
        boolean stopped = false;
        String tier = null;
        String fees = null;
        for (JsonNode event : documents.values) {
            String type = event.path("type").asText("");
            int index = event.path("index").asInt(-1);
            switch (type) {
                case "message_start":
                    recognised = true;
                    tier = text(event.path("message").path("usage").path("service_tier"));
                    break;
                case "content_block_start":
                    JsonNode block = event.path("content_block");
                    List<ToolUse> started = new ArrayList<>();
                    rules.anthropicModelBlock(block, started);
                    if (rules.unknownShape != null) {
                        return unknown(rules.unknownShape);
                    }
                    if (!started.isEmpty()) {
                        byIndex.put(index, new String[]{started.get(0).getName(), ""});
                    }
                    if (fees == null) {
                        fees = anthropicToolFees(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode().add(block), MissingNode.getInstance());
                    }
                    break;
                case "content_block_delta":
                    JsonNode delta = event.path("delta");
                    String[] call = byIndex.get(index);
                    if (call != null && "input_json_delta".equals(delta.path("type").asText())) {
                        call[1] += delta.path("partial_json").asText("");
                    }
                    break;
                case "message_delta":
                    if (fees == null) {
                        fees = anthropicToolFees(MissingNode.getInstance(), event.path("usage"));
                    }
                    break;
                case "message_stop":
                    stopped = true;
                    break;
                default:
                    break;
            }
        }
        if (!recognised) {
            return Result.not(Status.UNREADABLE, "its body is not an Anthropic message");
        }
        if (!stopped) {
            return Result.not(Status.INCOMPLETE, "the stream has no message_stop event");
        }
        for (String[] call : byIndex.values()) {
            if (call[1].isEmpty()) {
                call[1] = "{}";
            }
        }
        Result result = Result.read(fromParts(byIndex));
        result.serviceTier = tier;
        result.toolFees = fees;
        return result;
    }

    private static String anthropicToolFees(JsonNode content, JsonNode usage) {
        for (JsonNode block : content) {
            if ("server_tool_use".equals(block.path("type").asText())) {
                return "the model used " + block.path("name").asText("a tool") + ", a tool the provider runs and bills beyond tokens";
            }
        }
        java.util.Iterator<Map.Entry<String, JsonNode>> uses = usage.path("server_tool_use").fields();
        while (uses.hasNext()) {
            Map.Entry<String, JsonNode> use = uses.next();
            if (use.getValue().asInt(0) > 0) {
                return "the usage reports " + use.getValue().asInt() + " " + use.getKey() + ", which the provider bills beyond tokens";
            }
        }
        return null;
    }

    /**
     * A Bedrock stream in the AWS event stream framing: InvokeModel chunks wrap the model's own events in base64,
     * ConverseStream sends its events as they are. Null when the bytes are not an event stream.
     */
    private static Result bedrockEventStream(byte[] bytes) {
        if (bytes == null || bytes.length < 16 || bytes[0] == '{' || bytes[0] == '[') {
            return null;
        }
        List<BedrockEventStreamEncoder.DecodedMessage> messages;
        try {
            messages = BedrockEventStreamEncoder.decode(bytes);
        } catch (RuntimeException notAnEventStream) {
            return null;
        }
        if (messages.isEmpty()) {
            return null;
        }
        Documents chunks = new Documents();
        chunks.streamed = true;
        Map<Integer, String[]> converseByIndex = new TreeMap<>();
        boolean converse = false;
        boolean converseStopped = false;
        try {
            for (BedrockEventStreamEncoder.DecodedMessage message : messages) {
                if (!"event".equals(message.getHeaders().get(":message-type"))) {
                    return Result.not(Status.UNREADABLE, "the stream carries a Bedrock exception");
                }
                JsonNode payload = OBJECT_MAPPER.readTree(message.getPayloadAsString());
                if (payload.path("bytes").isTextual()) {
                    chunks.values.add(OBJECT_MAPPER.readTree(Base64.getDecoder().decode(payload.path("bytes").asText())));
                    continue;
                }
                converse = true;
                String eventType = message.getHeaders().getOrDefault(":event-type", "");
                int index = payload.path("contentBlockIndex").asInt(-1);
                if ("contentBlockStart".equals(eventType) && payload.path("start").path("toolUse").isObject()) {
                    converseByIndex.put(index, new String[]{payload.path("start").path("toolUse").path("name").asText(""), ""});
                } else if ("contentBlockDelta".equals(eventType) && payload.path("delta").path("toolUse").isObject()) {
                    String[] call = converseByIndex.get(index);
                    if (call != null) {
                        call[1] += payload.path("delta").path("toolUse").path("input").asText("");
                    }
                } else if ("messageStop".equals(eventType)) {
                    converseStopped = true;
                }
            }
        } catch (Exception e) {
            return Result.not(Status.UNREADABLE, "its event stream does not hold JSON events");
        }
        if (!converse) {
            return anthropic(chunks);
        }
        if (!converseStopped) {
            return Result.not(Status.INCOMPLETE, "the stream has no messageStop event");
        }
        for (String[] call : converseByIndex.values()) {
            if (call[1].isEmpty()) {
                call[1] = "{}";
            }
        }
        return Result.read(fromParts(converseByIndex));
    }

    private static Result bedrockConverse(JsonNode body) {
        ModelTurns rules = ModelTurns.forResponse();
        List<ToolUse> calls = new ArrayList<>();
        for (JsonNode block : body.path("output").path("message").path("content")) {
            rules.converseModelBlock(block, calls);
            if (rules.unknownShape != null) {
                return unknown(rules.unknownShape);
            }
        }
        return Result.read(calls);
    }

    private static Result gemini(Documents documents) {
        ModelTurns rules = ModelTurns.forResponse();
        List<ToolUse> calls = new ArrayList<>();
        boolean recognised = false;
        boolean finished = documents.single();
        String fees = null;
        for (JsonNode chunk : documents.values) {
            JsonNode candidates = chunk.path("candidates");
            if (!candidates.isArray()) {
                continue;
            }
            recognised = true;
            JsonNode candidate = candidates.path(0);
            for (JsonNode part : candidate.path("content").path("parts")) {
                rules.geminiModelPart(part, calls);
                if (rules.unknownShape != null) {
                    return unknown(rules.unknownShape);
                }
            }
            JsonNode grounding = candidate.path("groundingMetadata");
            if (fees == null && grounding.isObject() && grounding.size() > 0) {
                fees = "the response was grounded with search, which the provider bills beyond tokens";
            }
            if (candidate.hasNonNull("finishReason")) {
                finished = true;
            }
        }
        if (!recognised) {
            return Result.not(Status.UNREADABLE, "its body is not a Gemini response");
        }
        if (!finished) {
            return Result.not(Status.INCOMPLETE, "the stream has no finishReason");
        }
        Result result = Result.read(calls);
        result.toolFees = fees;
        return result;
    }

    private static Result ollama(Documents documents) {
        List<ToolUse> calls = new ArrayList<>();
        boolean recognised = false;
        boolean done = false;
        for (JsonNode chunk : documents.values) {
            if (!chunk.has("done") && !chunk.path("message").isObject()) {
                continue;
            }
            recognised = true;
            for (JsonNode call : chunk.path("message").path("tool_calls")) {
                calls.add(ModelTurns.call(call.path("function").path("name").asText(""), call.path("function").path("arguments")));
            }
            if (chunk.path("done").asBoolean(false)) {
                done = true;
            }
        }
        if (!recognised) {
            return Result.not(Status.UNREADABLE, "its body is not an Ollama response");
        }
        if (!done) {
            return Result.not(Status.INCOMPLETE, "the stream has no done:true line");
        }
        return Result.read(calls);
    }

    private static List<ToolUse> fromParts(Map<Integer, String[]> byIndex) {
        List<ToolUse> calls = new ArrayList<>();
        for (String[] call : byIndex.values()) {
            calls.add(ToolUse.toolUse(call[0] == null ? "" : call[0]).withArguments(call[1]));
        }
        return calls;
    }

}
