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

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Generated text for a completion that declares both {@code generate} and an
 * {@code outputSchema}: a schema-valid JSON document whose size is set by padding
 * one of its string fields with filler words.
 *
 * <p>The skeleton comes from {@link JsonSchemaResponseSynthesizer}. Each string in it is
 * probed with filler of every length named by a {@code minLength}/{@code maxLength} in the
 * schema, plus 1 and {@link #MAX_CHARS}, so the bounds of a length range are always probed
 * exactly. The field accepting the longest text is padded, always kept within its range.
 * A schema where no string accepts filler (e.g. {@code enum}, {@code pattern}) has no template.
 */
final class StructuredOutputTemplate {

    // filler words are at most 5 letters plus a space, so the longest sampled output fits
    private static final int MAX_CHARS = 6 * LlmCompletionGenerator.MAX_OUTPUT_TOKENS;
    private static final int CACHE_MAX = 64;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final MockServerLogger LOGGER = new MockServerLogger(StructuredOutputTemplate.class);
    // an empty Optional records an incompatible schema
    private static final Map<String, Optional<StructuredOutputTemplate>> CACHE = new ConcurrentHashMap<>();

    private final JsonNode skeleton;
    private final JsonPointer paddedField;
    private final int minChars;
    private final int maxChars;
    private final int overheadTokens;

    private StructuredOutputTemplate(JsonNode skeleton, JsonPointer paddedField, int minChars, int maxChars) {
        this.skeleton = skeleton;
        this.paddedField = paddedField;
        this.minChars = minChars;
        this.maxChars = maxChars;
        this.overheadTokens = TokenCounter.estimateTokens(render(skeleton, paddedField, "the")) - 1;
    }

    /**
     * The template for {@code schema}, or {@code null} when no string field in a
     * schema-valid document can carry generated text (or the schema cannot be used).
     */
    static StructuredOutputTemplate forSchema(String schema) {
        if (schema == null || schema.trim().isEmpty()) {
            return null;
        }
        Optional<StructuredOutputTemplate> cached = CACHE.get(schema);
        if (cached == null) {
            // built without holding a lock: a concurrent duplicate build is deterministic, so harmless
            cached = Optional.ofNullable(build(schema));
            if (CACHE.size() >= CACHE_MAX) {
                Iterator<String> keys = CACHE.keySet().iterator();
                if (keys.hasNext()) {
                    CACHE.remove(keys.next());
                }
            }
            CACHE.put(schema, cached);
        }
        return cached.orElse(null);
    }

    private static StructuredOutputTemplate build(String schema) {
        try {
            String synthesized = new JsonSchemaResponseSynthesizer(LOGGER).synthesizeResponse(schema);
            if (synthesized == null) {
                return null;
            }
            JsonNode skeleton = MAPPER.readTree(synthesized);
            JsonSchemaValidator validator = new JsonSchemaValidator(LOGGER, schema);
            List<String[]> probes = new ArrayList<>();
            for (int length : probeLengths(MAPPER.readTree(schema))) {
                probes.add(distinctProbes(length));
            }
            List<JsonPointer> fields = new ArrayList<>();
            collectStringFields(skeleton, JsonPointer.empty(), fields);
            StructuredOutputTemplate best = null;
            for (JsonPointer field : fields) {
                int min = 0;
                int max = 0;
                // probes are in ascending length order
                for (String[] probesOfOneLength : probes) {
                    if (allValid(validator, skeleton, field, probesOfOneLength)) {
                        int length = probesOfOneLength[0].length();
                        min = min == 0 ? length : min;
                        max = length;
                    }
                }
                if (max > 0 && (best == null || max > best.maxChars)) {
                    best = new StructuredOutputTemplate(skeleton, field, min, max);
                }
            }
            return best;
        } catch (Exception e) {
            // an unusable schema (malformed, unresolvable $ref, ...) is simply incompatible
            return null;
        }
    }

    /**
     * Two different filler strings of exactly {@code length} characters: a field accepting
     * both accepts filler content in general, not just one value such as an enum's "a".
     */
    private static String[] distinctProbes(int length) {
        String first = fillerWithin(length / 2 + 1, length, length, new Random(0));
        String second = first;
        for (long seed = 1; second.equals(first); seed++) {
            second = fillerWithin(length / 2 + 1, length, length, new Random(seed));
        }
        return new String[]{first, second};
    }

    private static boolean allValid(JsonSchemaValidator validator, JsonNode skeleton, JsonPointer field, String[] values) {
        for (String value : values) {
            String error = validator.isValid(render(skeleton, field, value), false);
            if (error != null && !error.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** 1, {@link #MAX_CHARS} and every numeric minLength/maxLength in the schema, clamped to that range. */
    private static SortedSet<Integer> probeLengths(JsonNode schema) {
        SortedSet<Integer> lengths = new TreeSet<>();
        lengths.add(1);
        lengths.add(MAX_CHARS);
        collectLengthKeywords(schema, lengths);
        return lengths;
    }

    private static void collectLengthKeywords(JsonNode node, SortedSet<Integer> out) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                boolean lengthKeyword = "minLength".equals(field.getKey()) || "maxLength".equals(field.getKey());
                if (lengthKeyword && field.getValue().isNumber()) {
                    out.add((int) Math.max(1, Math.min(MAX_CHARS, field.getValue().asLong())));
                } else {
                    collectLengthKeywords(field.getValue(), out);
                }
            }
        } else if (node.isArray()) {
            node.forEach(element -> collectLengthKeywords(element, out));
        }
    }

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
     * A schema-valid document of roughly {@code targetTokens} tokens; fewer or more when
     * the padded field's length range cannot hold that many.
     */
    String render(int targetTokens, Random random) {
        int words = Math.max(1, targetTokens - overheadTokens);
        return render(skeleton, paddedField, fillerWithin(words, minChars, maxChars, random));
    }

    /** {@code words} filler words, extended or cut so the length is within {@code [minChars, maxChars]}. */
    static String fillerWithin(int words, int minChars, int maxChars, Random random) {
        StringBuilder text = new StringBuilder(LlmCompletionGenerator.fillerText(Math.max(1, words), random));
        while (text.length() < minChars) {
            text.append(' ').append(LlmCompletionGenerator.fillerText(1, random));
        }
        if (text.length() > maxChars) {
            int lastSpace = text.lastIndexOf(" ", maxChars);
            // cut at a word boundary when that stays in range, otherwise mid-word
            text.setLength(lastSpace >= minChars ? lastSpace : maxChars);
        }
        return text.toString();
    }

    private static String render(JsonNode skeleton, JsonPointer field, String value) {
        try {
            if (field.matches()) {
                // the whole document is a string
                return MAPPER.writeValueAsString(TextNode.valueOf(value));
            }
            JsonNode copy = skeleton.deepCopy();
            JsonNode parent = copy.at(field.head());
            if (parent instanceof ObjectNode) {
                ((ObjectNode) parent).put(field.last().getMatchingProperty(), value);
            } else {
                ((ArrayNode) parent).set(field.last().getMatchingIndex(), TextNode.valueOf(value));
            }
            return MAPPER.writeValueAsString(copy);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
