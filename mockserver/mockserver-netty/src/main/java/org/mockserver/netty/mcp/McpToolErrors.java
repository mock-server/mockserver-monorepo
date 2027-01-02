package org.mockserver.netty.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.mockserver.error.ArgumentProblems;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemJson;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * MCP tool and JSON-RPC errors in MockServer's error format: {@code kind}, {@code problems} located in the tool's own
 * argument names, {@code fix} and {@code docs}, beside the {@code error: true} and {@code message} MCP tool errors have
 * always had, whose wording is kept so callers matching on it still work. The plain-text {@code text} form is not
 * added: MCP carries JSON.
 */
final class McpToolErrors {

    /** Where a tool's error is, as a JSONPath into its arguments, when its message does not open with it; removed once read. */
    static final String LOCATION_FIELD = "_location";

    /** The provenance of third-party text an error quotes, for a tool whose results otherwise carry none; removed once read. */
    static final String UNTRUSTED_SOURCE_FIELD = "_untrustedSource";

    private static final String TOOLS_LIST = "tools/list gives each argument's schema";

    private McpToolErrors() {
    }

    /**
     * {@code result}, a tool's error, completed in the error format: the problem its message describes located at the
     * argument it names (one of {@code arguments}), its kind, a fix naming the tool, and the docs link. Fields it already
     * has are kept. A tool result that is not an error is returned as it is.
     */
    static JsonNode finish(ObjectMapper objectMapper, String tool, Set<String> arguments, JsonNode result) {
        if (!(result instanceof ObjectNode) || !result.path("error").asBoolean(false)) {
            return result;
        }
        ObjectNode error = (ObjectNode) result;
        JsonNode location = error.remove(LOCATION_FIELD);
        if (error.has("kind")) {
            return error;
        }
        String message = error.path("message").asText("");
        List<SchemaProblem> problems = new ArrayList<>();
        if (error.has("unknownParameters")) {
            String within = location != null ? location.asText() : "$";
            for (JsonNode unknown : error.path("unknownParameters")) {
                String suggestion = error.path("suggestions").path(unknown.asText()).asText(null);
                String at = org.mockserver.error.RequestErrors.child(within, unknown.asText());
                problems.add(SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, "is not an argument of " + tool)
                    .location(at).pointer(org.mockserver.error.RequestErrors.pointer(at))
                    .hint(suggestion != null ? "did you mean \"" + suggestion + "\"?" : "remove it; the arguments are " + String.join(", ", names(error.path("acceptedParameters"))))
                    .build());
            }
        } else if (error.has("supported")) {
            problems.add(SchemaProblem.problem(SchemaProblem.Kind.ENUM, "is not a provider MockServer has a codec for")
                .location("$.provider").pointer("/provider")
                .expected(String.join(", ", names(error.path("supported"))))
                .build());
        } else if (location != null) {
            problems.add(ArgumentProblems.problemAt(location.asText(), message));
        } else {
            problems.add(ArgumentProblems.problem(message, arguments));
        }
        String fix = error.path("fix").asText(null);
        if (fix == null) {
            String at = problems.size() == 1 ? problems.get(0).getLocation() : null;
            fix = (at != null ? "correct " + at : "correct the arguments") + " and call " + tool + " again; " + TOOLS_LIST;
        }
        MockServerError built = MockServerError.error(ErrorKind.INVALID_REQUEST, message).problems(problems).fix(fix).build();
        return rebuild(objectMapper, error, built);
    }

    /**
     * {@code error}, marked as quoting third-party text from {@code source}, so the result carries the untrusted-content
     * notice even though the tool's results otherwise do not.
     */
    static ObjectNode untrusted(ObjectNode error, String source) {
        error.put(UNTRUSTED_SOURCE_FIELD, source);
        return error;
    }

    /**
     * A tool error for {@code error}, whose {@code message} is {@code message}.
     */
    static ObjectNode toolError(ObjectMapper objectMapper, MockServerError error, String message) {
        return rebuild(objectMapper, plain(objectMapper, message), error);
    }

    /**
     * A tool error with only its {@code message}, as the tools that read a file or URL still answer; every other tool's
     * is completed by {@link #finish} before it is sent.
     */
    static ObjectNode plain(ObjectMapper objectMapper, String message) {
        ObjectNode node = objectMapper.createObjectNode();
        setError(node, BooleanNode.TRUE);
        node.put("message", message);
        return node;
    }

    /**
     * A resource that could not be read: its {@code error} is the message, as resources have always had it, with the
     * error format's fields beside it.
     */
    static ObjectNode resourceError(ObjectMapper objectMapper, MockServerError error) {
        ObjectNode node = objectMapper.createObjectNode();
        setError(node, TextNode.valueOf(error.getMessage()));
        node.put("message", error.getMessage());
        writeFields(objectMapper, node, error);
        return node;
    }

    // MCP's own error shape: a tool error is marked error: true, a resource's error is its message
    private static void setError(ObjectNode node, JsonNode value) {
        node.set("error", value);
    }

    /**
     * {@code original}, a tool error, with {@code error}'s kind, problems, fix and docs; its other fields are kept.
     */
    static ObjectNode withError(ObjectMapper objectMapper, ObjectNode original, MockServerError error) {
        return rebuild(objectMapper, original, error);
    }

    /**
     * The {@code data} of a JSON-RPC error: {@code error}'s kind, problems, fix, docs and correlation id, so a client can
     * act on a protocol error as on a tool's, while the error object stays valid JSON-RPC.
     */
    static ObjectNode data(ObjectMapper objectMapper, MockServerError error) {
        ObjectNode data = objectMapper.createObjectNode();
        writeFields(objectMapper, data, error);
        return data;
    }

    // error, message, kind, problems, fix, example, excerpt, then the node's other fields, then docs and correlationId
    private static ObjectNode rebuild(ObjectMapper objectMapper, ObjectNode original, MockServerError error) {
        ObjectNode node = objectMapper.createObjectNode();
        setError(node, BooleanNode.TRUE);
        node.set("message", original.get("message"));
        node.put("kind", error.getKind().name());
        if (!error.getProblems().isEmpty()) {
            node.set("problems", SchemaProblemJson.toJson(objectMapper, error.getProblems(), UnaryOperator.identity()));
        }
        if (error.getProblemsNotShown() > 0) {
            node.put("problemsNotShown", error.getProblemsNotShown());
        }
        if (error.getFix() != null) {
            node.put("fix", error.getFix());
        }
        if (original.has("example")) {
            node.set("example", original.get("example"));
        } else if (error.getExample() != null) {
            node.set("example", exampleNode(objectMapper, error.getExample()));
        }
        if (error.getExcerpt() != null) {
            node.put("excerpt", error.getExcerpt());
        }
        for (Iterator<Map.Entry<String, JsonNode>> fields = original.fields(); fields.hasNext(); ) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!node.has(field.getKey()) && !field.getKey().equals("fix")) {
                node.set(field.getKey(), field.getValue());
            }
        }
        node.put("docs", error.getKind().docs());
        if (error.getCorrelationId() != null) {
            node.put("correlationId", error.getCorrelationId());
        }
        return node;
    }

    private static void writeFields(ObjectMapper objectMapper, ObjectNode node, MockServerError error) {
        node.put("kind", error.getKind().name());
        if (!error.getProblems().isEmpty()) {
            node.set("problems", SchemaProblemJson.toJson(objectMapper, error.getProblems(), UnaryOperator.identity()));
        }
        if (error.getFix() != null) {
            node.put("fix", error.getFix());
        }
        if (error.getExcerpt() != null) {
            node.put("excerpt", error.getExcerpt());
        }
        node.put("docs", error.getKind().docs());
        if (error.getCorrelationId() != null) {
            node.put("correlationId", error.getCorrelationId());
        }
    }

    // a corrected call is JSON arguments when it parses as JSON, else its text
    private static JsonNode exampleNode(ObjectMapper objectMapper, String example) {
        try {
            return objectMapper.readTree(example);
        } catch (JsonProcessingException notJson) {
            return objectMapper.getNodeFactory().textNode(example);
        }
    }

    private static List<String> names(JsonNode array) {
        List<String> names = new ArrayList<>();
        if (array instanceof ArrayNode) {
            array.forEach(name -> names.add(name.asText()));
        }
        return names;
    }
}
