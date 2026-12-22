package org.mockserver.llm;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.schema.AbsoluteIri;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.PathType;
import com.networknt.schema.regex.RegularExpression;
import com.networknt.schema.regex.RegularExpressions;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.mockserver.cache.LRUCache;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.JsonSchemaResponseSynthesisException;
import org.mockserver.openapi.JsonSchemaResponseSynthesizer;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationOptions;

import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Generated text for a completion that declares both {@code generate} and an
 * {@code outputSchema}: a schema-valid JSON document whose size is set by padding
 * one of its string fields with filler words.
 *
 * <p>Built once when the expectation is created ({@link #forSchema}) and kept on its
 * {@link org.mockserver.model.Completion}. The schema must be self-contained: only local
 * {@code #/...} references, which are inlined before the skeleton is synthesized, and a root
 * {@code $schema}, if any, from the standard draft-04 to 2020-12 meta-schemas. Building a template
 * never loads a resource the schema names, other than the bundled meta-schemas: validation uses its
 * own registry, whose loader refuses everything else, and the synthesizer only sees the inlined copy,
 * with no {@code $ref} in schema positions and only {@code #/} references in instance data. The
 * skeleton's size is estimated before synthesis and measured after it. A string field is padded only
 * when its own subschema limits it by {@code type}, {@code minLength} and {@code maxLength}
 * alone and no enclosing schema constrains it conditionally; its length range comes from those
 * keywords. The chosen field is then checked against the full schema at both ends of its range.
 */
public final class StructuredOutputTemplate {

    static final int MAX_STRING_FIELDS = 32;
    static final int MAX_SCHEMA_NODES = 10_000;
    // filler words are at most 5 letters plus a space, so the longest sampled output fits
    static final int MAX_CHARS = 6 * LlmCompletionGenerator.MAX_OUTPUT_TOKENS;
    private static final long SKELETON_SEED = 42L;
    private static final String PREFIX = "completion.generate cannot use its outputSchema: ";
    static final long VALIDATION_MILLIS = 250;
    static final long BUILD_MILLIS = 2_000;
    static final long REQUEST_MILLIS = 2_000;
    private static final int MAX_ERROR_CHARS = 500;
    private static final long TOO_SLOW_CACHE_MILLIS = TimeUnit.MINUTES.toMillis(1);
    // roughly what a retained skeleton measures per character of its JSON, and per node beyond that
    private static final long BYTES_PER_CHAR = 3;
    private static final long BYTES_PER_NODE = 48;
    // the template-building time a control-plane request has left, in nanoseconds
    private static final ThreadLocal<long[]> REQUEST_BUDGET = new ThreadLocal<>();
    private static final ThreadLocal<BuildClock> BUILD_CLOCK = new ThreadLocal<>();
    private static final ThreadLocal<PatternBudget> PATTERN_BUDGET = new ThreadLocal<>();

    private static final ObjectMapper STRICT = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final MockServerLogger LOGGER = new MockServerLogger(StructuredOutputTemplate.class);
    private static final long CACHE_MILLIS = TimeUnit.HOURS.toMillis(1);
    private static final LRUCache<String, Built> CACHE = new LRUCache<>(LOGGER, 64, CACHE_MILLIS);

    private static final Set<String> META_SCHEMAS = jsonSchemaOrg("draft-04/schema", "draft-06/schema", "draft-07/schema",
        "draft/2019-09/schema", "draft/2020-12/schema");
    // the meta-schemas and vocabularies bundled with the validator: the only resources it may load
    private static final Set<String> BUNDLED_META_SCHEMAS = bundledMetaSchemas();
    private static final Set<String> REF_KEYWORDS = new HashSet<>(Arrays.asList("$ref", "$dynamicRef", "$recursiveRef"));
    private static final Set<String> DATA_KEYWORDS = new HashSet<>(Arrays.asList("const", "enum", "default", "examples", "example"));
    private static final Set<String> PADDABLE_KEYWORDS = new HashSet<>(Arrays.asList(
        "type", "minLength", "maxLength", "allOf", "title", "description", "default", "examples", "example",
        "$comment", "$id", "$anchor", "$schema", "$defs", "definitions", "deprecated", "readOnly", "writeOnly", "nullable"));
    // on an enclosing schema these can constrain a child's value whatever its own subschema says
    private static final Set<String> ENCLOSING_CONSTRAINTS = new HashSet<>(Arrays.asList(
        "enum", "const", "patternProperties", "unevaluatedProperties", "unevaluatedItems", "contains",
        "dependentSchemas", "dependencies", "uniqueItems"));
    private static final List<String> CONDITIONALS = Arrays.asList("anyOf", "oneOf", "not", "if", "then", "else");
    private static final List<String> DISCRIMINATOR = Collections.singletonList("discriminator");
    private static final Set<String> NAME_MAPS = new HashSet<>(Arrays.asList(
        "properties", "patternProperties", "$defs", "definitions", "dependentSchemas"));
    private static final Set<String> STRING_KEYWORDS = new HashSet<>(Arrays.asList("$ref", "$dynamicRef", "$recursiveRef", "$id", "$schema"));

    private static Set<String> jsonSchemaOrg(String... paths) {
        Set<String> iris = new HashSet<>();
        for (String scheme : new String[]{"http", "https"}) {
            for (String path : paths) {
                iris.add(scheme + "://json-schema.org/" + path);
            }
        }
        return iris;
    }

    private static Set<String> bundledMetaSchemas() {
        Set<String> iris = new HashSet<>(META_SCHEMAS);
        for (String vocabulary : new String[]{"applicator", "content", "core", "format", "meta-data", "validation"}) {
            iris.addAll(jsonSchemaOrg("draft/2019-09/meta/" + vocabulary));
        }
        for (String vocabulary : new String[]{"applicator", "content", "core", "format-annotation", "format-assertion",
            "meta-data", "unevaluated", "validation"}) {
            iris.addAll(jsonSchemaOrg("draft/2020-12/meta/" + vocabulary));
        }
        return iris;
    }

    private final JsonNode skeleton;
    private final JsonPointer paddedField;
    private final int minChars;
    private final int maxChars;
    private final int overheadTokens;
    private volatile long estimatedHeapSize = -1;

    private StructuredOutputTemplate(JsonNode skeleton, JsonPointer paddedField, int minChars, int maxChars) {
        this.skeleton = skeleton;
        this.paddedField = paddedField;
        this.minChars = minChars;
        this.maxChars = maxChars;
        this.overheadTokens = TokenCounter.estimateTokens(render(skeleton, paddedField, "the")) - 1;
    }

    private static final class Built {
        private final StructuredOutputTemplate template;
        private final String error;
        private final long cacheMillis;
        // a cached failure is forgotten at this time even if it keeps being looked up
        private final long expiresAtMillis;

        private Built(StructuredOutputTemplate template, String error, long cacheMillis) {
            this.template = template;
            this.error = error;
            this.cacheMillis = cacheMillis;
            this.expiresAtMillis = error != null ? System.currentTimeMillis() + cacheMillis : Long.MAX_VALUE;
        }
    }

    /** The heap this template retains, estimated from its skeleton's JSON length and node count. */
    public long estimatedHeapSize() {
        if (estimatedHeapSize < 0) {
            estimatedHeapSize = BYTES_PER_CHAR * skeleton.toString().length() + BYTES_PER_NODE * countNodes(skeleton, Integer.MAX_VALUE);
        }
        return estimatedHeapSize;
    }

    /**
     * Runs {@code work}, a control-plane request, with {@link #REQUEST_MILLIS} of template-building
     * time between all the templates it builds; only time spent inside builds counts. A nested call
     * shares the outer budget. Loaders the operator controls (initializers, files, extensions) and
     * clients are not budgeted; they keep the per-schema limits.
     */
    public static <T> T withBuildBudget(Supplier<T> work) {
        if (REQUEST_BUDGET.get() != null) {
            return work.get();
        }
        REQUEST_BUDGET.set(new long[]{TimeUnit.MILLISECONDS.toNanos(REQUEST_MILLIS)});
        try {
            return work.get();
        } finally {
            REQUEST_BUDGET.remove();
        }
    }

    /**
     * The template for a non-blank {@code schema}; {@code null} for a blank one.
     *
     * @param configuration the server's configuration, or null for the global properties; the
     *                      template does not depend on it (no reference leaves the schema and the
     *                      generation options are fixed), so templates are cached by schema alone
     * @throws IllegalArgumentException naming why the schema cannot carry generated text
     */
    public static StructuredOutputTemplate forSchema(String schema, Configuration configuration) {
        if (schema == null || schema.trim().isEmpty()) {
            return null;
        }
        // built outside the cache's lock, so a slow build never blocks another lookup
        Built built = CACHE.get(schema);
        if (built != null && System.currentTimeMillis() > built.expiresAtMillis) {
            CACHE.delete(schema);
            built = null;
        }
        if (built == null) {
            long[] requestBudget = REQUEST_BUDGET.get();
            if (requestBudget != null && requestBudget[0] <= 0) {
                throw new IllegalArgumentException(PREFIX + new TimeLimitException(false).getMessage());
            }
            built = build(schema, configuration, requestBudget);
            if (built.cacheMillis > 0) {
                CACHE.put(schema, built, built.cacheMillis);
            }
        }
        if (built.error != null) {
            throw new IllegalArgumentException(PREFIX + built.error);
        }
        return built.template;
    }

    /** Test seam: whether a build result for {@code schema} is cached. */
    static boolean isCached(String schema) {
        return CACHE.get(schema) != null;
    }

    /** Test seam: forget every cached template. */
    static void clearCache() {
        CACHE.deleteIf(schema -> true);
    }

    /** No usable skeleton could be synthesized, as opposed to a skeleton with no paddable field. */
    private static final class NoSkeletonException extends IllegalArgumentException {
        private NoSkeletonException(String message) {
            super(message);
        }
    }

    /**
     * Regex matching passed a time limit: the schema's own ({@code perSchema}), which is cached for a
     * while so identical copies cost one build, or the request's, which is not.
     */
    private static final class TimeLimitException extends IllegalArgumentException {
        private final boolean perSchema;

        private TimeLimitException(boolean perSchema) {
            super(perSchema
                ? "its patterns take too long to check (over " + VALIDATION_MILLIS + " ms of matching for a document, or "
                    + BUILD_MILLIS + " ms for the schema)"
                : "the " + REQUEST_MILLIS + " ms for building outputSchema templates in one request ran out");
            this.perSchema = perSchema;
        }
    }

    /** Regex matching time spent during one build, and the request's remaining budget when there is one. */
    private static final class BuildClock {
        private final long[] requestBudget;
        private final long started = System.nanoTime();
        private long matchingNanos;

        private BuildClock(long[] requestBudget) {
            this.requestBudget = requestBudget;
        }

        private boolean requestBudgetSpent(long now) {
            return requestBudget != null && requestBudget[0] - (now - started) < 0;
        }
    }

    private static Built build(String schema, Configuration configuration, long[] requestBudget) {
        BuildClock clock = new BuildClock(requestBudget);
        BUILD_CLOCK.set(clock);
        try {
            JsonNode root = parseStrictly(schema);
            checkSelfContained(root, isDraft4(root), false, false, root);
            JsonNode inlined = inlineLocalRefs(root);
            Schema validator;
            try {
                validator = compileValidator(root);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("it is not a valid JSON Schema: " + e.getMessage());
            }
            try {
                return new Built(templateFrom(inlined, inlined, validator, configuration), null, CACHE_MILLIS);
            } catch (IllegalArgumentException first) {
                if (first instanceof TimeLimitException) {
                    throw first;
                }
                // the synthesizer gives up on some anyOf/oneOf/not/if shapes; the full schema still
                // decides, so a skeleton synthesized without them is only accepted if it validates
                JsonNode simplified = withoutConditionals(inlined);
                if (simplified.equals(inlined)) {
                    throw first;
                }
                try {
                    return new Built(templateFrom(inlined, simplified, validator, configuration), null, CACHE_MILLIS);
                } catch (IllegalArgumentException second) {
                    throw first instanceof NoSkeletonException ? second : first;
                }
            }
        } catch (TimeLimitException e) {
            return new Built(null, e.getMessage(), e.perSchema ? TOO_SLOW_CACHE_MILLIS : 0);
        } catch (IllegalArgumentException e) {
            return new Built(null, e.getMessage(), 0);
        } catch (Exception | StackOverflowError e) {
            return new Built(null, "no schema-valid document could be generated from it", 0);
        } finally {
            BUILD_CLOCK.remove();
            if (requestBudget != null) {
                requestBudget[0] -= System.nanoTime() - clock.started;
            }
        }
    }

    /** A template padding a string in the skeleton synthesized from {@code view}, analysed against {@code inlined}. */
    private static StructuredOutputTemplate templateFrom(JsonNode inlined, JsonNode view, Schema validator,
                                                         Configuration configuration) {
        JsonNode skeleton = synthesizeSkeleton(view, configuration);
        List<JsonPointer> fields = new ArrayList<>();
        collectStringFields(skeleton, JsonPointer.empty(), fields);
        if (fields.isEmpty()) {
            throw new NoSkeletonException("a document matching it has no string field to carry generated text");
        }
        if (fields.size() > MAX_STRING_FIELDS) {
            throw new IllegalArgumentException("a document matching it has " + fields.size()
                + " string fields, more than the " + MAX_STRING_FIELDS + " that can be checked");
        }
        return choosePaddedField(validator, inlined, skeleton, fields);
    }

    private static JsonNode withoutConditionals(JsonNode schema) {
        return without(schema, CONDITIONALS);
    }

    /** {@code schema} without {@code keywords}, keeping names in properties-style maps and instance data. */
    private static JsonNode without(JsonNode schema, Collection<String> keywords) {
        if (schema.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            schema.forEach(element -> copy.add(without(element, keywords)));
            return copy;
        }
        if (!schema.isObject()) {
            return schema;
        }
        ObjectNode copy = MAPPER.createObjectNode();
        Iterator<Map.Entry<String, JsonNode>> entries = schema.fields();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (keywords.contains(key)) {
                continue;
            }
            if (DATA_KEYWORDS.contains(key) || !value.isContainerNode()) {
                copy.set(key, value);
            } else if (NAME_MAPS.contains(key) && value.isObject()) {
                ObjectNode names = copy.putObject(key);
                value.fields().forEachRemaining(named -> names.set(named.getKey(), without(named.getValue(), keywords)));
            } else {
                copy.set(key, without(value, keywords));
            }
        }
        return copy;
    }

    private static JsonNode parseStrictly(String schema) {
        JsonNode root;
        try {
            root = STRICT.readTree(schema);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("it is not well-formed JSON: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("it must be a JSON object");
        }
        return root;
    }

    /**
     * {@code root} compiled by a registry whose loader refuses every resource but the bundled
     * meta-schemas, so no {@code $ref}, {@code id} or {@code $schema} can make validation read one.
     */
    static Schema compileValidator(JsonNode root) {
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7, builder -> builder
            .schemaRegistryConfig(SchemaRegistryConfig.builder().pathType(PathType.JSON_PATH)
                .regularExpressionFactory(StructuredOutputTemplate::budgetedRegularExpression).build())
            .schemaLoader(loader -> loader.allow(StructuredOutputTemplate::isBundledMetaSchema)));
        return registry.getSchema(root.toString(), InputFormat.JSON);
    }

    private static boolean isBundledMetaSchema(AbsoluteIri iri) {
        return iri != null && BUNDLED_META_SCHEMAS.contains(withoutEmptyFragment(iri.toString()));
    }

    private static boolean isMetaSchema(String iri) {
        return META_SCHEMAS.contains(withoutEmptyFragment(iri));
    }

    private static String withoutEmptyFragment(String iri) {
        return iri.endsWith("#") ? iri.substring(0, iri.length() - 1) : iri;
    }

    /**
     * The errors validating {@code json} against {@code validator}, or null when it is valid.
     *
     * @throws TimeLimitException when matching its patterns passes {@link #VALIDATION_MILLIS}, the
     *                            build's {@link #BUILD_MILLIS} or the request's deadline
     */
    static String validationErrors(Schema validator, String json) {
        BuildClock build = BUILD_CLOCK.get();
        PatternBudget budget = new PatternBudget(build != null ? build : new BuildClock(null));
        PATTERN_BUDGET.set(budget);
        String result;
        try {
            List<Error> errors = validator.validate(json, InputFormat.JSON);
            List<String> messages = new ArrayList<>();
            errors.forEach(error -> messages.add(String.valueOf(error)));
            // an error quotes the pattern it failed, which can be long, and ends up in rejection messages and logs
            result = messages.isEmpty() ? null : StringUtils.abbreviate(String.join("; ", messages), MAX_ERROR_CHARS);
        } catch (RuntimeException e) {
            result = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            PATTERN_BUDGET.remove();
        }
        // the validator reports a failed pattern match as an ordinary error, so the budget says why
        if (budget.expired) {
            throw new TimeLimitException(!budget.requestSpent);
        }
        return result;
    }

    /** A JDK regex, as the validator's default, whose matching stops at the current {@link PatternBudget}. */
    private static RegularExpression budgetedRegularExpression(String regex) {
        Pattern pattern = Pattern.compile(RegularExpressions.replaceLongformCharacterProperties(RegularExpressions.replaceDollarAnchors(regex)));
        return input -> {
            PatternBudget budget = PATTERN_BUDGET.get();
            if (budget == null) {
                return pattern.matcher(input).find();
            }
            budget.matchStarted = System.nanoTime();
            try {
                return pattern.matcher(new BudgetedSequence(input, budget)).find();
            } finally {
                budget.matchEnded();
            }
        };
    }

    /** Counts only the time spent matching, so parsing, synthesis or a cold JVM do not use the limits up. */
    private static final class PatternBudget {
        private static final long DOCUMENT_NANOS = TimeUnit.MILLISECONDS.toNanos(VALIDATION_MILLIS);
        private static final long BUILD_NANOS = TimeUnit.MILLISECONDS.toNanos(BUILD_MILLIS);
        private final BuildClock build;
        private long documentNanos;
        private long matchStarted;
        private boolean expired;
        private boolean requestSpent;
        private int reads;

        private PatternBudget(BuildClock build) {
            this.build = build;
        }

        private void matchEnded() {
            long elapsed = System.nanoTime() - matchStarted;
            documentNanos += elapsed;
            build.matchingNanos += elapsed;
        }

        private void charge() {
            if (!expired && (++reads & 0xFF) == 0) {
                long now = System.nanoTime();
                long inMatch = now - matchStarted;
                if (documentNanos + inMatch > DOCUMENT_NANOS || build.matchingNanos + inMatch > BUILD_NANOS) {
                    expired = true;
                } else if (build.requestBudgetSpent(now)) {
                    expired = true;
                    requestSpent = true;
                }
            }
            if (expired) {
                throw new PatternTimeoutException();
            }
        }
    }

    private static final class PatternTimeoutException extends RuntimeException {
        private PatternTimeoutException() {
            super("pattern matching passed its time limit", null, false, false);
        }
    }

    /** {@code text} read through a budget: the regex engine reads every character through charAt. */
    private static final class BudgetedSequence implements CharSequence {
        private final String text;
        private final PatternBudget budget;

        private BudgetedSequence(String text, PatternBudget budget) {
            this.text = text;
            this.budget = budget;
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public char charAt(int index) {
            budget.charge();
            return text.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new BudgetedSequence(text.substring(start, end), budget);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    private static boolean isDraft4(JsonNode root) {
        String declared = root.path("$schema").asText("");
        return declared.contains("draft-04");
    }

    /**
     * Rejects anything that would make validation or synthesis resolve a resource outside the
     * schema: non-local references, unsupported local reference forms, a non-fragment {@code $id},
     * or a {@code $schema} other than a standard meta-schema. {@code inData} marks instance data
     * (e.g. under {@code const}), where draft-04 {@code id} is not a keyword; {@code names} marks
     * a map such as {@code properties}, whose keys are names rather than keywords. This gives an
     * early, specific error; {@link #compileValidator} is what keeps validation from loading anything.
     */
    private static void checkSelfContained(JsonNode node, boolean draft4, boolean inData, boolean names, JsonNode root) {
        if (node.isArray()) {
            for (JsonNode element : node) {
                checkSelfContained(element, draft4, inData, false, root);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> entries = node.fields();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (names) {
                checkSelfContained(value, draft4, inData, false, root);
            } else if (!inData && STRING_KEYWORDS.contains(key) && !value.isTextual()) {
                throw new IllegalArgumentException(key + " must be a string, but is " + value.getNodeType().toString().toLowerCase());
            } else if (!inData && "$schema".equals(key) && node != root) {
                throw new IllegalArgumentException("$schema is only supported at the root of outputSchema");
            } else if (!inData && "minLength".equals(key) && value.isNumber() && value.asDouble() > MAX_CHARS) {
                throw new IllegalArgumentException("minLength " + value.asText() + " is above the longest text that can be generated ("
                    + MAX_CHARS + " characters)");
            } else if (value.isTextual()) {
                String text = value.textValue();
                if (REF_KEYWORDS.contains(key)) {
                    checkReference(key, text);
                } else if (("$id".equals(key) || (draft4 && !inData && "id".equals(key))) && !text.startsWith("#")) {
                    throw new IllegalArgumentException("outputSchema must be self-contained, but " + key + " \"" + text
                        + "\" is not a local #fragment");
                } else if ("$schema".equals(key) && !isMetaSchema(text)) {
                    throw new IllegalArgumentException("outputSchema must be self-contained, but $schema \"" + text
                        + "\" is not a supported meta-schema");
                }
            } else {
                if (!inData && "discriminator".equals(key)) {
                    value.path("mapping").forEach(target -> checkReference("discriminator mapping", target.asText()));
                }
                boolean data = inData || DATA_KEYWORDS.contains(key);
                checkSelfContained(value, draft4, data, !data && NAME_MAPS.contains(key) && value.isObject(), root);
            }
        }
    }

    private static void checkReference(String keyword, String reference) {
        if (!reference.startsWith("#")) {
            throw new IllegalArgumentException("outputSchema must be self-contained, but " + keyword + " \"" + reference
                + "\" is not a local #fragment");
        }
        if ("$dynamicRef".equals(keyword) || "$recursiveRef".equals(keyword)) {
            throw new IllegalArgumentException(keyword + " is not supported; use $ref with a #/... pointer");
        }
        if (reference.length() > 1 && reference.charAt(1) != '/') {
            throw new IllegalArgumentException("$ref \"" + reference + "\" names an anchor; use a #/... pointer instead");
        }
        if (reference.indexOf('%') >= 0) {
            throw new IllegalArgumentException("$ref \"" + reference + "\" is percent-encoded; write the pointer unencoded, with ~0 and ~1 escapes");
        }
    }

    /**
     * A copy of {@code root} with every local {@code $ref} replaced by its target, so synthesis
     * resolves nothing itself. A reference with sibling keywords becomes an {@code allOf} of both.
     * Every node copied, instance data included, counts towards {@link #MAX_SCHEMA_NODES}.
     */
    static JsonNode inlineLocalRefs(JsonNode root) {
        JsonNode inlined = new Inliner(root).inline(root, false);
        if (inlined.isObject()) {
            ((ObjectNode) inlined).remove("$defs");
            ((ObjectNode) inlined).remove("definitions");
        }
        return inlined;
    }

    private static final class Inliner {
        private final JsonNode root;
        private final boolean draft4;
        private final Deque<String> resolving = new ArrayDeque<>();
        private final Set<String> checkedTargets = new HashSet<>();
        private int budget = MAX_SCHEMA_NODES;

        private Inliner(JsonNode root) {
            this.root = root;
            this.draft4 = isDraft4(root);
        }

        private void charge() {
            if (--budget < 0) {
                throw new IllegalArgumentException("it is larger than " + MAX_SCHEMA_NODES + " nodes once its $refs are expanded");
            }
        }

        /** Charges every node of instance data {@code value}, which is copied as it is. */
        private void chargeData(JsonNode value) {
            charge();
            for (JsonNode child : value) {
                chargeData(child);
            }
        }

        /** {@code names} marks a properties-style map, whose keys are not keywords. */
        private JsonNode inline(JsonNode node, boolean names) {
            charge();
            if (node.isArray()) {
                ArrayNode copy = MAPPER.createArrayNode();
                for (JsonNode element : node) {
                    copy.add(inline(element, false));
                }
                return copy;
            }
            if (!node.isObject()) {
                return node;
            }
            JsonNode ref = names ? null : node.get("$ref");
            if (ref != null && ref.isTextual()) {
                return inlineReference(node, ref.textValue());
            }
            return inlineFields(node, names);
        }

        private JsonNode inlineReference(JsonNode node, String reference) {
            if (!reference.startsWith("#")) {
                throw new IllegalArgumentException("outputSchema must be self-contained, but $ref \"" + reference
                    + "\" is not a local #fragment");
            }
            if (resolving.contains(reference)) {
                throw new IllegalArgumentException("$ref \"" + reference + "\" is recursive, which is not supported");
            }
            JsonNode target = root.at(JsonPointer.compile(reference.substring(1)));
            if (target.isMissingNode()) {
                throw new IllegalArgumentException("$ref \"" + reference + "\" does not resolve within outputSchema");
            }
            if (checkedTargets.add(reference)) {
                // the walk may have read the target as data or names, but the validator compiles it as a schema
                checkSelfContained(target, draft4, false, false, root);
            }
            resolving.push(reference);
            JsonNode resolved = inline(target, false);
            resolving.pop();
            if (node.size() == 1) {
                return resolved;
            }
            ObjectNode siblings = (ObjectNode) inlineFields(node, false);
            siblings.remove("$ref");
            ArrayNode allOf = siblings.has("allOf") && siblings.get("allOf").isArray()
                ? (ArrayNode) siblings.get("allOf")
                : siblings.putArray("allOf");
            allOf.add(resolved);
            return siblings;
        }

        private JsonNode inlineFields(JsonNode node, boolean names) {
            ObjectNode copy = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> entries = node.fields();
            while (entries.hasNext()) {
                Map.Entry<String, JsonNode> entry = entries.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (names) {
                    copy.set(key, inline(value, false));
                } else if ("$ref".equals(key) || DATA_KEYWORDS.contains(key)) {
                    chargeData(value);
                    copy.set(key, value);
                } else {
                    copy.set(key, inline(value, NAME_MAPS.contains(key) && value.isObject()));
                }
            }
            return copy;
        }
    }

    private static JsonNode synthesizeSkeleton(JsonNode view, Configuration configuration) {
        double[] bound = new SkeletonBound().of(view);
        if (!(bound[0] <= MAX_SCHEMA_NODES && bound[1] <= MAX_CHARS)) {
            throw new IllegalArgumentException(tooLarge());
        }
        // a fixed seed and fixed realistic-values setting make the skeleton the same on every build;
        // the generation budget matches the template limits, so an overrun stops generation early
        GenerationOptions options = new GenerationOptions(SKELETON_SEED, null, Boolean.TRUE, MAX_SCHEMA_NODES, MAX_CHARS);
        JsonNode skeleton = null;
        try {
            // with every definition inlined, a discriminator mapping can only name the root, which the
            // synthesizer would expand again at each position; validation does not use discriminator
            String synthesized = new JsonSchemaResponseSynthesizer(LOGGER, configuration)
                .synthesizeResponse(MAPPER.writeValueAsString(without(view, DISCRIMINATOR)), options, MAX_CHARS);
            skeleton = synthesized != null ? MAPPER.readTree(synthesized) : null;
        } catch (JsonSchemaResponseSynthesisException e) {
            if (ExceptionUtils.indexOfType(e, GeneratedExampleTooLargeException.class) >= 0) {
                throw new IllegalArgumentException(tooLarge());
            }
        } catch (JsonProcessingException e) {
            // reported below, like an empty result
        }
        if (skeleton == null) {
            throw new NoSkeletonException("no schema-valid document could be generated from it");
        }
        if (countNodes(skeleton, MAX_SCHEMA_NODES + 1) > MAX_SCHEMA_NODES) {
            throw new IllegalArgumentException(tooLarge());
        }
        return skeleton;
    }

    /** Test seam: the skeleton estimate for a {@code pattern}. */
    static double estimatePatternLength(String pattern) {
        return SkeletonBound.patternLength(pattern);
    }

    private static String tooLarge() {
        return "a document generated from it could be larger than " + MAX_SCHEMA_NODES + " nodes or "
            + MAX_CHARS + " characters, before any text is padded";
    }

    private static int countNodes(JsonNode node, int stopAt) {
        int count = 1;
        for (JsonNode child : node) {
            if (count >= stopAt) {
                break;
            }
            count += countNodes(child, stopAt - count);
        }
        return count;
    }

    /**
     * An estimate, as {nodes, characters}, of the skeleton the synthesizer generates for a schema, for
     * an early and specific error; the post-synthesis size check in {@link #synthesizeSkeleton} is the
     * backstop. It assumes at most 5 items per array and 10 extra properties per free-form object, and
     * a string as long as its {@code minLength}, {@code maxLength}, longest {@code pattern} expansion
     * or a declared example. Patterns it cannot estimate (backreferences, quoting) are rejected.
     */
    private static final class SkeletonBound {
        private static final int ARRAY_ITEMS = 5;
        private static final int FREE_FORM_PROPERTIES = 10;
        private static final int FREE_FORM_DEFAULT = 3;
        private static final int DEFAULT_STRING = 20;
        private static final int SCALAR_CHARS = 64;
        private static final int FREE_FORM_KEY_CHARS = 16;
        // the most times the pattern generator repeats an unbounded * or +
        private static final int UNBOUNDED_REPEAT = 100;

        private double[] of(JsonNode schema) {
            if (!schema.isObject()) {
                return new double[]{1, SCALAR_CHARS};
            }
            double nodes = 1;
            double chars = SCALAR_CHARS + dataChars(schema);
            double minLength = nonNegative(schema.get("minLength"), 0);
            chars += Math.max(minLength, schema.has("maxLength") ? nonNegative(schema.get("maxLength"), 0) : DEFAULT_STRING);
            JsonNode pattern = schema.get("pattern");
            if (pattern != null && pattern.isTextual()) {
                chars += patternLength(pattern.textValue());
            }
            JsonNode properties = schema.get("properties");
            if (properties != null && properties.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> entries = properties.fields();
                while (entries.hasNext()) {
                    Map.Entry<String, JsonNode> property = entries.next();
                    double[] child = of(property.getValue());
                    nodes += child[0];
                    chars += child[1] + property.getKey().length() + SCALAR_CHARS;
                }
            }
            JsonNode additional = schema.get("additionalProperties");
            if (additional != null && additional.isObject()) {
                double count = Math.min(Math.max(FREE_FORM_DEFAULT, nonNegative(schema.get("minProperties"), 0)), FREE_FORM_PROPERTIES);
                double[] child = of(additional);
                nodes += count * child[0];
                chars += count * (child[1] + FREE_FORM_KEY_CHARS + SCALAR_CHARS);
            }
            JsonNode items = schema.get("items");
            if (items != null && items.isArray()) {
                for (JsonNode item : items) {
                    double[] child = of(item);
                    nodes += child[0];
                    chars += child[1];
                }
            } else if (items != null) {
                double count = Math.min(Math.max(1, nonNegative(schema.get("minItems"), 1)), ARRAY_ITEMS);
                double[] child = of(items);
                nodes += count * child[0];
                chars += count * child[1];
            }
            JsonNode allOf = schema.get("allOf");
            if (allOf != null && allOf.isArray()) {
                for (JsonNode member : allOf) {
                    double[] child = of(member);
                    nodes += child[0];
                    chars += child[1];
                }
            }
            for (String keyword : Arrays.asList("anyOf", "oneOf")) {
                JsonNode branches = schema.get(keyword);
                if (branches != null && branches.isArray()) {
                    double[] widest = {0, 0};
                    for (JsonNode branch : branches) {
                        double[] child = of(branch);
                        widest[0] = Math.max(widest[0], child[0]);
                        widest[1] = Math.max(widest[1], child[1]);
                    }
                    nodes += widest[0];
                    chars += widest[1];
                }
            }
            return new double[]{nodes, chars};
        }

        /** A numeric keyword as a finite, non-negative number; {@code otherwise} when absent or not a number. */
        private static double nonNegative(JsonNode value, double otherwise) {
            if (value == null || !value.isNumber()) {
                return otherwise;
            }
            double number = value.asDouble();
            return Double.isFinite(number) ? Math.max(0, number) : Double.MAX_VALUE;
        }

        /** The longest serialized example, default, const or enum value the synthesizer might copy. */
        private static double dataChars(JsonNode schema) {
            double longest = 0;
            for (String keyword : DATA_KEYWORDS) {
                JsonNode value = schema.get(keyword);
                if (value != null) {
                    longest = Math.max(longest, value.toString().length());
                }
            }
            return longest;
        }

        /** An estimate of the longest string matching {@code pattern}, in one linear scan. */
        private static double patternLength(String pattern) {
            Deque<double[]> groups = new ArrayDeque<>();
            // each frame: {length of the current alternative, longest finished alternative}
            double[] frame = {0, 0};
            double last = 0;
            for (int i = 0; i < pattern.length(); i++) {
                char ch = pattern.charAt(i);
                if (ch == '\\') {
                    i = escapeEnd(pattern, i);
                    last = 1;
                    frame[0] += last;
                } else if (ch == '[') {
                    int end = i + 1;
                    while (end < pattern.length() && pattern.charAt(end) != ']') {
                        end += pattern.charAt(end) == '\\' ? 2 : 1;
                    }
                    i = end;
                    last = 1;
                    frame[0] += last;
                } else if (ch == '(') {
                    groups.push(frame);
                    frame = new double[]{0, 0};
                    last = 0;
                } else if (ch == ')' && !groups.isEmpty()) {
                    last = Math.max(frame[0], frame[1]);
                    frame = groups.pop();
                    frame[0] += last;
                } else if (ch == '|') {
                    frame[1] = Math.max(frame[1], frame[0]);
                    frame[0] = 0;
                    last = 0;
                } else if (ch == '{') {
                    int end = quantifierEnd(pattern, i);
                    double repeat = repeatUpperBound(pattern.substring(i + 1, end));
                    frame[0] += last * (repeat - 1);
                    last *= repeat;
                    i = end;
                } else if (ch == '*' || ch == '+') {
                    frame[0] += last * (UNBOUNDED_REPEAT - 1);
                    last *= UNBOUNDED_REPEAT;
                } else if (ch != '?' && ch != '^' && ch != '$') {
                    last = 1;
                    frame[0] += last;
                }
            }
            while (!groups.isEmpty()) {
                double open = Math.max(frame[0], frame[1]);
                frame = groups.pop();
                frame[0] += open;
            }
            return Math.max(frame[0], frame[1]);
        }

        /** The index of the last character of the escape starting at {@code start}. */
        private static int escapeEnd(String pattern, int start) {
            if (start + 1 >= pattern.length()) {
                return start;
            }
            char escaped = pattern.charAt(start + 1);
            if ((escaped >= '1' && escaped <= '9') || escaped == 'k') {
                throw new IllegalArgumentException("pattern \"" + abbreviate(pattern) + "\" uses a backreference, which is not supported in outputSchema");
            }
            if (escaped == 'Q') {
                throw new IllegalArgumentException("pattern \"" + abbreviate(pattern) + "\" uses \\Q quoting, which is not supported in outputSchema");
            }
            if ("pPxN".indexOf(escaped) >= 0 && start + 2 < pattern.length() && pattern.charAt(start + 2) == '{') {
                int close = pattern.indexOf('}', start + 2);
                return close < 0 ? pattern.length() - 1 : close;
            }
            return start + 1;
        }

        /** The index of the {@code '}'} closing a {@code {n}}, {@code {n,}} or {@code {n,m}} quantifier at {@code start}. */
        private static int quantifierEnd(String pattern, int start) {
            int i = start + 1;
            int digits = 0;
            while (i < pattern.length() && Character.isDigit(pattern.charAt(i)) && pattern.charAt(i) < 128) {
                i++;
                digits++;
            }
            if (digits > 0 && i < pattern.length() && pattern.charAt(i) == ',') {
                i++;
                while (i < pattern.length() && Character.isDigit(pattern.charAt(i)) && pattern.charAt(i) < 128) {
                    i++;
                }
            }
            if (digits == 0 || i >= pattern.length() || pattern.charAt(i) != '}') {
                throw new IllegalArgumentException("pattern \"" + abbreviate(pattern) + "\" has a { that is not a {n}, {n,} or {n,m} quantifier");
            }
            return i;
        }

        private static double repeatUpperBound(String quantifier) {
            int comma = quantifier.indexOf(',');
            if (comma < 0) {
                return Double.parseDouble(quantifier);
            }
            String upper = quantifier.substring(comma + 1);
            double lower = Double.parseDouble(quantifier.substring(0, comma));
            return upper.isEmpty() ? Math.max(lower, UNBOUNDED_REPEAT) : Math.max(lower, Double.parseDouble(upper));
        }

        private static String abbreviate(String pattern) {
            return pattern.length() > 40 ? pattern.substring(0, 40) + "..." : pattern;
        }
    }

    /**
     * The template padding the paddable field with the widest range that the full schema accepts
     * at both ends of that range.
     */
    private static StructuredOutputTemplate choosePaddedField(Schema validator, JsonNode inlined, JsonNode skeleton, List<JsonPointer> fields) {
        List<String> obstacles = new ArrayList<>();
        List<StructuredOutputTemplate> candidates = new ArrayList<>();
        for (JsonPointer field : fields) {
            int[] range = {0, MAX_CHARS};
            String obstacle = paddingObstacle(inlined, skeleton, field, range);
            if (obstacle == null && range[1] < 1) {
                obstacle = "maxLength " + range[1];
            } else if (obstacle == null && range[0] > range[1]) {
                obstacle = "minLength " + range[0] + " is above maxLength " + range[1];
            }
            if (obstacle != null) {
                obstacles.add(describe(field) + " (" + obstacle + ")");
            } else {
                candidates.add(new StructuredOutputTemplate(skeleton, field, range[0], range[1]));
            }
        }
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("no string field can carry generated text, because it is constrained by"
                + " more than type, minLength and maxLength: " + String.join(", ", obstacles));
        }
        candidates.sort((a, b) -> Integer.compare(b.maxChars, a.maxChars));
        String firstError = null;
        for (StructuredOutputTemplate candidate : candidates) {
            String error = candidate.validationError(validator);
            if (error == null) {
                return candidate;
            }
            if (firstError == null) {
                firstError = "field " + describe(candidate.paddedField) + " does not match outputSchema when padded: " + error;
            }
        }
        throw new IllegalArgumentException(firstError);
    }

    /** Null when the document validates with this field at its shortest and longest, else the first error. */
    private String validationError(Schema validator) {
        Random random = new Random(SKELETON_SEED);
        String[] probes = {
            fillerWithin(1, minChars, maxChars, random),
            fillerWithin(maxChars / 2 + 1, minChars, maxChars, random)
        };
        for (String probe : probes) {
            String error = validationErrors(validator, render(skeleton, paddedField, probe));
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    /**
     * Why the string at {@code field} cannot be padded, or null when it can, in which case
     * {@code range} holds its accepted length range.
     */
    private static String paddingObstacle(JsonNode schema, JsonNode skeleton, JsonPointer field, int[] range) {
        List<JsonNode> applicable = withAllOfMembers(schema);
        JsonPointer remaining = field;
        JsonNode value = skeleton;
        while (!remaining.matches()) {
            // the skeleton says whether this step is an array index or a property name
            boolean arrayStep = value.isArray();
            String property = arrayStep ? null : remaining.getMatchingProperty();
            value = arrayStep ? value.get(remaining.getMatchingIndex()) : value.get(property);
            List<JsonNode> next = new ArrayList<>();
            for (JsonNode enclosing : applicable) {
                String obstacle = enclosingObstacle(enclosing, property);
                if (obstacle != null) {
                    return obstacle + " on an enclosing schema";
                }
                obstacle = childSchemas(enclosing, property, next);
                if (obstacle != null) {
                    return obstacle;
                }
            }
            applicable = new ArrayList<>();
            for (JsonNode child : next) {
                applicable.addAll(withAllOfMembers(child));
            }
            remaining = remaining.tail();
        }
        for (JsonNode own : applicable) {
            if (!own.isObject()) {
                if (!own.asBoolean(true)) {
                    return "a false schema";
                }
                continue;
            }
            Iterator<String> keywords = own.fieldNames();
            while (keywords.hasNext()) {
                String keyword = keywords.next();
                if (!PADDABLE_KEYWORDS.contains(keyword) && !keyword.startsWith("x-")) {
                    return keyword;
                }
            }
            JsonNode type = own.get("type");
            if (type != null && !allowsString(type)) {
                return "type " + type;
            }
            JsonNode min = own.get("minLength");
            if (min != null && min.isNumber()) {
                range[0] = (int) Math.max(range[0], Math.min(MAX_CHARS + 1L, min.asLong()));
            }
            JsonNode max = own.get("maxLength");
            if (max != null && max.isNumber()) {
                range[1] = (int) Math.min(range[1], Math.max(0, max.asLong()));
            }
        }
        return null;
    }

    private static boolean allowsString(JsonNode type) {
        if (type.isTextual()) {
            return "string".equals(type.textValue());
        }
        for (JsonNode element : type) {
            if ("string".equals(element.asText())) {
                return true;
            }
        }
        return false;
    }

    /** The subschemas of {@code enclosing} that apply to its child, added to {@code out}; else why none can. */
    private static String childSchemas(JsonNode enclosing, String property, List<JsonNode> out) {
        if (!enclosing.isObject()) {
            return enclosing.asBoolean(true) ? null : "a false schema";
        }
        if (property != null) {
            JsonNode declared = enclosing.path("properties").get(property);
            if (declared != null) {
                out.add(declared);
            } else if (enclosing.has("additionalProperties")) {
                out.add(enclosing.get("additionalProperties"));
            }
            return null;
        }
        JsonNode positional = enclosing.has("prefixItems") ? enclosing.get("prefixItems")
            : enclosing.path("items").isArray() ? enclosing.get("items") : null;
        if (positional != null) {
            return "positional items";
        }
        if (enclosing.has("items")) {
            out.add(enclosing.get("items"));
        }
        return null;
    }

    private static String enclosingObstacle(JsonNode enclosing, String property) {
        if (!enclosing.isObject()) {
            return null;
        }
        if (property != null && property.equals(enclosing.path("discriminator").path("propertyName").asText(null))) {
            return "discriminator";
        }
        for (String keyword : ENCLOSING_CONSTRAINTS) {
            if (enclosing.has(keyword) && !("uniqueItems".equals(keyword) && !enclosing.get(keyword).asBoolean())) {
                return keyword;
            }
        }
        for (String keyword : CONDITIONALS) {
            JsonNode branches = enclosing.get(keyword);
            if (branches == null) {
                continue;
            }
            for (JsonNode branch : branches.isArray() ? branches : MAPPER.createArrayNode().add(branches)) {
                if (!independentOf(branch, property)) {
                    return keyword;
                }
            }
        }
        return null;
    }

    /** Whether {@code branch}, applied to an enclosing value, cannot constrain its child {@code property}. */
    private static boolean independentOf(JsonNode branch, String property) {
        if (!branch.isObject()) {
            return true;
        }
        for (String keyword : ENCLOSING_CONSTRAINTS) {
            if (branch.has(keyword)) {
                return false;
            }
        }
        for (String keyword : Arrays.asList("items", "prefixItems", "additionalItems")) {
            if (branch.has(keyword)) {
                return false;
            }
        }
        JsonNode additional = branch.get("additionalProperties");
        if (additional != null && !(additional.isBoolean() && additional.booleanValue())) {
            return false;
        }
        if (property != null && branch.path("properties").has(property)) {
            return false;
        }
        List<String> nested = new ArrayList<>(CONDITIONALS);
        nested.add("allOf");
        for (String keyword : nested) {
            JsonNode members = branch.get(keyword);
            if (members == null) {
                continue;
            }
            for (JsonNode member : members.isArray() ? members : MAPPER.createArrayNode().add(members)) {
                if (!independentOf(member, property)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** {@code schema} and, recursively, the members of its {@code allOf}. */
    private static List<JsonNode> withAllOfMembers(JsonNode schema) {
        List<JsonNode> all = new ArrayList<>();
        all.add(schema);
        JsonNode allOf = schema.get("allOf");
        if (allOf != null && allOf.isArray()) {
            for (JsonNode member : allOf) {
                all.addAll(withAllOfMembers(member));
            }
        }
        return all;
    }

    private static String describe(JsonPointer field) {
        return field.matches() ? "(the whole document)" : field.toString();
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

    /** The JSON pointer of the padded field, for diagnostics and tests. */
    String paddedField() {
        return paddedField.toString();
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
