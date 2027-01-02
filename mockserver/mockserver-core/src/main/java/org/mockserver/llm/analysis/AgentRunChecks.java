package org.mockserver.llm.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.mockserver.error.ArgumentProblems;
import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.llm.ProviderCodecRegistry;
import org.mockserver.llm.client.LlmClient;
import org.mockserver.llm.client.LlmClientRegistry;
import org.mockserver.llm.client.LlmProviderSniffer;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.LogEventRequestAndResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.Provider;
import org.mockserver.model.RequestDefinition;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.RequestDefinitionSerializer;
import org.mockserver.validator.BoundedValidationErrors;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.mockserver.mock.HttpState.PATH_PREFIX;
import static org.mockserver.model.HttpResponse.response;

/**
 * The agent-run checks both control-plane surfaces offer: the REST endpoints under {@code /mockserver/llm/} and the MCP
 * tools. Each check returns the same JSON to both; REST adds a status code ({@code 202} pass, {@code 406} otherwise,
 * {@code 200} for {@code explainAgentRun}).
 * <p>
 * Every check reads the log through {@link AgentRunVerifier}, by reference and as recorded, so each decides on the same
 * evidence and completeness rules as {@code verifyAgentRun}: a given {@code run} is matched literally, no run means
 * every request, and {@code path} matches as it does for {@code /mockserver/retrieve}. Every value returned is masked.
 */
public class AgentRunChecks {

    /**
     * The most checks that may run at once, over REST and MCP together, and never more than half the scheduler's
     * threads, which delayed responses share; another is answered {@code 429}, or an error over MCP.
     */
    public static final int MAX_CONCURRENT_CHECKS = 4;

    private static final String ROUTE_PREFIX = PATH_PREFIX + "/llm/";
    private static final ObjectMapper PARSER = ObjectMapperFactory.createObjectMapper();
    // the MCP text form: keeps empty arrays, so both surfaces write the same JSON
    private static final ObjectMapper WRITER = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();

    private final HttpState httpState;
    // made on first use: HttpState makes this before its configuration is set
    private volatile Semaphore running;
    private int limit;

    public AgentRunChecks(HttpState httpState) {
        this.httpState = httpState;
    }

    Semaphore running() {
        Semaphore semaphore = running;
        if (semaphore == null) {
            synchronized (this) {
                if (running == null) {
                    Integer threads = httpState.getConfiguration().actionHandlerThreadCount();
                    limit = Math.max(1, Math.min(MAX_CONCURRENT_CHECKS, (threads != null ? threads : 2 * MAX_CONCURRENT_CHECKS) / 2));
                    running = new Semaphore(limit);
                }
                semaphore = running;
            }
        }
        return semaphore;
    }

    /** How many checks may run at once. */
    int limit() {
        running();
        return limit;
    }

    private String tooMany() {
        return "too many agent run checks are running: at most " + limit() + " run at once, so try again shortly";
    }

    /**
     * More checks are running than may run at once.
     */
    public static final class TooManyChecksException extends InvalidCheckException {
        public TooManyChecksException(String message) {
            super(message);
        }
    }

    // an MCP check: counted against the same limit as REST
    private Result limited(java.util.function.Supplier<Result> check) {
        if (!running().tryAcquire()) {
            throw new TooManyChecksException(tooMany());
        }
        try {
            return check.get();
        } finally {
            running.release();
        }
    }

    /**
     * A check's JSON, and the REST status it is answered with.
     */
    public static final class Result {
        private final ObjectNode json;
        private final int statusCode;

        Result(ObjectNode json, int statusCode) {
            this.json = json;
            this.statusCode = statusCode;
        }

        public ObjectNode getJson() {
            return json;
        }

        public int getStatusCode() {
            return statusCode;
        }
    }

    /**
     * Input a check cannot run with; its message says what to change.
     */
    public static class InvalidCheckException extends IllegalArgumentException {
        public InvalidCheckException(String message) {
            super(message);
        }
    }

    /**
     * A {@code provider} MockServer has no codec for.
     */
    public static final class UnsupportedProviderException extends InvalidCheckException {
        private final String provider;

        public UnsupportedProviderException(String provider) {
            super("unsupported LLM provider: " + provider);
            this.provider = provider;
        }

        public String getProvider() {
            return provider;
        }
    }

    // --- REST ---

    /**
     * Answers {@code PUT /mockserver/llm/<check>}. Blocks while the log is read; call it off the event loop.
     */
    public HttpResponse handle(HttpRequest request) {
        String path = request.getPath() != null ? request.getPath().getValue() : "";
        String check = path.startsWith(ROUTE_PREFIX) ? path.substring(ROUTE_PREFIX.length()) : path;
        if (!running().tryAcquire()) {
            return MockServerError.error(ErrorKind.TOO_MANY_REQUESTS, tooMany())
                .fix("wait for a check to finish, then send this one again; at most " + limit() + " checks run at once, set from actionHandlerThreadCount")
                .build()
                .toResponse(request, ErrorForm.JSON);
        }
        String body = null;
        try {
            body = request.getBodyAsString();
            Result result;
            switch (check) {
                case "verifyAgentRun":
                    result = verifyAgentRunNow(bodyNode(body));
                    break;
                case "verifyToolCall":
                    result = verifyToolCall(bodyObject(body), true);
                    break;
                case "verifyCostBudget":
                    result = verifyCostBudget(bodyObject(body), true);
                    break;
                case "verifyStructuredOutput":
                    result = verifyStructuredOutput(bodyObject(body), true, true);
                    break;
                case "explainAgentRun":
                    result = explainAgentRun(bodyObject(body), true);
                    break;
                default:
                    return MockServerError.error(ErrorKind.UNKNOWN_ENDPOINT, "no agent run check is at this path")
                        .fix("use one of PUT " + ROUTE_PREFIX + "verifyAgentRun, verifyToolCall, verifyCostBudget, verifyStructuredOutput or explainAgentRun")
                        .build()
                        .toResponse(request, ErrorForm.JSON);
            }
            return response()
                .withStatusCode(result.getStatusCode())
                .withBody(WRITER.writerWithDefaultPrettyPrinter().writeValueAsString(result.getJson()), MediaType.JSON_UTF_8);
        } catch (JsonProcessingException e) {
            return MockServerError.malformedJson(e).toResponse(request, ErrorForm.JSON);
        } catch (InvalidCheckException e) {
            return refused(check, e, body).toResponse(request, ErrorForm.JSON);
        } catch (AgentRunVerifier.EventLogUnreadableException e) {
            return eventLogUnreadable().toResponse(request, ErrorForm.JSON);
        } catch (Exception e) {
            if (ControlPlaneFailureResponse.isClientError(e)) {
                return refused(check, new InvalidCheckException(e.getMessage()), body).toResponse(request, ErrorForm.JSON);
            }
            return ControlPlaneFailureResponse.faultResponse(httpState.getMockServerLogger(), request, e,
                MockServerError.error(ErrorKind.INTERNAL_ERROR, "the agent run check failed").build(), ErrorForm.JSON);
        } finally {
            running.release();
        }
    }

    /**
     * The error for {@code refused}, input {@code check} cannot run with, located at the field its message names.
     */
    public static MockServerError refused(String check, InvalidCheckException refused, String body) {
        if (refused instanceof TooManyChecksException) {
            return MockServerError.error(ErrorKind.TOO_MANY_REQUESTS, refused.getMessage())
                .fix("wait for a check to finish, then send this one again")
                .build();
        }
        MockServerError.Builder error = MockServerError.error(ErrorKind.INVALID_REQUEST, "invalid " + check + " request");
        if (refused instanceof UnsupportedProviderException) {
            List<String> names = ProviderCodecRegistry.getInstance().supportedProviderNames();
            String supported = String.join(", ", names);
            String provider = ((UnsupportedProviderException) refused).getProvider();
            error.problem(SchemaProblem.problem(SchemaProblem.Kind.ENUM, "is not a provider MockServer has a codec for, found " + quoted(provider) + caseHint(provider, names))
                    .location("$.provider").pointer("/provider").expected(supported)
                    .found(provider).build())
                .fix("give provider as AUTO, to detect it, or one of " + supported);
        } else {
            error.problem(ArgumentProblems.problem(refused.getMessage(), null));
        }
        if (body != null) {
            error.credentials(org.mockserver.error.Credentials.in(body));
        }
        return error.build();
    }

    private static String quoted(String value) {
        return SchemaProblems.quote(SchemaProblems.shorten(String.valueOf(value), MockServerError.MAX_VALUE_CHARACTERS));
    }

    // provider names are matched exactly, so "openai" is not OPENAI
    private static String caseHint(String provider, List<String> names) {
        if (provider == null || provider.equals(provider.toUpperCase(java.util.Locale.ROOT))) {
            return "";
        }
        String upper = provider.trim().toUpperCase(java.util.Locale.ROOT);
        return "; provider names are upper case" + (names.contains(upper) ? ", such as " + quoted(upper) : "");
    }

    /**
     * The error for a log that could not be read in time: {@code 503}, naming the setting that bounds the wait.
     */
    public static MockServerError eventLogUnreadable() {
        return MockServerError.error(ErrorKind.TIMED_OUT, "the event log could not be read in time")
            .fix("check again when the server is less busy, or raise maxFutureTimeoutInMillis")
            .build();
    }

    private static JsonNode bodyNode(String body) throws JsonProcessingException {
        if (body == null || body.trim().isEmpty()) {
            return PARSER.createObjectNode();
        }
        return PARSER.readTree(body);
    }

    private static JsonNode bodyObject(String body) throws JsonProcessingException {
        JsonNode node = bodyNode(body);
        if (node == null || !node.isObject()) {
            throw new InvalidCheckException("the request body must be a JSON object");
        }
        return node;
    }

    // --- verifyAgentRun ---

    /**
     * @throws IllegalArgumentException when the verification is not valid, naming the field
     */
    public Result verifyAgentRun(String json) {
        AgentRunVerification verification;
        try {
            verification = AgentRunVerification.fromJson(json);
        } catch (IllegalArgumentException e) {
            throw new InvalidCheckException(e.getMessage());
        }
        return verdict(verification);
    }

    /** The check as the MCP tool takes it, counted against the same limit as REST. */
    public Result verifyAgentRun(JsonNode json) {
        return limited(() -> verifyAgentRunNow(json));
    }

    private Result verifyAgentRunNow(JsonNode json) {
        AgentRunVerification verification;
        try {
            verification = AgentRunVerification.fromJson(json);
        } catch (IllegalArgumentException e) {
            throw new InvalidCheckException(e.getMessage());
        }
        return verdict(verification);
    }

    public AgentRunVerdict verify(AgentRunVerification verification) {
        return verifier().verify(verification);
    }

    private Result verdict(AgentRunVerification verification) {
        AgentRunVerdict verdict = verify(verification);
        return new Result(verdict.toJson(PARSER), verdict.httpStatusCode());
    }

    private AgentRunVerifier verifier() {
        return new AgentRunVerifier(httpState.getMockServerLog(), httpState.getConfiguration(), httpState.getMockServerLogger());
    }

    // --- verifyToolCall ---

    private static final Set<String> TOOL_CALL_FIELDS = Set.of("provider", "toolName", "argumentsRegex", "atLeast", "atMost", "path", "run");
    private static final Set<String> STRUCTURED_OUTPUT_FIELDS = Set.of("provider", "schema", "path", "run");
    private static final Set<String> COST_BUDGET_FIELDS = Set.of("provider", "maxCostUsd", "model", "path", "run");
    private static final Set<String> EXPLAIN_FIELDS = Set.of("provider", "path", "run", "isolationType", "isolationKey", "isolationValue");

    /** The check as the MCP tool takes it: fields it does not know are ignored, except a misspelt run. */
    public Result verifyToolCall(JsonNode params) {
        return limited(() -> verifyToolCall(params, false));
    }

    /**
     * Counts the tool's calls as {@code verifyAgentRun} counts them, on the same evidence: every recorded call,
     * including those the last reply asked for, and never a pass on evidence that cannot prove an upper bound.
     *
     * @param strict whether a field the check does not know is refused, as REST refuses it
     */
    Result verifyToolCall(JsonNode params, boolean strict) {
        fields(params, TOOL_CALL_FIELDS, strict);
        String providerStr = requireProvider(params);
        String toolName = params.path("toolName").asText(null);
        if (toolName == null || toolName.trim().isEmpty()) {
            throw new InvalidCheckException("'toolName' is required and must not be blank");
        }
        String path = emptyToNull(params.path("path").asText(null));
        String argumentsRegex = emptyToNull(params.path("argumentsRegex").asText(null));
        int atLeast = params.path("atLeast").isIntegralNumber() ? params.path("atLeast").asInt() : 1;
        Integer atMost = params.path("atMost").isIntegralNumber() ? params.path("atMost").asInt() : null;
        if (atLeast < 0 || atMost != null && atMost < 0) {
            throw new InvalidCheckException("'atLeast' and 'atMost' must not be negative");
        }
        if (atMost != null && atMost < atLeast) {
            throw new InvalidCheckException("'atMost' must be greater than or equal to 'atLeast'");
        }
        Pattern pattern;
        try {
            pattern = argumentsRegex != null ? Pattern.compile(argumentsRegex) : null;
        } catch (PatternSyntaxException e) {
            throw new InvalidCheckException("'argumentsRegex' is not a valid regex: " + e.getDescription());
        }
        AgentRunSelector run = run(params);
        Provider provider = "AUTO".equalsIgnoreCase(providerStr.trim()) ? null : requireCodec(providerStr);

        AgentRunVerification verification = AgentRunVerification.ofCheck(provider, run,
            List.of(AgentRunVerification.ExpectedTool.toolCall(toolName, pattern, atLeast, atMost)), null, path, null);
        AgentRunVerifier.Inspection inspection = new AgentRunVerifier.Inspection();
        AgentRunVerdict verdict = verifier().verify(verification, inspection);
        int count = inspection.toolCounts.length > 0 ? inspection.toolCounts[0] : 0;

        ObjectNode resultNode = verdictHead(verdict);
        resultNode.put("toolName", toolName);
        resultNode.put("provider", provider != null ? provider.name() : detected(inspection));
        resultNode.put("count", count);
        resultNode.put("atLeast", atLeast);
        if (atMost != null) {
            resultNode.put("atMost", atMost);
        }
        resultNode.put("satisfied", verdict.isPassed());
        if (!verdict.isPassed()) {
            // deprecated: kept for existing callers, and the same explanation as text
            resultNode.put("message", resultNode.path("text").asText());
        }
        problems(resultNode, verdict);
        return verdictResult(recorded(inspection).masked(resultNode, run), verdict);
    }

    // --- verifyStructuredOutput ---

    /** The check as the MCP tool takes it: fields it does not know are ignored, except a misspelt run. */
    public Result verifyStructuredOutput(JsonNode params, boolean inlineSchemaOnly) {
        return limited(() -> verifyStructuredOutput(params, inlineSchemaOnly, false));
    }

    /**
     * Fails when a model call's output does not conform; passes only when every model call's reply was read whole, at
     * least one had output, and the log lost nothing.
     *
     * @param inlineSchemaOnly whether {@code schema} must be the schema itself, as a JSON object or its text
     */
    Result verifyStructuredOutput(JsonNode params, boolean inlineSchemaOnly, boolean strict) {
        fields(params, STRUCTURED_OUTPUT_FIELDS, strict);
        String providerStr = requireProvider(params);
        Provider provider = parseProvider(providerStr);
        if (provider == null) {
            throw new UnsupportedProviderException(providerStr);
        }
        JsonNode schema = params.path("schema");
        if (schema.isMissingNode() || schema.isNull() || schema.isTextual() && schema.asText().trim().isEmpty()
            || !inlineSchemaOnly && schema.isContainerNode()) {
            throw new InvalidCheckException("'schema' is required and must not be blank");
        }
        LlmClient client = runtimeClient(provider);
        JsonSchemaValidator validator = schemaValidator(schema, inlineSchemaOnly);
        String path = emptyToNull(params.path("path").asText(null));
        AgentRunSelector run = run(params);

        AgentRunVerifier.Inspection inspection = new AgentRunVerifier.Inspection();
        AgentRunVerdict read = verifier().verify(AgentRunVerification.ofCheck(provider, run, null, null, path, null), inspection);
        Recorded recorded = recorded(inspection);
        UnaryOperator<String> scrub = recorded.scrubber();

        int checked = 0;
        int conforming = 0;
        int skipped = 0;
        List<String> unread = new ArrayList<>();
        List<AgentRunVerdict.Problem> problems = new ArrayList<>();
        ArrayNode results = PARSER.createArrayNode();
        BoundedValidationErrors.Budget reportBudget = new BoundedValidationErrors.Budget();
        for (AgentRunVerifier.Exchange call : inspection.calls) {
            if (call.failed()) {
                skipped++;
                continue;
            }
            String notWhole = call.response == null ? LlmResponseToolCalls.notRecordedReason(call.streamedBy) : LlmResponseToolCalls.cutShort(call.response);
            if (notWhole != null) {
                unread.add("model call " + call.number + ": " + notWhole);
                continue;
            }
            String outputText;
            try {
                outputText = client.parseCompletionResponse(call.response).getText();
            } catch (Exception e) {
                outputText = null;
            }
            if (outputText == null || outputText.trim().isEmpty()) {
                skipped++;
                continue;
            }
            checked++;
            String error = validator.isValid(outputText, false);
            boolean conforms = error == null || error.isEmpty();
            ObjectNode entry = PARSER.createObjectNode();
            if (call.request.getPath() != null) {
                entry.put("path", call.request.getPath().getValue());
            }
            entry.put("conforms", conforms);
            if (conforms) {
                conforming++;
            } else {
                String kept = reportBudget.keep(error);
                entry.put("error", kept);
                problems.add(new AgentRunVerdict.Problem(AgentRunVerdict.Problem.Kind.NOT_CONFORMING, "$.schema", "output conforming to the schema",
                    "model call " + call.number + "'s output", scrub.apply("model call " + call.number + "'s output does not conform: " + kept),
                    "Check the agent's prompt or response_format asks for this schema", null));
            }
            results.add(entry);
        }

        AgentRunVerdict.Result result;
        String summary;
        if (checked > conforming) {
            result = AgentRunVerdict.Result.FAIL;
            summary = (checked - conforming) + " of " + checked + " outputs do not conform to the schema";
        } else if (read.getResult() != AgentRunVerdict.Result.PASS) {
            result = read.getResult();
            summary = read.getSummary();
            problems.addAll(read.getProblems());
        } else {
            for (AgentRunVerifier.Gap gap : inspection.gaps) {
                problems.add(new AgentRunVerdict.Problem(AgentRunVerdict.Problem.Kind.INCOMPLETE_EVIDENCE, "$.schema", null, null,
                    scrub.apply(gap.message), scrub.apply(gap.hint), null));
            }
            for (String reason : unread) {
                problems.add(new AgentRunVerdict.Problem(AgentRunVerdict.Problem.Kind.INCOMPLETE_EVIDENCE, "$.schema", null, null,
                    scrub.apply(reason + ", so its output is not known"), "Check the run's model calls are recorded whole: unset maxLoggedBodyBytes", null));
            }
            if (checked == 0) {
                problems.add(new AgentRunVerdict.Problem(AgentRunVerdict.Problem.Kind.INCOMPLETE_EVIDENCE, "$.schema", null, null,
                    "no model call's reply had output to check", "Check the run's replies carry text, or filter by path", null));
            }
            result = problems.isEmpty() ? AgentRunVerdict.Result.PASS : AgentRunVerdict.Result.INCONCLUSIVE;
            summary = result == AgentRunVerdict.Result.PASS ? "all " + checked + " outputs conform to the schema"
                : "inconclusive: " + problems.get(0).getMessage();
        }
        problems = problems.subList(0, Math.min(problems.size(), AgentRunVerifier.MAX_PROBLEMS));

        ObjectNode resultNode = head(result, scrub.apply(summary), problems);
        resultNode.put("provider", provider.name());
        resultNode.put("checked", checked);
        resultNode.put("conforming", conforming);
        resultNode.put("nonConforming", checked - conforming);
        resultNode.put("skippedNoOutput", skipped);
        resultNode.put("allConform", result == AgentRunVerdict.Result.PASS);
        resultNode.set("results", results);
        ArrayNode problemsNode = resultNode.putArray("problems");
        problems.forEach(problem -> problemsNode.add(problem.toJson(PARSER)));
        return verdictResult(recorded.masked(resultNode, run), result);
    }

    private JsonSchemaValidator schemaValidator(JsonNode schema, boolean inlineSchemaOnly) {
        MockServerLogger logger = httpState.getMockServerLogger();
        if (!inlineSchemaOnly) {
            try {
                return new JsonSchemaValidator(logger, schema.asText());
            } catch (Exception e) {
                throw new InvalidCheckException("'schema' is not a valid JSON Schema: " + e.getMessage());
            }
        }
        JsonNode schemaNode = schema;
        if (schema.isTextual()) {
            try {
                schemaNode = PARSER.readTree(schema.asText());
            } catch (JsonProcessingException e) {
                schemaNode = null;
            }
        }
        if (schemaNode == null || !schemaNode.isObject()) {
            throw new InvalidCheckException("'schema' must be a JSON Schema given inline, as a JSON object or its text");
        }
        try {
            return new JsonSchemaValidator(logger, schemaNode.toString(), schemaNode);
        } catch (Exception e) {
            throw new InvalidCheckException("'schema' is not a valid JSON Schema: " + e.getMessage());
        }
    }

    // --- verifyCostBudget ---

    /** The check as the MCP tool takes it: fields it does not know are ignored, except a misspelt run. */
    public Result verifyCostBudget(JsonNode params) {
        return limited(() -> verifyCostBudget(params, false));
    }

    /**
     * Prices the model calls as {@code verifyAgentRun} prices them: passes only when the most they can have cost is
     * within the budget, and is inconclusive when a call cannot be priced or the log lost entries.
     */
    Result verifyCostBudget(JsonNode params, boolean strict) {
        fields(params, COST_BUDGET_FIELDS, strict);
        String providerStr = requireProvider(params);
        Provider provider = parseProvider(providerStr);
        if (provider == null) {
            throw new UnsupportedProviderException(providerStr);
        }
        JsonNode maxCostNode = params.path("maxCostUsd");
        if (maxCostNode.isMissingNode() || maxCostNode.isNull() || !maxCostNode.isNumber()) {
            throw new InvalidCheckException("'maxCostUsd' is required and must be a number");
        }
        BigDecimal maxCostUsd = maxCostNode.decimalValue();
        if (maxCostUsd.signum() < 0) {
            throw new InvalidCheckException("'maxCostUsd' must not be negative");
        }
        runtimeClient(provider);
        String modelOverride = emptyToNull(params.path("model").asText(null));
        String path = emptyToNull(params.path("path").asText(null));
        AgentRunSelector run = run(params);

        AgentRunVerifier.Inspection inspection = new AgentRunVerifier.Inspection();
        AgentRunVerdict verdict = verifier().verify(AgentRunVerification.ofCheck(provider, run, null, maxCostUsd, path, modelOverride), inspection);

        int checked = 0;
        int skipped = 0;
        int unpriceable = 0;
        long totalInputTokens = 0;
        long totalOutputTokens = 0;
        ArrayNode results = PARSER.createArrayNode();
        for (AgentRunVerifier.Exchange call : inspection.priced) {
            AgentRunVerifier.Priced price = call.price;
            if (price == null || price.reasonWithoutUsage != null) {
                skipped++;
                continue;
            }
            checked++;
            totalInputTokens += price.inputTokens;
            totalOutputTokens += price.outputTokens;
            ObjectNode entry = PARSER.createObjectNode();
            if (call.request.getPath() != null) {
                entry.put("path", call.request.getPath().getValue());
            }
            String model = modelOverride != null ? modelOverride : price.model;
            if (model != null) {
                entry.put("model", model);
            }
            entry.put("inputTokens", price.inputTokens);
            entry.put("outputTokens", price.outputTokens);
            entry.put("priceable", price.low != null);
            if (price.low == null) {
                unpriceable++;
            } else {
                if (price.high != null) {
                    entry.set("costUsd", AgentRunVerdict.plainCost(price.high, true));
                }
                if (price.high == null || price.low.compareTo(price.high) < 0) {
                    entry.set("costLowUsd", AgentRunVerdict.plainCost(price.low, false));
                }
            }
            results.add(entry);
        }

        ObjectNode resultNode = verdictHead(verdict);
        resultNode.put("provider", provider.name());
        if (modelOverride != null) {
            resultNode.put("model", modelOverride);
        }
        resultNode.put("checked", checked);
        resultNode.put("skippedNoUsage", skipped);
        resultNode.put("unpriceable", unpriceable);
        resultNode.put("totalInputTokens", totalInputTokens);
        resultNode.put("totalOutputTokens", totalOutputTokens);
        AgentRunVerdict.Observed observed = verdict.getObserved();
        BigDecimal total = observed.getCostUsd() != null ? observed.getCostUsd() : observed.getCostLowUsd();
        resultNode.set("totalCostUsd", AgentRunVerdict.plainCost(total != null ? total : BigDecimal.ZERO, observed.getCostUsd() != null));
        if (observed.getCostLowUsd() != null) {
            resultNode.set("totalCostLowUsd", AgentRunVerdict.plainCost(observed.getCostLowUsd(), false));
        }
        resultNode.set("maxCostUsd", AgentRunVerdict.plainCost(maxCostUsd, false));
        boolean overBudget = verdict.getProblems().stream().anyMatch(problem -> problem.getKind() == AgentRunVerdict.Problem.Kind.OVER_BUDGET);
        resultNode.put("withinBudget", !overBudget);
        // withinBudget decides the check only when the cost seen is over the budget, or its upper bound is within it
        resultNode.put("budgetCheckAuthoritative", overBudget || verdict.isPassed());
        resultNode.set("results", results);
        problems(resultNode, verdict);
        return verdictResult(recorded(inspection).masked(resultNode, run), verdict);
    }

    // --- explainAgentRun ---

    /**
     * Summarises the run; {@code isolationType}, {@code isolationKey} and {@code isolationValue} are accepted in place
     * of {@code run}, all three together.
     */
    public Result explainAgentRun(JsonNode params) {
        return limited(() -> explainAgentRun(params, false));
    }

    Result explainAgentRun(JsonNode params, boolean strict) {
        fields(params, EXPLAIN_FIELDS, strict);
        String providerStr = requireProvider(params);
        String path = emptyToNull(params.path("path").asText(null));
        AgentRunSelector run = run(params);
        AgentRunSelector isolation = isolationAlias(params);
        if (run != null && isolation != null) {
            throw new InvalidCheckException("give 'run' or isolationType, isolationKey and isolationValue, not both");
        }
        AgentRunSelector selector = run != null ? run : isolation;
        Recorded recorded = recordedRequests(selector, path);
        Provider provider = resolveProviderOrAuto(providerStr, recorded.requests);

        AgentRunAnalyzer analyzer = new AgentRunAnalyzer();
        Optional<AgentRunAnalyzer.RunSummary> summaryOpt = analyzer.summarise(recorded.requests, provider);

        ObjectNode resultNode = PARSER.createObjectNode();
        resultNode.put("provider", provider.name());
        if (!summaryOpt.isPresent()) {
            resultNode.put("message", "no decodable " + provider + " conversation found in recorded requests");
            resultNode.put("messageCount", 0);
            return new Result(recorded.masked(resultNode, selector), 200);
        }
        AgentRunAnalyzer.RunSummary summary = summaryOpt.get();
        resultNode.put("messageCount", summary.getMessageCount());
        resultNode.put("assistantTurnCount", summary.getAssistantTurnCount());
        ArrayNode toolCalls = resultNode.putArray("toolCallSequence");
        summary.getToolCallSequence().forEach(toolCalls::add);
        ArrayNode toolResults = resultNode.putArray("toolResultsFor");
        summary.getToolResultsFor().forEach(toolResults::add);
        resultNode.put("latestMessageRole", summary.getLatestMessageRole());

        AgentRunAnalyzer.CallGraph graph = analyzer.buildCallGraph(recorded.maskedRequests(), provider);
        ObjectNode graphNode = resultNode.putObject("callGraph");
        ArrayNode graphNodes = graphNode.putArray("nodes");
        for (AgentRunAnalyzer.GraphNode node : graph.getNodes()) {
            ObjectNode n = graphNodes.addObject();
            n.put("id", node.getId());
            n.put("kind", node.getKind());
            n.put("label", node.getLabel());
        }
        ArrayNode graphEdges = graphNode.putArray("edges");
        for (AgentRunAnalyzer.GraphEdge edge : graph.getEdges()) {
            ObjectNode e = graphEdges.addObject();
            e.put("from", edge.getFrom());
            e.put("to", edge.getTo());
            e.put("kind", edge.getKind());
        }
        return new Result(recorded.masked(resultNode, selector), 200);
    }

    private static AgentRunSelector isolationAlias(JsonNode params) {
        String type = blankToNull(params.path("isolationType").asText(null));
        String key = blankToNull(params.path("isolationKey").asText(null));
        String value = blankToNull(params.path("isolationValue").asText(null));
        if (type == null && key == null && value == null) {
            return null;
        }
        if (type == null || key == null || value == null) {
            List<String> missing = new ArrayList<>();
            if (type == null) {
                missing.add("isolationType");
            }
            if (key == null) {
                missing.add("isolationKey");
            }
            if (value == null) {
                missing.add("isolationValue");
            }
            throw new InvalidCheckException("isolationType, isolationKey and isolationValue go together, and "
                + String.join(" and ", missing) + (missing.size() == 1 ? " is" : " are") + " missing: give all three, or 'run'");
        }
        switch (type.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "header":
                return new AgentRunSelector(AgentRunSelector.Source.HEADER, key, value);
            case "query_parameter":
            case "queryparameter":
                return new AgentRunSelector(AgentRunSelector.Source.QUERY_PARAMETER, key, value);
            case "cookie":
                return new AgentRunSelector(AgentRunSelector.Source.COOKIE, key, value);
            default:
                throw new InvalidCheckException("isolationType must be one of: header, query_parameter, cookie");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value;
    }

    // --- shared ---

    private static Result verdictResult(ObjectNode json, AgentRunVerdict verdict) {
        return verdictResult(json, verdict.getResult());
    }

    private static Result verdictResult(ObjectNode json, AgentRunVerdict.Result result) {
        return new Result(json, result == AgentRunVerdict.Result.PASS ? 202 : 406);
    }

    // result, passed, summary and text first, as every check's reply has them
    private static ObjectNode head(AgentRunVerdict.Result result, String summary, List<AgentRunVerdict.Problem> problems) {
        ObjectNode node = PARSER.createObjectNode();
        node.put("result", result.name());
        node.put("passed", result == AgentRunVerdict.Result.PASS);
        node.put("summary", summary);
        node.put("text", AgentRunVerdict.text(result, summary, problems));
        return node;
    }

    private static ObjectNode verdictHead(AgentRunVerdict verdict) {
        return head(verdict.getResult(), verdict.getSummary(), verdict.getProblems());
    }

    private static void problems(ObjectNode node, AgentRunVerdict verdict) {
        ArrayNode problems = node.putArray("problems");
        verdict.getProblems().forEach(problem -> problems.add(problem.toJson(PARSER)));
    }

    /**
     * Refuses a field the check does not know, over REST; over MCP, where callers have sent extra fields, refuses only
     * one that is probably a misspelt run filter, since that would check the whole log instead of the run.
     */
    private static void fields(JsonNode params, Set<String> known, boolean strict) {
        try {
            if (strict) {
                AgentRunVerification.refuseUnknownFields(params, known, "$");
                return;
            }
            Set<String> filters = new java.util.HashSet<>(known);
            filters.retainAll(Set.of("run", "isolationType", "isolationKey", "isolationValue"));
            for (Iterator<String> names = params.fieldNames(); names.hasNext(); ) {
                String field = names.next();
                String meant = known.contains(field) ? null : AgentRunVerification.closestField(field, filters);
                if (meant != null) {
                    throw new IllegalArgumentException("unknown field '" + field + "': did you mean '" + meant + "'? A misspelt run filter would check every request");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new InvalidCheckException(e.getMessage());
        }
    }

    private Recorded recorded(AgentRunVerifier.Inspection inspection) {
        List<LogEventRequestAndResponse> pairs = new ArrayList<>();
        for (AgentRunVerifier.Exchange exchange : inspection.exchanges) {
            pairs.add(new LogEventRequestAndResponse().withHttpRequest(exchange.request).withHttpResponse(exchange.response));
        }
        return new Recorded(pairs);
    }

    private static String detected(AgentRunVerifier.Inspection inspection) {
        for (AgentRunVerifier.Exchange call : inspection.calls) {
            if (call.provider != null) {
                return call.provider.name();
            }
        }
        return "AUTO";
    }

    private static Provider requireCodec(String providerStr) {
        Provider provider = parseProvider(providerStr);
        if (provider == null) {
            throw new UnsupportedProviderException(providerStr);
        }
        return provider;
    }

    private static String requireProvider(JsonNode params) {
        String providerStr = params.path("provider").asText(null);
        if (providerStr == null || providerStr.trim().isEmpty()) {
            throw new InvalidCheckException("'provider' is required");
        }
        return providerStr;
    }

    private static AgentRunSelector run(JsonNode params) {
        JsonNode run = params.get("run");
        if (run == null) {
            return null;
        }
        if (run.isNull()) {
            throw new InvalidCheckException("$.run is null: give the run as {source, name, value}, or leave run out to check every recorded request");
        }
        try {
            return AgentRunSelector.fromJson(run, "$.run");
        } catch (IllegalArgumentException e) {
            throw new InvalidCheckException(e.getMessage());
        }
    }

    private static Provider parseProvider(String providerStr) {
        try {
            Provider provider = Provider.valueOf(providerStr.trim());
            return ProviderCodecRegistry.getInstance().lookup(provider).isPresent() ? provider : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Provider resolveProviderOrAuto(String providerStr, List<HttpRequest> requests) {
        if ("AUTO".equalsIgnoreCase(providerStr.trim())) {
            // host and body shape, as the optimisation report and dashboard detect it
            for (HttpRequest request : requests) {
                Provider detected = LlmProviderSniffer.detectForAnalysis(request, null).orElse(null);
                if (detected != null) {
                    return detected;
                }
            }
            throw new InvalidCheckException("could not auto-detect LLM provider from recorded request paths; specify the provider explicitly");
        }
        Provider provider = parseProvider(providerStr);
        if (provider == null) {
            throw new UnsupportedProviderException(providerStr);
        }
        return provider;
    }

    private static LlmClient runtimeClient(Provider provider) {
        Optional<LlmClient> client = LlmClientRegistry.getInstance().lookup(provider);
        if (!client.isPresent()) {
            throw new InvalidCheckException("no runtime client for provider " + provider + " to parse responses");
        }
        return client.get();
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    // --- reading the log ---

    /**
     * What a check read, and the masking its result needs.
     */
    private final class Recorded {
        final List<HttpRequest> requests = new ArrayList<>();
        final List<LogEventRequestAndResponse> pairs;

        Recorded(List<LogEventRequestAndResponse> pairs) {
            this.pairs = pairs;
            for (LogEventRequestAndResponse pair : pairs) {
                if (pair.getHttpRequest() instanceof HttpRequest) {
                    requests.add((HttpRequest) pair.getHttpRequest());
                }
            }
        }

        /**
         * Masks every text value: the credential values the exchanges carry where {@link FixtureRedactor} masks them
         * (and the configured body fields), then credential shapes. A run given by the caller is added, its value
         * hidden when it is a credential.
         */
        ObjectNode masked(ObjectNode result, AgentRunSelector run) {
            UnaryOperator<String> scrub = scrubber();
            scrubText(result, scrub);
            if (run != null) {
                result.set("run", run.toJson(PARSER, scrub));
            }
            return result;
        }

        /**
         * The requests with their bodies masked, for output that shortens text: a value cut short can no longer be
         * recognised, so it is masked before it is shortened.
         */
        List<HttpRequest> maskedRequests() {
            UnaryOperator<String> scrub = scrubber();
            List<HttpRequest> masked = new ArrayList<>();
            for (HttpRequest request : requests) {
                String body = request.getBodyAsString();
                masked.add(body == null ? request : request.shallowClone().withBody(scrub.apply(body)));
            }
            return masked;
        }

        private UnaryOperator<String> scrubber() {
            List<RequestDefinition> definitions = new ArrayList<>();
            List<HttpResponse> responses = new ArrayList<>();
            for (LogEventRequestAndResponse pair : pairs) {
                if (pair.getHttpRequest() != null) {
                    definitions.add(pair.getHttpRequest());
                }
                if (pair.getHttpResponse() != null) {
                    responses.add(pair.getHttpResponse());
                }
            }
            return AgentRunVerifier.masker(httpState.getConfiguration(), definitions, responses);
        }
    }

    private static void scrubText(JsonNode node, UnaryOperator<String> scrub) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (Iterator<Map.Entry<String, JsonNode>> fields = object.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (field.getValue().isTextual()) {
                    field.setValue(TextNode.valueOf(scrub.apply(field.getValue().asText())));
                } else {
                    scrubText(field.getValue(), scrub);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                if (array.get(i).isTextual()) {
                    array.set(i, TextNode.valueOf(scrub.apply(array.get(i).asText())));
                } else {
                    scrubText(array.get(i), scrub);
                }
            }
        }
    }

    // the summary reads a run's exchanges as the checks do, and without a run the requests /mockserver/retrieve returns
    private Recorded recordedRequests(AgentRunSelector run, String path) {
        if (run != null) {
            if (httpState.getConfiguration().clusterVerifyFanIn()) {
                throw new InvalidCheckException("'run' reads this node's log only, and clusterVerifyFanIn is on: use "
                    + "verify_agent_run (PUT /mockserver/llm/verifyAgentRun), which reports a run it cannot see whole as INCONCLUSIVE");
            }
            return new Recorded(verifier().recordedExchanges(run, path));
        }
        List<LogEventRequestAndResponse> pairs = new ArrayList<>();
        String body = retrieve(path);
        if (body != null && !body.trim().isEmpty()) {
            RequestDefinition[] definitions;
            try {
                definitions = new RequestDefinitionSerializer(httpState.getMockServerLogger()).deserializeArray(body);
            } catch (IllegalArgumentException e) {
                // no recorded requests: the serializer rejects an empty "[]"
                definitions = new RequestDefinition[0];
            }
            for (RequestDefinition definition : definitions) {
                if (definition instanceof HttpRequest) {
                    pairs.add(new LogEventRequestAndResponse().withHttpRequest((HttpRequest) definition));
                }
            }
        }
        return new Recorded(pairs);
    }

    private String retrieve(String path) {
        HttpRequest filter = HttpRequest.request();
        if (path != null && !path.isEmpty()) {
            filter.withPath(path);
        }
        HttpRequest retrieveRequest = HttpRequest.request()
            .withMethod("PUT")
            .withPath(PATH_PREFIX + "/retrieve")
            .withQueryStringParameter("type", "REQUESTS")
            .withQueryStringParameter("format", "JSON")
            .withBody(new RequestDefinitionSerializer(httpState.getMockServerLogger()).serialize(filter));
        return httpState.retrieve(retrieveRequest).getBodyAsString();
    }
}
