package org.mockserver.async;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.async.asyncapi.AsyncApiChannel;
import org.mockserver.async.asyncapi.AsyncApiMessage;
import org.mockserver.async.asyncapi.AsyncApiSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Generates example JSON payloads for each channel in an {@link AsyncApiSpec}.
 * <p>
 * Uses the following precedence for each channel:
 * <ol>
 *     <li>The first explicit example from the spec</li>
 *     <li>A schema-aware example synthesized from the JSON Schema payload, honouring
 *         {@code default}, {@code enum}, {@code const}, {@code minimum}/{@code maximum},
 *         {@code exclusiveMinimum}/{@code exclusiveMaximum}, {@code minLength}/{@code maxLength},
 *         {@code minItems}/{@code maxItems}, {@code format}, a simple hint for {@code pattern} and local
 *         {@code $ref}s</li>
 *     <li>An empty JSON object {@code {}} as a last-resort fallback</li>
 * </ol>
 * Synthesis is bounded: a schema that would need more than {@link #MAX_SYNTHESIZED_ARRAY_ITEMS} array items,
 * {@link #MAX_SYNTHESIZED_STRING_LENGTH} characters in one string, {@link #MAX_SYNTHESIZED_NODES} values,
 * {@link #MAX_SYNTHESIZED_CHARACTERS} characters in all or {@link #MAX_SCHEMA_DEPTH} levels of nesting is refused
 * with an {@link IllegalArgumentException} naming the limit. All the examples built with one {@link Budget} share
 * {@link #MAX_SPEC_SYNTHESIZED_NODES} values and {@link #MAX_SPEC_SYNTHESIZED_CHARACTERS} characters, so a spec cannot
 * multiply the per-example limits by its number of messages. Each distinct {@code $ref} an example resolves counts its
 * length toward the character limits. A {@code $ref} that refers back to a schema already being
 * synthesized is left out rather than followed. A schema's {@code pattern} is never run: its hint is used unchecked.
 * Messages that share an explicit example, as messages that {@code $ref} one message do, share one serialised copy
 * of it among the examples built with one {@link Budget}; each use of it after the first counts its length toward
 * {@link #MAX_SPEC_SYNTHESIZED_CHARACTERS}, since each is published, or returned, again.
 */
public class MessageExampleGenerator {

    private static final Logger LOG = LoggerFactory.getLogger(MessageExampleGenerator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Most items one synthesized array may hold. */
    public static final int MAX_SYNTHESIZED_ARRAY_ITEMS = 1_000;
    /** Longest single string a schema's {@code minLength} may ask for. */
    public static final int MAX_SYNTHESIZED_STRING_LENGTH = 65_536;
    /** Most JSON values (objects, arrays and scalars) one synthesized example may contain. */
    public static final int MAX_SYNTHESIZED_NODES = 100_000;
    /** Most characters, in strings and property names, one synthesized example may contain; the same limit as OpenAPI examples. */
    public static final int MAX_SYNTHESIZED_CHARACTERS = 1_000_000;
    /** Deepest nesting of schemas, counting each {@code $ref} followed, that synthesis will descend. */
    public static final int MAX_SCHEMA_DEPTH = 64;

    /** Most JSON values all the examples built with one {@link Budget} may contain together. */
    public static final int MAX_SPEC_SYNTHESIZED_NODES = 10 * MAX_SYNTHESIZED_NODES;
    /** Most characters all the examples built with one {@link Budget} may contain together. */
    public static final long MAX_SPEC_SYNTHESIZED_CHARACTERS = 10L * MAX_SYNTHESIZED_CHARACTERS;

    private static final int MAX_PATH_LENGTH_IN_MESSAGE = 200;

    /**
     * What all the examples built for one spec may use together. Pass the same budget to every
     * {@code generateExample} call made for one request; the overloads without one start a fresh budget.
     */
    public static final class Budget {
        private long nodes;
        private long characters;
        private final Map<JsonNode, String> serialisedExamples = new IdentityHashMap<>();
        private final Consumer<String> warnings;
        private int serialisationFailures;

        public Budget() {
            this(LOG::warn);
        }

        /** Package-private for tests: {@code warnings} receives the serialisation warnings. */
        Budget(Consumer<String> warnings) {
            this.warnings = warnings;
        }

        private void serialisationFailed(String example, String subject, Exception e) {
            serialisationFailures++;
            if (serialisationFailures <= MAX_LOGGED_SERIALISATION_FAILURES) {
                warnings.accept("Failed to serialize " + example + " for " + subject + ": " + ReportedText.cut(e.getMessage(), 100));
            } else if (serialisationFailures == MAX_LOGGED_SERIALISATION_FAILURES + 1) {
                warnings.accept("More examples of this spec fail to serialize, not logged"
                    + " (MessageExampleGenerator.MAX_LOGGED_SERIALISATION_FAILURES)");
            }
        }
    }

    /** Serialisation failures logged one by one per {@link Budget}, so per spec load. */
    static final int MAX_LOGGED_SERIALISATION_FAILURES = 10;

    /**
     * Generate example payloads for all channels in the spec.
     *
     * @return a map from channel name to JSON string payload
     */
    public Map<String, String> generateExamples(AsyncApiSpec spec) {
        Budget budget = new Budget();
        Map<String, String> result = new LinkedHashMap<>();
        for (AsyncApiChannel channel : spec.getChannels()) {
            result.put(channel.getName(), generateExample(channel, budget));
        }
        return result;
    }

    /**
     * Generate the example payload of every message of every channel in the spec, sharing one {@link Budget}.
     *
     * @return the payloads, keyed by message identity
     * @throws IllegalArgumentException if synthesis would exceed a synthesis limit
     */
    public Map<AsyncApiMessage, String> generateMessageExamples(AsyncApiSpec spec) {
        Budget budget = new Budget();
        Map<AsyncApiMessage, String> result = new IdentityHashMap<>();
        for (AsyncApiChannel channel : spec.getChannels()) {
            for (AsyncApiMessage message : channel.getMessages()) {
                result.put(message, generateExample(message, budget));
            }
        }
        return result;
    }

    /**
     * Generate an example payload for a single channel.
     * Uses the channel's first message's examples and schema (backward compatible).
     *
     * @throws IllegalArgumentException if synthesizing from the schema would exceed a synthesis limit
     */
    public String generateExample(AsyncApiChannel channel) {
        return generateExample(channel, new Budget());
    }

    /**
     * Generate an example payload for a single channel, charging synthesis to {@code budget}.
     *
     * @throws IllegalArgumentException if synthesizing from the schema would exceed a synthesis limit
     */
    public String generateExample(AsyncApiChannel channel, Budget budget) {
        return generate(channel.getPayloadExamples(), channel.getPayloadSchema(), "channel '" + ReportedText.name(channel.getName()) + "'", budget);
    }

    /**
     * Generate an example payload for a single {@link AsyncApiMessage}.
     * Follows the same precedence as {@link #generateExample(AsyncApiChannel)}:
     * explicit example first, then schema synthesis, then empty object fallback.
     *
     * @throws IllegalArgumentException if synthesizing from the schema would exceed a synthesis limit
     */
    public String generateExample(AsyncApiMessage message) {
        return generateExample(message, new Budget());
    }

    /**
     * Generate an example payload for a single {@link AsyncApiMessage}, charging synthesis to {@code budget}.
     *
     * @throws IllegalArgumentException if synthesizing from the schema would exceed a synthesis limit
     */
    public String generateExample(AsyncApiMessage message, Budget budget) {
        String subject = message.getName() != null ? "message '" + ReportedText.name(message.getName()) + "'" : "message";
        return generate(message.getPayloadExamples(), message.getPayloadSchema(), subject, budget);
    }

    /**
     * The first explicit example of {@code message}, serialised, or null when it has none or it cannot be serialised.
     * Messages with the same example node share the string returned for {@code budget}.
     */
    public String explicitExample(AsyncApiMessage message, Budget budget) {
        List<JsonNode> examples = message.getPayloadExamples();
        if (examples.isEmpty()) {
            return null;
        }
        String subject = message.getName() != null ? "message '" + ReportedText.name(message.getName()) + "'" : "message";
        return serialisedExample(examples.get(0), subject, budget, false);
    }

    private static String serialisedExample(JsonNode example, String subject, Budget budget, boolean chargeReuse) {
        String known = budget.serialisedExamples.get(example);
        if (known == null) {
            try {
                known = MAPPER.writeValueAsString(example);
            } catch (Exception e) {
                budget.serialisationFailed("payload example", subject, e);
                return null;
            }
            budget.serialisedExamples.put(example, known);
        } else if (chargeReuse) {
            budget.characters += known.length();
            if (budget.characters > MAX_SPEC_SYNTHESIZED_CHARACTERS) {
                throw new IllegalArgumentException("Cannot use the explicit example of " + subject + ": the examples for"
                    + " this spec would contain more than " + MAX_SPEC_SYNTHESIZED_CHARACTERS + " characters in all,"
                    + " counting an explicit example shared by several messages once for each message after the first"
                    + " (MessageExampleGenerator.MAX_SPEC_SYNTHESIZED_CHARACTERS); give the messages smaller examples");
            }
        }
        return known;
    }

    private String generate(List<JsonNode> examples, JsonNode schema, String subject, Budget budget) {
        // 1. Try explicit example
        if (!examples.isEmpty()) {
            String explicit = serialisedExample(examples.get(0), subject, budget, true);
            if (explicit != null) {
                return explicit;
            }
        }

        // 2. Try synthesizing from schema (schema-aware)
        if (schema != null) {
            JsonNode synthesized = synthesize(schema, subject, budget);
            if (synthesized != null) {
                try {
                    return MAPPER.writeValueAsString(synthesized);
                } catch (Exception e) {
                    budget.serialisationFailed("synthesized example", subject, e);
                }
            }
        }

        // 3. Fallback: empty object
        return "{}";
    }

    /**
     * Synthesize a JSON value from a JSON Schema node. Local {@code $ref}s ({@code #/...}) resolve against
     * {@code schema} itself, which {@code AsyncApiParser} makes self-contained.
     *
     * @throws IllegalArgumentException if the value would exceed a synthesis limit
     */
    JsonNode synthesizeFromSchema(JsonNode schema) {
        return synthesize(schema, "schema", new Budget());
    }

    private JsonNode synthesize(JsonNode schema, String subject, Budget budget) {
        if (schema == null) {
            return null;
        }
        return new Synthesis(schema, subject, budget).synthesize(schema, 0);
    }

    private static final class Synthesis {
        private final JsonNode root;
        private final String subject;
        private final Budget budget;
        private final Set<String> refsInProgress = new HashSet<>();
        // each $ref is resolved once per example, however many times the schema reaches it
        private final Map<String, JsonNode> resolvedRefs = new HashMap<>();
        // segments of the JSON path being built, rendered only when a limit is reported
        private final Deque<String> path = new ArrayDeque<>();
        private int nodes;
        private long characters;

        private Synthesis(JsonNode root, String subject, Budget budget) {
            this.root = root;
            this.subject = subject;
            this.budget = budget;
        }

        JsonNode synthesize(JsonNode schema, int depth) {
            if (depth > MAX_SCHEMA_DEPTH) {
                throw limit("schemas nest deeper than " + MAX_SCHEMA_DEPTH + " levels", "MAX_SCHEMA_DEPTH");
            }

            JsonNode ref = schema.get("$ref");
            if (ref != null && ref.isTextual()) {
                return synthesizeRef(ref.asText(), depth);
            }

            // If there is a default value, use it
            JsonNode defaultValue = schema.get("default");
            if (defaultValue != null) {
                return charge(defaultValue.deepCopy());
            }

            // If there is an enum, use the first value
            JsonNode enumNode = schema.get("enum");
            if (enumNode != null && enumNode.isArray() && enumNode.size() > 0) {
                return charge(enumNode.get(0).deepCopy());
            }

            // If there is a const, use it
            JsonNode constNode = schema.get("const");
            if (constNode != null) {
                return charge(constNode.deepCopy());
            }

            String type = textOrNull(schema, "type");
            if (type == null) {
                // If there are properties, assume object
                if (schema.has("properties")) {
                    type = "object";
                } else {
                    return charge(MAPPER.createObjectNode());
                }
            }

            switch (type) {
                case "object":
                    return synthesizeObject(schema, depth);
                case "array":
                    return synthesizeArray(schema, depth);
                case "string":
                    return charge(MAPPER.getNodeFactory().textNode(synthesizeString(schema)));
                case "integer":
                    return charge(synthesizeInteger(schema));
                case "number":
                    return charge(synthesizeNumber(schema));
                case "boolean":
                    return charge(MAPPER.getNodeFactory().booleanNode(false));
                case "null":
                    return charge(MAPPER.getNodeFactory().nullNode());
                default:
                    return charge(MAPPER.createObjectNode());
            }
        }

        private JsonNode synthesizeRef(String ref, int depth) {
            if (!ref.startsWith("#")) {
                // a reference to another document is not followed
                return charge(MAPPER.createObjectNode());
            }
            if (refsInProgress.contains(ref)) {
                // recursive schema: leave this value out rather than expand it forever
                return null;
            }
            JsonNode target = resolvedRefs.get(ref);
            if (target == null) {
                // resolving walks the whole pointer, so it costs the reference's length in characters
                addCharacters(ref.length());
                try {
                    target = root.at(JsonPointer.compile(ref.substring(1)));
                } catch (IllegalArgumentException e) {
                    target = MissingNode.getInstance();
                }
                resolvedRefs.put(ref, target);
            }
            if (target.isMissingNode() || !target.isObject()) {
                LOG.debug("Could not resolve $ref '{}' while synthesizing an example for {}", ReportedText.cut(ref, 100), subject);
                return charge(MAPPER.createObjectNode());
            }
            refsInProgress.add(ref);
            try {
                return synthesize(target, depth + 1);
            } finally {
                refsInProgress.remove(ref);
            }
        }

        private JsonNode synthesizeObject(JsonNode schema, int depth) {
            ObjectNode result = charge(MAPPER.createObjectNode());
            JsonNode properties = schema.get("properties");
            if (properties != null && properties.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = properties.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    path.push(entry.getKey());
                    try {
                        addCharacters(entry.getKey().length());
                        JsonNode propValue = synthesize(entry.getValue(), depth + 1);
                        if (propValue != null) {
                            result.set(entry.getKey(), propValue);
                        }
                    } finally {
                        path.pop();
                    }
                }
            }
            return result;
        }

        private JsonNode synthesizeArray(JsonNode schema, int depth) {
            ArrayNode result = charge(MAPPER.createArrayNode());
            JsonNode items = schema.get("items");
            if (items == null) {
                return result;
            }
            int count = 1;
            JsonNode minItems = schema.get("minItems");
            if (minItems != null && minItems.isNumber()) {
                if (minItems.asDouble() > MAX_SYNTHESIZED_ARRAY_ITEMS) {
                    throw limit("minItems " + minItems.asText() + " is more than " + MAX_SYNTHESIZED_ARRAY_ITEMS + " array items",
                        "MAX_SYNTHESIZED_ARRAY_ITEMS");
                }
                count = Math.max(count, minItems.asInt());
            }
            Integer maxItems = intOrNull(schema, "maxItems");
            if (maxItems != null) {
                count = Math.min(count, Math.max(0, maxItems));
            }
            path.push("[]");
            try {
                while (result.size() < count) {
                    JsonNode item = synthesize(items, depth + 1);
                    if (item == null) {
                        break;
                    }
                    result.add(item);
                }
            } finally {
                path.pop();
            }
            return result;
        }

        private String synthesizeString(JsonNode schema) {
            JsonNode minLengthNode = schema.get("minLength");
            if (minLengthNode != null && minLengthNode.isNumber() && minLengthNode.asDouble() > MAX_SYNTHESIZED_STRING_LENGTH) {
                throw limit("minLength " + minLengthNode.asText() + " is more than " + MAX_SYNTHESIZED_STRING_LENGTH + " characters",
                    "MAX_SYNTHESIZED_STRING_LENGTH");
            }
            Integer minLength = intOrNull(schema, "minLength");
            Integer maxLength = intOrNull(schema, "maxLength");
            // a schema pattern is user input that java.util.regex cannot bound, so it is never run here: the hint is
            // used unchecked, and load-time validation reports an example that does not match
            return fitLength(preferredString(schema, formatValue(schema), minLength), minLength, maxLength);
        }

        private static String preferredString(JsonNode schema, String formatValue, Integer minLength) {
            JsonNode patternNode = schema.get("pattern");
            if (patternNode != null && patternNode.isTextual()) {
                String pattern = patternNode.asText();
                if (pattern.contains("@")) {
                    return "user@example.com";
                }
                if (pattern.matches(".*\\^\\[0-9\\].*") || pattern.contains("\\d")) {
                    return "12345";
                }
            }
            if (formatValue != null) {
                return formatValue;
            }
            if (minLength != null && minLength > "string".length()) {
                return "s".repeat(minLength);
            }
            return "string";
        }

        private static String formatValue(JsonNode schema) {
            JsonNode formatNode = schema.get("format");
            if (formatNode == null || !formatNode.isTextual()) {
                return null;
            }
            switch (formatNode.asText()) {
                case "date-time":
                    return "2024-01-01T00:00:00Z";
                case "date":
                    return "2024-01-01";
                case "time":
                    return "00:00:00Z";
                case "email":
                    return "user@example.com";
                case "uri":
                case "url":
                    return "https://example.com";
                case "uuid":
                    return "00000000-0000-0000-0000-000000000000";
                case "ipv4":
                    return "127.0.0.1";
                case "ipv6":
                    return "::1";
                default:
                    return null;
            }
        }

        private static String fitLength(String value, Integer minLength, Integer maxLength) {
            String fitted = value;
            if (minLength != null && fitted.length() < minLength) {
                fitted = fitted + "s".repeat(minLength - fitted.length());
            }
            if (maxLength != null && maxLength >= 0 && fitted.length() > maxLength) {
                fitted = fitted.substring(0, maxLength);
            }
            return fitted;
        }

        private static JsonNode synthesizeInteger(JsonNode schema) {
            Bounds bounds = Bounds.of(schema);
            BigInteger lower = null;
            if (bounds.lower != null) {
                lower = bounds.lowerExclusive
                    ? bounds.lower.setScale(0, RoundingMode.FLOOR).toBigInteger().add(BigInteger.ONE)
                    : bounds.lower.setScale(0, RoundingMode.CEILING).toBigInteger();
            }
            BigInteger upper = null;
            if (bounds.upper != null) {
                upper = bounds.upperExclusive
                    ? bounds.upper.setScale(0, RoundingMode.CEILING).toBigInteger().subtract(BigInteger.ONE)
                    : bounds.upper.setScale(0, RoundingMode.FLOOR).toBigInteger();
            }
            BigInteger value;
            if (lower != null) {
                value = lower;
            } else if (upper != null && upper.signum() < 0) {
                value = upper;
            } else {
                value = BigInteger.ZERO;
            }
            return value.bitLength() < Long.SIZE
                ? MAPPER.getNodeFactory().numberNode(value.longValue())
                : MAPPER.getNodeFactory().numberNode(value);
        }

        private static JsonNode synthesizeNumber(JsonNode schema) {
            Bounds bounds = Bounds.of(schema);
            if (bounds.lower != null) {
                double lower = bounds.lower.doubleValue();
                double value = lower;
                if (bounds.lowerExclusive) {
                    value = lower + 0.1;
                    if (value <= lower) {
                        value = Math.nextUp(lower);
                    }
                }
                if (bounds.upper != null) {
                    double upper = bounds.upper.doubleValue();
                    if (value > upper || (bounds.upperExclusive && value >= upper)) {
                        value = lower + (upper - lower) / 2;
                    }
                }
                return MAPPER.getNodeFactory().numberNode(value);
            }
            if (bounds.upper != null) {
                double upper = bounds.upper.doubleValue();
                if (upper < 0 || (bounds.upperExclusive && upper == 0)) {
                    return MAPPER.getNodeFactory().numberNode(bounds.upperExclusive ? upper - 1 : upper);
                }
            }
            return MAPPER.getNodeFactory().numberNode(0.0);
        }

        private <T extends JsonNode> T charge(T value) {
            if (value == null) {
                return null;
            }
            Deque<JsonNode> pending = new ArrayDeque<>();
            pending.push(value);
            while (!pending.isEmpty()) {
                JsonNode node = pending.pop();
                if (++nodes > MAX_SYNTHESIZED_NODES) {
                    throw limit("the example would contain more than " + MAX_SYNTHESIZED_NODES + " values",
                        "MAX_SYNTHESIZED_NODES");
                }
                if (++budget.nodes > MAX_SPEC_SYNTHESIZED_NODES) {
                    throw limit("the examples for this spec would contain more than " + MAX_SPEC_SYNTHESIZED_NODES
                        + " values in all", "MAX_SPEC_SYNTHESIZED_NODES");
                }
                if (node.isTextual()) {
                    addCharacters(node.textValue().length());
                } else if (node.isObject()) {
                    Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                    while (fields.hasNext()) {
                        Map.Entry<String, JsonNode> field = fields.next();
                        addCharacters(field.getKey().length());
                        pending.push(field.getValue());
                    }
                } else if (node.isArray()) {
                    node.forEach(pending::push);
                }
            }
            return value;
        }

        private void addCharacters(int count) {
            characters += count;
            if (characters > MAX_SYNTHESIZED_CHARACTERS) {
                throw limit("the example would contain more than " + MAX_SYNTHESIZED_CHARACTERS + " characters",
                    "MAX_SYNTHESIZED_CHARACTERS");
            }
            budget.characters += count;
            if (budget.characters > MAX_SPEC_SYNTHESIZED_CHARACTERS) {
                throw limit("the examples for this spec would contain more than " + MAX_SPEC_SYNTHESIZED_CHARACTERS
                    + " characters in all", "MAX_SPEC_SYNTHESIZED_CHARACTERS");
            }
        }

        private IllegalArgumentException limit(String reason, String limitName) {
            return new IllegalArgumentException("Cannot synthesize an example payload for " + subject + " at " + renderPath()
                + ": " + reason + " (MessageExampleGenerator." + limitName + "); give the message an explicit example"
                + " or relax the schema");
        }

        private String renderPath() {
            StringBuilder rendered = new StringBuilder("$");
            Iterator<String> segments = path.descendingIterator();
            while (segments.hasNext() && rendered.length() <= MAX_PATH_LENGTH_IN_MESSAGE) {
                String segment = segments.next();
                rendered.append("[]".equals(segment) ? "" : ".").append(segment);
            }
            return rendered.length() <= MAX_PATH_LENGTH_IN_MESSAGE ? rendered.toString()
                : rendered.substring(0, MAX_PATH_LENGTH_IN_MESSAGE) + "...";
        }
    }

    /** The tightest lower and upper bounds a numeric schema declares, across draft-04 and later keyword forms. */
    private static final class Bounds {
        private BigDecimal lower;
        private boolean lowerExclusive;
        private BigDecimal upper;
        private boolean upperExclusive;

        static Bounds of(JsonNode schema) {
            Bounds bounds = new Bounds();
            JsonNode exclusiveMinimum = schema.get("exclusiveMinimum");
            JsonNode exclusiveMaximum = schema.get("exclusiveMaximum");
            JsonNode minimum = schema.get("minimum");
            if (minimum != null && minimum.isNumber()) {
                bounds.raiseLower(minimum.decimalValue(), exclusiveMinimum != null && exclusiveMinimum.isBoolean() && exclusiveMinimum.asBoolean());
            }
            if (exclusiveMinimum != null && exclusiveMinimum.isNumber()) {
                bounds.raiseLower(exclusiveMinimum.decimalValue(), true);
            }
            JsonNode maximum = schema.get("maximum");
            if (maximum != null && maximum.isNumber()) {
                bounds.lowerUpper(maximum.decimalValue(), exclusiveMaximum != null && exclusiveMaximum.isBoolean() && exclusiveMaximum.asBoolean());
            }
            if (exclusiveMaximum != null && exclusiveMaximum.isNumber()) {
                bounds.lowerUpper(exclusiveMaximum.decimalValue(), true);
            }
            return bounds;
        }

        private void raiseLower(BigDecimal value, boolean exclusive) {
            int comparison = lower == null ? 1 : value.compareTo(lower);
            if (comparison > 0 || (comparison == 0 && exclusive)) {
                lower = value;
                lowerExclusive = exclusive;
            }
        }

        private void lowerUpper(BigDecimal value, boolean exclusive) {
            int comparison = upper == null ? -1 : value.compareTo(upper);
            if (comparison < 0 || (comparison == 0 && exclusive)) {
                upper = value;
                upperExclusive = exclusive;
            }
        }
    }

    /** A numeric keyword as an int, saturating rather than wrapping a value outside the int range. */
    private static Integer intOrNull(JsonNode node, String fieldName) {
        JsonNode child = node.get(fieldName);
        if (child == null || !child.isNumber()) {
            return null;
        }
        double value = child.asDouble();
        if (value >= Integer.MAX_VALUE) {
            return Integer.MAX_VALUE;
        }
        return value <= Integer.MIN_VALUE ? Integer.MIN_VALUE : child.asInt();
    }

    private static String textOrNull(JsonNode node, String fieldName) {
        JsonNode child = node.get(fieldName);
        return (child != null && child.isTextual()) ? child.asText() : null;
    }
}
