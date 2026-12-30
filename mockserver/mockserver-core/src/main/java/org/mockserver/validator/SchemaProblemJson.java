package org.mockserver.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The {@code schemaProblems} JSON that the explain endpoints, MCP and the dashboard read: one object per
 * {@link SchemaProblem}, with each field the problem has and none it lacks.
 */
public final class SchemaProblemJson {

    public static final String FIELD = "schemaProblems";

    private SchemaProblemJson() {
    }

    /**
     * {@code problems} as JSON, each text field passed through {@code scrub}, which hides recorded secrets.
     */
    public static ArrayNode toJson(ObjectMapper objectMapper, List<SchemaProblem> problems, UnaryOperator<String> scrub) {
        ArrayNode array = objectMapper.createArrayNode();
        for (SchemaProblem problem : problems) {
            ObjectNode node = array.addObject();
            node.put("kind", problem.getKind().name());
            if (problem.getSchemaType() != null) {
                node.put("schemaType", problem.getSchemaType().name());
            }
            putIfNotNull(node, "keyword", problem.getKeyword(), scrub);
            putIfNotNull(node, "location", problem.getLocation(), scrub);
            putIfNotNull(node, "pointer", problem.getPointer(), scrub);
            putIfNotNull(node, "expected", problem.getExpected(), scrub);
            putIfNotNull(node, "found", problem.getFound(), scrub);
            putIfNotNull(node, "branch", problem.getBranch(), scrub);
            putIfNotNull(node, "message", problem.getMessage(), scrub);
            putIfNotNull(node, "hint", problem.getHint(), scrub);
        }
        return array;
    }

    /**
     * Adds {@code schemaProblems} to {@code result}: for each field name, like {@code differences}, the problems that
     * explain its differences; adds nothing when no field has any.
     */
    public static void addTo(ObjectMapper objectMapper, ObjectNode result, Map<String, List<SchemaProblem>> problemsByField, UnaryOperator<String> scrub) {
        ObjectNode byField = null;
        for (Map.Entry<String, List<SchemaProblem>> entry : problemsByField.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                if (byField == null) {
                    byField = objectMapper.createObjectNode();
                }
                byField.set(entry.getKey(), toJson(objectMapper, entry.getValue(), scrub));
            }
        }
        if (byField != null) {
            result.set(FIELD, byField);
        }
    }

    /**
     * The problems in a {@code schemaProblems} array, skipping any entry without a known {@code kind} or a
     * {@code message}; for a consumer, such as an MCP tool, that reads a result the server built.
     */
    public static List<SchemaProblem> fromJson(JsonNode array) {
        return read(array, false);
    }

    /**
     * The problems in a {@code schemaProblems} array as a newer server may send them, for a client: every entry is
     * kept, an unknown {@code kind} read as {@code OTHER}, an unknown {@code schemaType} as none and a missing
     * {@code message} as empty.
     */
    public static List<SchemaProblem> fromJsonAsSent(JsonNode array) {
        return read(array, true);
    }

    private static List<SchemaProblem> read(JsonNode array, boolean asSent) {
        List<SchemaProblem> problems = new ArrayList<>();
        if (array == null || !array.isArray()) {
            return problems;
        }
        for (JsonNode node : array) {
            SchemaProblem.Kind kind = kind(node.path("kind").asText(null));
            String message = text(node, "message");
            if (asSent) {
                kind = kind == null ? SchemaProblem.Kind.OTHER : kind;
                message = message == null ? "" : message;
            } else if (kind == null || message == null) {
                continue;
            }
            SchemaProblem.Builder builder = SchemaProblem.problem(kind, message)
                .keyword(text(node, "keyword"))
                .location(text(node, "location"))
                .pointer(text(node, "pointer"))
                .expected(text(node, "expected"))
                .found(text(node, "found"))
                .branch(text(node, "branch"), 0)
                .hint(text(node, "hint"));
            String schemaType = text(node, "schemaType");
            if (SchemaProblem.SchemaType.XML_SCHEMA.name().equals(schemaType)) {
                builder.schemaType(SchemaProblem.SchemaType.XML_SCHEMA);
            } else if (asSent && !SchemaProblem.SchemaType.JSON_SCHEMA.name().equals(schemaType)) {
                builder.schemaType(null);
            }
            problems.add(builder.build());
        }
        return problems;
    }

    private static SchemaProblem.Kind kind(String name) {
        if (name == null) {
            return null;
        }
        for (SchemaProblem.Kind kind : SchemaProblem.Kind.values()) {
            if (kind.name().equals(name)) {
                return kind;
            }
        }
        return null;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static void putIfNotNull(ObjectNode node, String name, String value, UnaryOperator<String> scrub) {
        if (value != null) {
            node.put(name, scrub.apply(value));
        }
    }
}
