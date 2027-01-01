package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.model.Provider;
import org.mockserver.model.ToolUse;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A model call's conversation as alternating turns, read from the request body in each provider's own format: the
 * model's turns with the tool calls they made, and the client's turns between them. One set of item rules serves
 * requests and responses, so a call seen in a response and again in a later request's history compares equal.
 * Every tool-call shape a provider has is read as a call, including tools the provider runs itself; an item of a type
 * these rules do not know is reported, never skipped.
 */
final class ModelTurns {

    static final class Turn {
        final boolean model;
        final List<ToolUse> calls;
        final String key;

        Turn(boolean model, List<ToolUse> calls, String key) {
            this.model = model;
            this.calls = calls;
            this.key = key;
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final Set<String> CHAT_FAMILY = Set.of("OPENAI", "AZURE_OPENAI", "MISTRAL", "XAI", "DEEPSEEK", "GROQ", "OPENROUTER", "ORCAROUTER");
    private static final Set<String> ANTHROPIC_CONTENT = Set.of("image", "document", "search_result", "container_upload");
    private static final Set<String> ANTHROPIC_MODEL_CONTENT = Set.of("text", "thinking", "redacted_thinking", "mcp_tool_result", "container_upload");
    private static final Set<String> ANTHROPIC_CALLS = Set.of("tool_use", "server_tool_use", "mcp_tool_use");
    private static final Set<String> CONVERSE_CLIENT_CONTENT = Set.of("image", "document", "video", "guardContent", "cachePoint", "citationsContent");
    private static final Set<String> CONVERSE_MODEL_CONTENT = Set.of("text", "reasoningContent", "citationsContent", "cachePoint");
    private static final Set<String> GEMINI_MODEL_PARTS = Set.of("text", "inlineData", "fileData", "codeExecutionResult");
    private static final Set<String> GEMINI_CLIENT_PARTS = Set.of("text", "inlineData", "fileData", "codeExecutionResult");
    private static final Set<String> RESPONSES_MODEL_ITEMS = Set.of("reasoning", "mcp_list_tools", "mcp_approval_request");
    // the Responses API items that call a tool, and the name each is counted under when the item has none
    private static final Map<String, String> RESPONSES_CALL_NAMES = Map.ofEntries(
        Map.entry("function_call", ""),
        Map.entry("custom_tool_call", ""),
        Map.entry("mcp_call", ""),
        Map.entry("local_shell_call", "local_shell"),
        Map.entry("shell_call", "shell"),
        Map.entry("apply_patch_call", "apply_patch"),
        Map.entry("computer_call", "computer"),
        Map.entry("web_search_call", "web_search"),
        Map.entry("file_search_call", "file_search"),
        Map.entry("code_interpreter_call", "code_interpreter"),
        Map.entry("image_generation_call", "image_generation")
    );
    /** The Responses API calls to tools the provider runs and may bill for beyond tokens. */
    static final Set<String> RESPONSES_FEE_ITEMS = Set.of("web_search_call", "file_search_call", "code_interpreter_call", "image_generation_call");
    private static final Set<String> RESPONSES_OUTPUT_ITEMS = Set.of("function_call_output", "custom_tool_call_output", "computer_call_output",
        "local_shell_call_output", "shell_call_output", "apply_patch_call_output");

    final List<Turn> turns = new ArrayList<>();
    // a model turn holding no tool call at the end of the request: a prefill, not an earlier answer
    boolean prefill;
    String previousResponseId;
    String conversationId;
    // the first item of a kind these rules do not know, described; null when every item was read
    String unknownShape;
    // why the request could not be read; null when it was
    String unreadable;
    // the system prompt or instructions, which tell apart two agents that send the same messages (a router, a guardrail)
    String system = "";
    private boolean toolResult;
    private boolean serverSideState;

    private final List<ToolUse> pendingCalls = new ArrayList<>();
    private final StringBuilder pendingClient = new StringBuilder();
    private boolean pendingModel;
    private boolean pendingAny;

    /**
     * Whether the request continues a conversation: it holds an earlier answer of the model, a tool result, or a
     * conversation the provider stores.
     */
    boolean continues() {
        if (toolResult || serverSideState) {
            return true;
        }
        for (Turn turn : turns) {
            if (turn.model) {
                return true;
            }
        }
        return false;
    }

    int modelTurns() {
        int count = 0;
        for (Turn turn : turns) {
            if (turn.model) {
                count++;
            }
        }
        return count;
    }

    static ModelTurns unreadable(String reason) {
        ModelTurns turns = new ModelTurns();
        turns.unreadable = reason;
        return turns;
    }

    // --- building ---

    private void model(List<ToolUse> calls) {
        if (pendingAny && !pendingModel) {
            flush();
        }
        pendingModel = true;
        pendingAny = true;
        pendingCalls.addAll(calls);
    }

    private void model(ToolUse call) {
        model(Collections.singletonList(call));
    }

    private void client(String part, boolean isToolResult) {
        if (pendingAny && pendingModel) {
            flush();
        }
        pendingModel = false;
        pendingAny = true;
        if (pendingClient.length() > 0) {
            pendingClient.append('\u0001');
        }
        pendingClient.append(part);
        toolResult |= isToolResult;
    }

    private void system(String text) {
        system = system.isEmpty() ? text : system + '\u0001' + text;
    }

    private void systemBlocks(JsonNode blocks) {
        if (blocks.isTextual()) {
            system(blocks.asText());
        }
        for (JsonNode block : blocks) {
            system(block.path("text").asText("[" + firstField(block) + "]"));
        }
    }

    private void unknown(String shape) {
        if (unknownShape == null) {
            unknownShape = shape;
        }
    }

    private void flush() {
        if (!pendingAny) {
            return;
        }
        if (pendingModel) {
            List<ToolUse> calls = new ArrayList<>(pendingCalls);
            turns.add(new Turn(true, calls, modelKey(calls)));
        } else {
            turns.add(new Turn(false, Collections.emptyList(), "C" + pendingClient));
        }
        pendingCalls.clear();
        pendingClient.setLength(0);
        pendingAny = false;
    }

    private ModelTurns finish() {
        flush();
        if (!turns.isEmpty()) {
            Turn last = turns.get(turns.size() - 1);
            if (last.model && last.calls.isEmpty()) {
                turns.remove(turns.size() - 1);
                prefill = true;
            }
        }
        return this;
    }

    static String modelKey(List<ToolUse> calls) {
        StringBuilder key = new StringBuilder("M");
        for (ToolUse call : calls) {
            key.append(call.getName()).append('\u0001').append(canonicalArguments(call.getArguments())).append('\u0002');
        }
        return key.toString();
    }

    /**
     * Arguments as one canonical JSON text, object fields sorted, so equal arguments compare equal however they were
     * spaced or ordered; text that is not JSON is kept as it is.
     */
    static String canonicalArguments(String arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "{}";
        }
        try {
            JsonNode node = OBJECT_MAPPER.readTree(arguments);
            if (node == null || node.isMissingNode()) {
                return arguments;
            }
            StringBuilder canonical = new StringBuilder();
            canonical(node, canonical);
            return canonical.toString();
        } catch (Exception notJson) {
            return arguments;
        }
    }

    private static void canonical(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                sorted.put(field.getKey(), field.getValue());
            }
            out.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> field : sorted.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                out.append(JsonNodeFactory.instance.textNode(field.getKey())).append(':');
                canonical(field.getValue(), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                canonical(node.get(i), out);
            }
            out.append(']');
        } else {
            out.append(node.toString());
        }
    }

    static ToolUse call(String name, JsonNode arguments) {
        String text;
        if (arguments == null || arguments.isMissingNode() || arguments.isNull()) {
            text = "{}";
        } else if (arguments.isTextual()) {
            text = arguments.asText();
        } else {
            text = arguments.toString();
        }
        return ToolUse.toolUse(name == null ? "" : name).withArguments(text);
    }

    /**
     * A freeform tool's input, which is text and not JSON, as the arguments {@code {"input": "..."}}.
     */
    static ToolUse freeformCall(String name, JsonNode input) {
        ObjectNode arguments = JsonNodeFactory.instance.objectNode();
        arguments.put("input", input == null || input.isNull() || input.isMissingNode() ? "" : input.isTextual() ? input.asText() : input.toString());
        return call(name, arguments);
    }

    // --- requests ---

    /**
     * The request's turns; {@link #unreadable} says why when its body is not a request of that provider.
     */
    static ModelTurns request(Provider provider, JsonNode body) {
        if (provider == null) {
            return unreadable("its provider could not be detected");
        }
        if (body == null || !body.isObject()) {
            return unreadable("its body is not a " + provider + " request");
        }
        ModelTurns turns = new ModelTurns();
        try {
            if (CHAT_FAMILY.contains(provider.name()) || provider == Provider.OLLAMA) {
                turns.chat(body, provider == Provider.OLLAMA);
            } else if (provider == Provider.ANTHROPIC) {
                turns.anthropic(body);
            } else if (provider == Provider.BEDROCK) {
                if (body.path("messages").isArray() && isConverse(body.path("messages"))) {
                    turns.converse(body);
                } else {
                    turns.anthropic(body);
                }
            } else if (provider == Provider.GEMINI) {
                turns.gemini(body);
            } else if (provider == Provider.OPENAI_RESPONSES) {
                turns.responses(body);
            } else {
                return unreadable(provider + " has no chat API to read");
            }
        } catch (RuntimeException e) {
            return unreadable("its body is not a " + provider + " request");
        }
        if (turns.unreadable != null) {
            return turns;
        }
        turns.finish();
        if (turns.turns.isEmpty() && turns.unknownShape == null && !turns.serverSideState) {
            return unreadable("its body holds no conversation");
        }
        return turns;
    }

    private static boolean isConverse(JsonNode messages) {
        for (JsonNode message : messages) {
            for (JsonNode block : message.path("content")) {
                return block.isObject() && !block.has("type");
            }
        }
        return false;
    }

    private void chat(JsonNode body, boolean ollama) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray()) {
            if (body.path("prompt").isTextual()) {
                // a text completion (or Ollama generate); Ollama's context carries an earlier exchange
                client("u:" + body.path("prompt").asText(), false);
                serverSideState = ollama && body.path("context").isArray() && body.path("context").size() > 0;
                return;
            }
            unreadable = "its body has no messages";
            return;
        }
        for (JsonNode message : messages) {
            String role = message.path("role").asText("");
            switch (role) {
                case "system":
                case "developer":
                    system(chatText(message.path("content")));
                    break;
                case "user":
                    client("u:" + chatText(message.path("content")), false);
                    break;
                case "assistant":
                    List<ToolUse> calls = new ArrayList<>();
                    for (JsonNode toolCall : message.path("tool_calls")) {
                        String type = toolCall.path("type").asText("function");
                        if ("function".equals(type)) {
                            calls.add(call(toolCall.path("function").path("name").asText(""), toolCall.path("function").path("arguments")));
                        } else if ("custom".equals(type)) {
                            calls.add(freeformCall(toolCall.path("custom").path("name").asText(""), toolCall.path("custom").path("input")));
                        } else {
                            unknown("a tool call of type " + type);
                        }
                    }
                    if (message.path("function_call").isObject()) {
                        calls.add(call(message.path("function_call").path("name").asText(""), message.path("function_call").path("arguments")));
                    }
                    model(calls);
                    break;
                case "tool":
                    client("t:" + message.path(ollama && !message.has("tool_call_id") ? "tool_name" : "tool_call_id").asText(""), true);
                    break;
                case "function":
                    client("f:" + message.path("name").asText(""), true);
                    break;
                default:
                    unknown("a message with role " + role);
                    break;
            }
        }
    }

    private static String chatText(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            String type = part.path("type").asText("");
            text.append("text".equals(type) || "input_text".equals(type) ? part.path("text").asText("") : "[" + type + "]");
        }
        return text.toString();
    }

    private void anthropic(JsonNode body) {
        systemBlocks(body.path("system"));
        JsonNode messages = body.path("messages");
        if (!messages.isArray()) {
            unreadable = "its body has no messages";
            return;
        }
        for (JsonNode message : messages) {
            String role = message.path("role").asText("");
            JsonNode content = message.path("content");
            if ("user".equals(role)) {
                if (content.isTextual()) {
                    client("u:" + content.asText(), false);
                    continue;
                }
                for (JsonNode block : content) {
                    String type = block.path("type").asText("");
                    if ("text".equals(type)) {
                        client("u:" + block.path("text").asText(""), false);
                    } else if ("tool_result".equals(type)) {
                        client("r:" + block.path("tool_use_id").asText(""), true);
                    } else if (ANTHROPIC_CONTENT.contains(type)) {
                        client("[" + type + "]", false);
                    } else {
                        unknown("a user content block of type " + type);
                    }
                }
            } else if ("assistant".equals(role)) {
                List<ToolUse> calls = new ArrayList<>();
                if (!content.isTextual()) {
                    for (JsonNode block : content) {
                        anthropicModelBlock(block, calls);
                    }
                }
                model(calls);
            } else {
                unknown("a message with role " + role);
            }
        }
    }

    /**
     * An Anthropic content block of the model's, in a request or a response: a call is added to {@code calls}.
     */
    void anthropicModelBlock(JsonNode block, List<ToolUse> calls) {
        String type = block.path("type").asText("");
        if (ANTHROPIC_CALLS.contains(type)) {
            calls.add(call(block.path("name").asText(""), block.path("input")));
        } else if (!ANTHROPIC_MODEL_CONTENT.contains(type) && !type.endsWith("_tool_result")) {
            unknown("a content block of type " + type);
        }
    }

    private void converse(JsonNode body) {
        systemBlocks(body.path("system"));
        for (JsonNode message : body.path("messages")) {
            String role = message.path("role").asText("");
            if ("user".equals(role)) {
                for (JsonNode block : message.path("content")) {
                    String kind = firstField(block);
                    if ("text".equals(kind)) {
                        client("u:" + block.path("text").asText(""), false);
                    } else if ("toolResult".equals(kind)) {
                        client("r:" + block.path("toolResult").path("toolUseId").asText(""), true);
                    } else if (CONVERSE_CLIENT_CONTENT.contains(kind)) {
                        client("[" + kind + "]", false);
                    } else {
                        unknown("a user content block " + kind);
                    }
                }
            } else if ("assistant".equals(role)) {
                List<ToolUse> calls = new ArrayList<>();
                for (JsonNode block : message.path("content")) {
                    converseModelBlock(block, calls);
                }
                model(calls);
            } else {
                unknown("a message with role " + role);
            }
        }
    }

    void converseModelBlock(JsonNode block, List<ToolUse> calls) {
        String kind = firstField(block);
        if ("toolUse".equals(kind)) {
            calls.add(call(block.path("toolUse").path("name").asText(""), block.path("toolUse").path("input")));
        } else if (!CONVERSE_MODEL_CONTENT.contains(kind)) {
            unknown("a content block " + kind);
        }
    }

    private static String firstField(JsonNode block) {
        Iterator<String> names = block.fieldNames();
        return names.hasNext() ? names.next() : "";
    }

    private void gemini(JsonNode body) {
        systemBlocks((body.has("systemInstruction") ? body.path("systemInstruction") : body.path("system_instruction")).path("parts"));
        JsonNode contents = body.path("contents");
        if (!contents.isArray()) {
            unreadable = "its body has no contents";
            return;
        }
        for (JsonNode content : contents) {
            String role = content.path("role").asText("user");
            if ("model".equals(role)) {
                List<ToolUse> calls = new ArrayList<>();
                for (JsonNode part : content.path("parts")) {
                    geminiModelPart(part, calls);
                }
                model(calls);
            } else if ("user".equals(role) || "function".equals(role) || "tool".equals(role)) {
                for (JsonNode part : content.path("parts")) {
                    if (part.has("functionResponse")) {
                        JsonNode response = part.path("functionResponse");
                        client("r:" + response.path("id").asText(response.path("name").asText("")), true);
                    } else if (part.has("text")) {
                        client("u:" + part.path("text").asText(""), false);
                    } else if (hasAny(part, GEMINI_CLIENT_PARTS)) {
                        client("[" + firstField(part) + "]", false);
                    } else {
                        unknown("a part " + firstField(part));
                    }
                }
            } else {
                unknown("a content with role " + role);
            }
        }
    }

    void geminiModelPart(JsonNode part, List<ToolUse> calls) {
        if (part.has("functionCall")) {
            calls.add(call(part.path("functionCall").path("name").asText(""), part.path("functionCall").path("args")));
        } else if (part.has("executableCode")) {
            calls.add(call("code_execution", part.path("executableCode")));
        } else if (!hasAny(part, GEMINI_MODEL_PARTS)) {
            unknown("a part " + firstField(part));
        }
    }

    private static boolean hasAny(JsonNode node, Set<String> fields) {
        for (String field : fields) {
            if (node.has(field)) {
                return true;
            }
        }
        return false;
    }

    private void responses(JsonNode body) {
        if (body.hasNonNull("previous_response_id")) {
            previousResponseId = body.path("previous_response_id").asText();
            serverSideState = true;
        }
        JsonNode conversation = body.path("conversation");
        if (conversation.isTextual() || conversation.isObject()) {
            conversationId = conversation.isTextual() ? conversation.asText() : conversation.path("id").asText("");
            serverSideState = true;
        }
        if (body.path("instructions").isTextual()) {
            system(body.path("instructions").asText());
        }
        JsonNode input = body.path("input");
        if (input.isTextual()) {
            client("u:" + input.asText(), false);
            return;
        }
        if (!input.isArray()) {
            if (!serverSideState) {
                unreadable = "its body has no input";
            }
            return;
        }
        for (JsonNode item : input) {
            String type = item.path("type").asText(item.has("role") ? "message" : "");
            if ("message".equals(type)) {
                String role = item.path("role").asText("user");
                if ("assistant".equals(role)) {
                    model(Collections.emptyList());
                } else if ("user".equals(role)) {
                    client("u:" + chatText(item.path("content")), false);
                } else if ("system".equals(role) || "developer".equals(role)) {
                    system(chatText(item.path("content")));
                } else {
                    unknown("a message with role " + role);
                }
            } else if (RESPONSES_OUTPUT_ITEMS.contains(type)) {
                client("r:" + item.path("call_id").asText(item.path("id").asText("")), true);
            } else if ("mcp_approval_response".equals(type)) {
                client("a:" + item.path("approval_request_id").asText(""), false);
            } else if ("item_reference".equals(type)) {
                unknown("an item_reference, whose item is not in the request");
            } else {
                List<ToolUse> calls = new ArrayList<>();
                if (responsesModelItem(item, calls)) {
                    model(calls);
                }
            }
        }
    }

    /**
     * An output item of the Responses API, in a request or a response: a call is added to {@code calls}. False for an
     * item of a type these rules do not know.
     */
    boolean responsesModelItem(JsonNode item, List<ToolUse> calls) {
        String type = item.path("type").asText("");
        String fixedName = RESPONSES_CALL_NAMES.get(type);
        if (fixedName != null) {
            String name = fixedName.isEmpty() ? item.path("name").asText("") : fixedName;
            switch (type) {
                case "function_call":
                case "mcp_call":
                    calls.add(call(name, item.path("arguments")));
                    break;
                case "custom_tool_call":
                    calls.add(freeformCall(name, item.path("input")));
                    break;
                case "apply_patch_call":
                    calls.add(call(name, item.path("operation")));
                    break;
                case "file_search_call":
                    calls.add(call(name, item.path("queries").isMissingNode() ? null : JsonNodeFactory.instance.objectNode().set("queries", item.path("queries"))));
                    break;
                case "code_interpreter_call":
                    calls.add(call(name, JsonNodeFactory.instance.objectNode().put("code", item.path("code").asText(""))));
                    break;
                case "image_generation_call":
                    calls.add(call(name, null));
                    break;
                default:
                    calls.add(call(name, item.path("action")));
                    break;
            }
            return true;
        }
        if (RESPONSES_MODEL_ITEMS.contains(type) || ("message".equals(type) && "assistant".equals(item.path("role").asText("assistant")))) {
            return true;
        }
        unknown("an item of type " + type);
        return false;
    }

    /**
     * A reader for one response's model items, sharing these rules.
     */
    static ModelTurns forResponse() {
        return new ModelTurns();
    }
}
