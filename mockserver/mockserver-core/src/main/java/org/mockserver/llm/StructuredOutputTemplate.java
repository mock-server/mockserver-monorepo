package org.mockserver.llm;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.JsonSchemaResponseSynthesizer;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * Generated text for a completion that declares both {@code generate} and an
 * {@code outputSchema}: a schema-valid JSON document whose size is set by padding
 * one of its string fields with filler words.
 *
 * <p>The JSON skeleton comes from {@link JsonSchemaResponseSynthesizer}. The padded
 * field is the first string in the skeleton (depth-first) that still validates when
 * it holds free text, so fields constrained by {@code enum}, {@code format},
 * {@code pattern} or a small {@code maxLength} are skipped. A schema with no such
 * field has no template, and the expectation is rejected when it is created.
 */
final class StructuredOutputTemplate {

    /** Words used to check a candidate field accepts free text of a realistic length. */
    private static final int PROBE_WORDS = 64;

    /** Bound on the per-schema cache; expectations rarely use more than a few schemas. */
    private static final int CACHE_MAX = 64;

    /** Compact (non-indented) writer, so the padding is the only part that grows. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final MockServerLogger LOGGER = new MockServerLogger(StructuredOutputTemplate.class);

    /** Templates by schema string; an empty Optional records an incompatible schema. */
    private static final Map<String, Optional<StructuredOutputTemplate>> CACHE =
        Collections.synchronizedMap(new LinkedHashMap<String, Optional<StructuredOutputTemplate>>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Optional<StructuredOutputTemplate>> eldest) {
                return size() > CACHE_MAX;
            }
        });

    private final JsonNode skeleton;
    private final JsonPointer paddedField;
    /** Tokens the JSON around the padded field costs, so padding can hit a target total. */
    private final int overheadTokens;

    private StructuredOutputTemplate(JsonNode skeleton, JsonPointer paddedField) throws JsonProcessingException {
        this.skeleton = skeleton;
        this.paddedField = paddedField;
        this.overheadTokens = TokenCounter.estimateTokens(render("the")) - 1;
    }

    /**
     * The template for {@code schema}, or {@code null} when no string field in a
     * schema-valid document can carry generated text (or the schema cannot be used).
     */
    static StructuredOutputTemplate forSchema(String schema) {
        if (schema == null || schema.trim().isEmpty()) {
            return null;
        }
        // computeIfAbsent on a synchronizedMap locks the map, so each schema is built once
        return CACHE.computeIfAbsent(schema, s -> Optional.ofNullable(build(s))).orElse(null);
    }

    private static StructuredOutputTemplate build(String schema) {
        try {
            String synthesized = new JsonSchemaResponseSynthesizer(LOGGER).synthesizeResponse(schema);
            if (synthesized == null) {
                return null;
            }
            JsonNode skeleton = MAPPER.readTree(synthesized);
            JsonSchemaValidator validator = new JsonSchemaValidator(LOGGER, schema);
            String probe = LlmCompletionGenerator.fillerText(PROBE_WORDS, new Random(0));
            List<JsonPointer> candidates = new ArrayList<>();
            collectStringFields(skeleton, JsonPointer.empty(), candidates);
            for (JsonPointer candidate : candidates) {
                StructuredOutputTemplate template = new StructuredOutputTemplate(skeleton, candidate);
                String error = validator.isValid(template.render(probe), false);
                if (error == null || error.isEmpty()) {
                    return template;
                }
            }
            return null;
        } catch (Throwable throwable) {
            // an unusable schema (malformed, unresolvable $ref, ...) is simply incompatible
            return null;
        }
    }

    /** Collects the JSON pointer of every string value in {@code node}, depth-first. */
    private static void collectStringFields(JsonNode node, JsonPointer at, List<JsonPointer> out) {
        if (node.isTextual()) {
            out.add(at);
        } else if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                collectStringFields(field.getValue(), at.appendProperty(field.getKey()), out);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectStringFields(node.get(i), at.appendIndex(i), out);
            }
        }
    }

    /**
     * A schema-valid document of roughly {@code targetTokens} tokens. When the JSON
     * around the padded field already exceeds the target, the field holds one word.
     */
    String render(int targetTokens, Random random) throws JsonProcessingException {
        int words = Math.max(1, targetTokens - overheadTokens);
        return render(LlmCompletionGenerator.fillerText(words, random));
    }

    /** The skeleton with the padded field set to {@code value}, as compact JSON. */
    private String render(String value) throws JsonProcessingException {
        if (paddedField.matches()) {
            // the whole document is a string
            return MAPPER.writeValueAsString(TextNode.valueOf(value));
        }
        JsonNode copy = skeleton.deepCopy();
        JsonNode parent = copy.at(paddedField.head());
        if (parent instanceof ObjectNode) {
            ((ObjectNode) parent).put(paddedField.last().getMatchingProperty(), value);
        } else {
            ((ArrayNode) parent).set(paddedField.last().getMatchingIndex(), TextNode.valueOf(value));
        }
        return MAPPER.writeValueAsString(copy);
    }
}
