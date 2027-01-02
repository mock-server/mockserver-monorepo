package org.mockserver.llm.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import org.mockserver.error.MockServerError;
import org.mockserver.llm.ProviderCodecRegistry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Body;
import org.mockserver.model.JsonBody;
import org.mockserver.matchers.MatchType;
import org.mockserver.model.Provider;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.BodyDTO;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What {@link AgentRunVerifier} checks about one agent run: the run, the tool calls it should make and its cost
 * budget. Built only through {@link #fromJson}, which rejects a request that is malformed, ambiguous or checks nothing,
 * so a typo can never turn a check off.
 */
public final class AgentRunVerification {

    public enum Order {
        /**
         * The run's tool calls are exactly the expected list, in order; an empty list means no tool calls.
         */
        STRICT,
        /**
         * The expected list is a subsequence of the run's tool calls; other calls are allowed.
         */
        IN_ORDER,
        /**
         * Only the counts of each expected tool matter.
         */
        ANY_ORDER
    }

    public static final int MAX_EXPECTED_TOOLS = 100;

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final MockServerLogger SCHEMA_LOGGER = new MockServerLogger(AgentRunVerification.class);
    private static final Set<String> FIELDS = Set.of("provider", "run", "order", "expectedTools", "maxToolCalls", "maxCostUsd", "path", "model");
    private static final Set<String> TOOL_FIELDS = Set.of("name", "arguments", "minCalls", "maxCalls");
    private static final Set<Body.Type> ARGUMENT_MATCHER_TYPES = EnumSet.of(Body.Type.JSON, Body.Type.JSON_SCHEMA, Body.Type.JSON_PATH, Body.Type.REGEX);
    // providers whose chat requests a codec decodes; the others mock only embeddings or rerank
    private static final Set<Provider> NOT_CHAT_PROVIDERS = EnumSet.of(Provider.COHERE, Provider.VOYAGE);

    /**
     * One tool the run should call.
     */
    public static final class ExpectedTool {
        private final String name;
        private final JsonNode arguments;
        private final Body<?> argumentsBody;
        private final Integer minCalls;
        private final Integer maxCalls;
        private final Pattern argumentsPattern;

        ExpectedTool(String name, JsonNode arguments, Body<?> argumentsBody, Integer minCalls, Integer maxCalls) {
            this(name, arguments, argumentsBody, minCalls, maxCalls, null);
        }

        private ExpectedTool(String name, JsonNode arguments, Body<?> argumentsBody, Integer minCalls, Integer maxCalls, Pattern argumentsPattern) {
            this.name = name;
            this.arguments = arguments;
            this.argumentsBody = argumentsBody;
            this.minCalls = minCalls;
            this.maxCalls = maxCalls;
            this.argumentsPattern = argumentsPattern;
        }

        /**
         * verifyToolCall's tool: its argumentsRegex is found anywhere in the argument text, as it always has been.
         */
        static ExpectedTool toolCall(String name, Pattern argumentsPattern, int atLeast, Integer atMost) {
            return new ExpectedTool(name, null, null, atLeast, atMost, argumentsPattern);
        }

        Pattern getArgumentsPattern() {
            return argumentsPattern;
        }

        public String getName() {
            return name;
        }

        /**
         * The arguments matcher as sent, or null for any arguments.
         */
        public JsonNode getArguments() {
            return arguments;
        }

        /**
         * The body matcher the arguments are checked with, or null for any arguments.
         */
        Body<?> getArgumentsBody() {
            return argumentsBody;
        }

        /**
         * The fewest matching calls the run must make: the value sent, else 1.
         */
        public int getMinCalls() {
            return minCalls != null ? minCalls : 1;
        }

        /**
         * The most matching calls the run may make, or null for no limit.
         */
        public Integer getMaxCalls() {
            return maxCalls;
        }

        boolean hasExplicitCounts() {
            return minCalls != null || maxCalls != null;
        }
    }

    private final Provider provider;
    private final AgentRunSelector run;
    private final Order order;
    private final List<ExpectedTool> expectedTools;
    private final Integer maxToolCalls;
    private final BigDecimal maxCostUsd;
    private final String path;
    private final String model;

    private AgentRunVerification(Provider provider, AgentRunSelector run, Order order, List<ExpectedTool> expectedTools,
                                 Integer maxToolCalls, BigDecimal maxCostUsd, String path, String model) {
        this.provider = provider;
        this.run = run;
        this.order = order;
        this.expectedTools = expectedTools;
        this.maxToolCalls = maxToolCalls;
        this.maxCostUsd = maxCostUsd;
        this.path = path;
        this.model = model;
    }

    /**
     * One of the older checks, decided by the same rules as a verification: any order, and every request when
     * {@code run} is null.
     */
    static AgentRunVerification ofCheck(Provider provider, AgentRunSelector run, List<ExpectedTool> expectedTools, BigDecimal maxCostUsd, String path, String model) {
        return new AgentRunVerification(provider, run, Order.ANY_ORDER, expectedTools, null, maxCostUsd, path, model);
    }

    /**
     * @throws IllegalArgumentException naming the first field of {@code node} that is not one of {@code fields}, and
     *                                  the field it was probably meant to be
     */
    static void refuseUnknownFields(JsonNode node, Set<String> fields, String location) {
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
            String field = names.next();
            if (!fields.contains(field)) {
                String closest = org.mockserver.error.RequestErrors.closest(field, new java.util.TreeSet<>(fields));
                throw new IllegalArgumentException((location.equals("$") ? "" : location + " has ") + "unknown field '" + field + "'"
                    + (closest != null ? ": did you mean '" + closest + "'?" : ".") + " The fields are " + String.join(", ", new java.util.TreeSet<>(fields)));
            }
        }
    }

    /**
     * The field {@code field} differs from only by case or at most two edits, or null.
     */
    static String closestField(String field, Set<String> fields) {
        String closest = null;
        int best = 3;
        String lower = field.toLowerCase(Locale.ROOT);
        for (String known : new java.util.TreeSet<>(fields)) {
            int distance = lower.equals(known.toLowerCase(Locale.ROOT)) ? 0 : editDistance(lower, known.toLowerCase(Locale.ROOT));
            if (distance < best && (distance < 2 || known.length() > 4)) {
                best = distance;
                closest = known;
            }
        }
        return closest;
    }

    private static int editDistance(String a, String b) {
        if (Math.abs(a.length() - b.length()) > 2 || a.length() > 64) {
            return 3;
        }
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }

    /**
     * @throws IllegalArgumentException with a message naming the field, when the JSON is not a valid verification
     */
    public static AgentRunVerification fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("the request body must be a JSON object with run and at least one check");
        }
        try {
            return fromJson(OBJECT_MAPPER.readTree(json));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the request body is not valid JSON: " + MockServerError.malformedJson(e).getMessage());
        }
    }

    /**
     * @throws IllegalArgumentException with a message naming the field, when the JSON is not a valid verification
     */
    public static AgentRunVerification fromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("the request body must be a JSON object with run and at least one check");
        }
        refuseUnknownFields(node, FIELDS, "$");
        Provider provider = provider(node.get("provider"));
        if (!node.has("run")) {
            throw new IllegalArgumentException("$.run is required: name the run by a header, query parameter or cookie value");
        }
        AgentRunSelector run = AgentRunSelector.fromJson(node.get("run"), "$.run");
        Order order = order(node.get("order"));
        List<ExpectedTool> expectedTools = expectedTools(node.get("expectedTools"), order);
        Integer maxToolCalls = nonNegativeInteger(node.get("maxToolCalls"), "$.maxToolCalls");
        BigDecimal maxCostUsd = budget(node.get("maxCostUsd"));
        String path = optionalText(node.get("path"), "$.path");
        String model = optionalText(node.get("model"), "$.model");
        AgentRunVerification verification = new AgentRunVerification(provider, run, order, expectedTools, maxToolCalls, maxCostUsd, path, model);
        if (!verification.hasToolCheck() && maxToolCalls == null && maxCostUsd == null) {
            throw new IllegalArgumentException("at least one check is required: expectedTools, maxToolCalls or maxCostUsd"
                + (expectedTools != null ? " (an empty expectedTools checks something only with order STRICT)" : ""));
        }
        return verification;
    }

    private static Provider provider(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException("$.provider must be a string: AUTO or a provider name");
        }
        String text = node.asText().trim();
        if (text.isEmpty() || "AUTO".equalsIgnoreCase(text)) {
            return null;
        }
        Provider provider;
        try {
            provider = Provider.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new IllegalArgumentException("$.provider '" + text + "' is not a provider; use AUTO or one of " + supportedProviders());
        }
        if (NOT_CHAT_PROVIDERS.contains(provider) || !ProviderCodecRegistry.getInstance().lookup(provider).isPresent()) {
            throw new IllegalArgumentException("$.provider " + provider + " has no chat API to check; use AUTO or one of " + supportedProviders());
        }
        return provider;
    }

    private static String supportedProviders() {
        List<String> names = new ArrayList<>();
        for (Provider provider : Provider.values()) {
            if (!NOT_CHAT_PROVIDERS.contains(provider) && ProviderCodecRegistry.getInstance().lookup(provider).isPresent()) {
                names.add(provider.name());
            }
        }
        return String.join(", ", names);
    }

    static boolean isChatProvider(Provider provider) {
        return provider != null && !NOT_CHAT_PROVIDERS.contains(provider) && ProviderCodecRegistry.getInstance().lookup(provider).isPresent();
    }

    private static Order order(JsonNode node) {
        if (node == null || node.isNull()) {
            return Order.IN_ORDER;
        }
        if (node.isTextual()) {
            for (Order order : Order.values()) {
                if (order.name().equalsIgnoreCase(node.asText().trim())) {
                    return order;
                }
            }
        }
        throw new IllegalArgumentException("$.order must be one of: STRICT, IN_ORDER, ANY_ORDER");
    }

    private static List<ExpectedTool> expectedTools(JsonNode node, Order order) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("$.expectedTools must be an array of {name, arguments, minCalls, maxCalls}");
        }
        if (node.size() > MAX_EXPECTED_TOOLS) {
            throw new IllegalArgumentException("$.expectedTools has " + node.size() + " entries; at most " + MAX_EXPECTED_TOOLS + " are allowed");
        }
        List<ExpectedTool> tools = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String location = "$.expectedTools[" + i + "]";
            JsonNode entry = node.get(i);
            if (!entry.isObject()) {
                throw new IllegalArgumentException(location + " must be an object with a name");
            }
            for (Iterator<String> fields = entry.fieldNames(); fields.hasNext(); ) {
                String field = fields.next();
                if (!TOOL_FIELDS.contains(field)) {
                    throw new IllegalArgumentException(location + " has unknown field '" + field + "'; it takes name, arguments, minCalls and maxCalls");
                }
            }
            JsonNode name = entry.get("name");
            if (name == null || !name.isTextual() || name.asText().trim().isEmpty()) {
                throw new IllegalArgumentException(location + ".name is required and must be a non-blank string");
            }
            JsonNode arguments = entry.get("arguments");
            if (arguments != null && arguments.isNull()) {
                arguments = null;
            }
            Body<?> argumentsBody = arguments != null ? argumentsBody(arguments, location + ".arguments") : null;
            Integer minCalls = nonNegativeInteger(entry.get("minCalls"), location + ".minCalls");
            Integer maxCalls = nonNegativeInteger(entry.get("maxCalls"), location + ".maxCalls");
            if (minCalls != null && maxCalls != null && maxCalls < minCalls) {
                throw new IllegalArgumentException(location + ".maxCalls must be at least minCalls");
            }
            if (maxCalls != null && minCalls == null && maxCalls < 1) {
                // maxCalls 0 forbids the tool, so the default of at least one call cannot apply
                minCalls = 0;
            }
            ExpectedTool tool = new ExpectedTool(name.asText(), arguments, argumentsBody, minCalls, maxCalls);
            if (order == Order.STRICT && tool.hasExplicitCounts()) {
                throw new IllegalArgumentException(location + " sets minCalls or maxCalls, which STRICT does not take: list each call in order instead, or use IN_ORDER or ANY_ORDER");
            }
            if (order == Order.ANY_ORDER) {
                for (int j = 0; j < tools.size(); j++) {
                    ExpectedTool earlier = tools.get(j);
                    if (earlier.name.equals(tool.name) && java.util.Objects.equals(earlier.arguments, tool.arguments)) {
                        throw new IllegalArgumentException(location + " repeats $.expectedTools[" + j + "]; with ANY_ORDER set minCalls and maxCalls on one entry instead");
                    }
                }
            }
            tools.add(tool);
        }
        return Collections.unmodifiableList(tools);
    }

    /**
     * A plain object means JSON with only the fields it names; an object with a {@code type} of JSON, JSON_SCHEMA,
     * JSON_PATH or REGEX and that type's own field is that body matcher.
     */
    private static Body<?> argumentsBody(JsonNode arguments, String location) {
        if (!arguments.isObject()) {
            throw new IllegalArgumentException(location + " must be an object: the JSON fields to match, or a JSON, JSON_SCHEMA, JSON_PATH or REGEX body matcher");
        }
        Body.Type type = matcherType(arguments);
        if (type == null) {
            return JsonBody.json(arguments.toString(), MatchType.ONLY_MATCHING_FIELDS);
        }
        try {
            Body<?> body = OBJECT_MAPPER.treeToValue(arguments, BodyDTO.class).buildObject();
            if (body == null || !ARGUMENT_MATCHER_TYPES.contains(body.getType())) {
                throw new IllegalArgumentException("it is not a JSON, JSON_SCHEMA, JSON_PATH or REGEX body matcher");
            }
            // a matcher that cannot compile would match nothing, so maxCalls 0 would pass on it
            compile(body);
            return body;
        } catch (JsonProcessingException | RuntimeException e) {
            String reason = e instanceof JsonProcessingException ? MockServerError.malformedJson((JsonProcessingException) e).getMessage() : e.getMessage();
            throw new IllegalArgumentException(location + " is not a valid " + type + " body matcher: " + reason);
        }
    }

    private static void compile(Body<?> body) throws JsonProcessingException {
        String value = String.valueOf(body.getValue());
        switch (body.getType()) {
            case JSON:
                OBJECT_MAPPER.readTree(value);
                break;
            case JSON_SCHEMA:
                JsonNode schema = OBJECT_MAPPER.readTree(value);
                if (schema == null || !schema.isObject()) {
                    throw new IllegalArgumentException("its jsonSchema must be a JSON Schema object");
                }
                new JsonSchemaValidator(SCHEMA_LOGGER, value, schema);
                break;
            case JSON_PATH:
                JsonPath.compile(value);
                break;
            case REGEX:
                Pattern.compile(value);
                break;
            default:
                break;
        }
    }

    private static Body.Type matcherType(JsonNode arguments) {
        JsonNode type = arguments.get("type");
        if (type == null || !type.isTextual()) {
            return null;
        }
        switch (type.asText()) {
            case "JSON":
                return arguments.has("json") ? Body.Type.JSON : null;
            case "JSON_SCHEMA":
                return arguments.has("jsonSchema") ? Body.Type.JSON_SCHEMA : null;
            case "JSON_PATH":
                return arguments.has("jsonPath") ? Body.Type.JSON_PATH : null;
            case "REGEX":
                return arguments.has("regex") ? Body.Type.REGEX : null;
            default:
                return null;
        }
    }

    private static Integer nonNegativeInteger(JsonNode node, String location) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.asInt() < 0) {
            throw new IllegalArgumentException(location + " must be a whole number of at least 0");
        }
        return node.asInt();
    }

    private static BigDecimal budget(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isNumber() || !Double.isFinite(node.asDouble()) || node.asDouble() < 0) {
            throw new IllegalArgumentException("$.maxCostUsd must be a number of at least 0");
        }
        // as written: a double's shortest decimal form, so 0.018 is exactly 0.018
        return node.decimalValue();
    }

    private static String optionalText(JsonNode node, String location) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException(location + " must be a string");
        }
        String text = node.asText();
        return text.isEmpty() ? null : text;
    }

    /**
     * The provider whose wire format the run uses, or null to detect it from the recorded traffic (AUTO).
     */
    public Provider getProvider() {
        return provider;
    }

    public AgentRunSelector getRun() {
        return run;
    }

    public Order getOrder() {
        return order;
    }

    /**
     * The tools the run should call, or null when the request has no expectedTools.
     */
    public List<ExpectedTool> getExpectedTools() {
        return expectedTools;
    }

    public Integer getMaxToolCalls() {
        return maxToolCalls;
    }

    public BigDecimal getMaxCostUsd() {
        return maxCostUsd;
    }

    /**
     * Only requests to exactly this path belong to the run, or null for every path.
     */
    public String getPath() {
        return path;
    }

    /**
     * The model every call is priced as, or null to read each call's model from the traffic.
     */
    public String getModel() {
        return model;
    }

    boolean hasToolCheck() {
        return expectedTools != null && (order == Order.STRICT || !expectedTools.isEmpty());
    }

    /**
     * Whether a pass of the tool checks needs to know every call the run made, not only some of them.
     */
    boolean toolChecksNeedAnUpperBound() {
        if (maxToolCalls != null || (expectedTools != null && order == Order.STRICT)) {
            return true;
        }
        if (expectedTools != null) {
            for (ExpectedTool tool : expectedTools) {
                if (tool.getMaxCalls() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    boolean hasAnyToolCheck() {
        return hasToolCheck() || maxToolCalls != null;
    }
}
