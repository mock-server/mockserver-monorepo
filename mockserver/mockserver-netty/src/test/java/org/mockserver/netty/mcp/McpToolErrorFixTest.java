package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * A tool error says what was wrong ({@code message}, worded as before), how to fix it ({@code fix}) and gives a
 * corrected call ({@code example}); and every such example is a call the tool really accepts.
 */
public class McpToolErrorFixTest {

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private HttpState httpState;
    private McpToolRegistry toolRegistry;

    @Before
    public void setUp() {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        httpState = new HttpState(configuration(), new MockServerLogger(), mock(Scheduler.class));
        toolRegistry = new McpToolRegistry(httpState, server);
    }

    @After
    public void tearDown() {
        httpState.stop();
    }

    @Test
    public void everyErrorExampleIsACallTheToolAccepts() throws Exception {
        Map<String, String> examples = new LinkedHashMap<>();
        examples.put("create_expectation", McpToolRegistry.CREATE_EXPECTATION_EXAMPLE);
        examples.put("create_expectation ", McpToolRegistry.CREATE_EXPECTATION_HEADERS_EXAMPLE);
        examples.put("create_expectation  ", McpToolRegistry.CREATE_EXPECTATION_LIFETIME_EXAMPLE);
        examples.put("verify_request", McpToolRegistry.VERIFY_REQUEST_EXAMPLE);
        examples.put("verify_request_sequence", McpToolRegistry.VERIFY_SEQUENCE_EXAMPLE);
        examples.put("retrieve_recorded_requests", McpToolRegistry.RETRIEVE_EXAMPLE);
        examples.put("retrieve_request_responses", McpToolRegistry.RETRIEVE_EXAMPLE);
        examples.put("retrieve_logs", McpToolRegistry.LOGS_EXAMPLE);
        examples.put("explain_unmatched_requests", McpToolRegistry.EXPLAIN_UNMATCHED_EXAMPLE);
        examples.put("clear_expectations", McpToolRegistry.CLEAR_EXAMPLE);
        examples.put("create_forward_expectation", McpToolRegistry.FORWARD_EXAMPLE);
        examples.put("raw_expectation", McpToolRegistry.RAW_EXPECTATION_EXAMPLE);
        examples.put("raw_verify", McpToolRegistry.RAW_VERIFY_EXAMPLE);

        for (Map.Entry<String, String> example : examples.entrySet()) {
            JsonNode result = toolRegistry.callTool(example.getKey().trim(), objectMapper.readTree(example.getValue()));

            assertThat(example.getKey() + " accepts " + example.getValue() + ": " + result, result.path("error").asBoolean(false), is(false));
        }
    }

    @Test
    public void openApiExampleIsWellFormedForTheTool() throws Exception {
        // not called: the example's spec URL is a placeholder, and fetching it would make the test depend on the network
        JsonNode example = objectMapper.readTree(McpToolRegistry.OPENAPI_EXAMPLE);
        JsonNode schemaProperties = toolRegistry.getTools().get("create_expectation_from_openapi").getInputSchema().path("properties");

        example.fieldNames().forEachRemaining(name -> assertThat(name, schemaProperties.has(name), is(true)));
        assertThat(example.path("specUrlOrPayload").isTextual(), is(true));
    }

    @Test
    public void createExpectationErrorsKeepTheirMessageAndAddAFixAndAnExample() throws Exception {
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"path\": \"/users/1\"}")),
            "'method' is required and must not be blank", "GET or POST", McpToolRegistry.CREATE_EXPECTATION_EXAMPLE);
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"method\": \"GET\"}")),
            "'path' is required and must not be blank", "starting with '/'", McpToolRegistry.CREATE_EXPECTATION_EXAMPLE);
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"method\": \"GET\", \"path\": \"/a\", \"statusCode\": \"404\"}")),
            "'statusCode' must be an integer", "not as the string \"404\"", McpToolRegistry.CREATE_EXPECTATION_EXAMPLE);
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"method\": \"GET\", \"path\": \"/a\", \"timeToLive\": \"60 SECOND\"}")),
            "'timeToLive' unit must be one of: DAYS, HOURS, MINUTES, SECONDS, MILLISECONDS, MICROSECONDS, NANOSECONDS", "\"60 SECONDS\"",
            McpToolRegistry.CREATE_EXPECTATION_LIFETIME_EXAMPLE);
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"method\": \"GET\", \"path\": \"/a\", \"times\": \"once\"}")),
            "'times' must be an integer", "as a JSON number", McpToolRegistry.CREATE_EXPECTATION_LIFETIME_EXAMPLE);
        assertFixable(toolRegistry.callTool("create_expectation", args("{\"method\": \"GET\", \"path\": \"/a\", \"responseHeaders\": \"Content-Type: text/plain\"}")),
            "'responseHeaders' must be an object mapping each header name to a string value, for example {\"Content-Type\": \"application/json\"}",
            "keys are header names", McpToolRegistry.CREATE_EXPECTATION_HEADERS_EXAMPLE);
        assertThat(activeExpectationCount(), is(0));
    }

    @Test
    public void generalCreateExpectationExampleIsMinimalAndOnlyLifetimeErrorsShowTimesAndTimeToLive() throws Exception {
        JsonNode minimal = objectMapper.readTree(McpToolRegistry.CREATE_EXPECTATION_EXAMPLE);
        JsonNode lifetime = objectMapper.readTree(McpToolRegistry.CREATE_EXPECTATION_LIFETIME_EXAMPLE);

        assertThat(fieldNames(minimal), contains("method", "path", "statusCode", "responseBody"));
        assertThat(fieldNames(lifetime), contains("method", "path", "statusCode", "responseBody", "times", "timeToLive"));
    }

    @Test
    public void verifyRequestErrorsExplainHowToExpressTheCount() throws Exception {
        assertFixable(toolRegistry.callTool("verify_request", args("{\"path\": \"/a\", \"atLeast\": 3, \"atMost\": 2}")),
            "'atMost' must be >= 'atLeast'", "For exactly N calls set both to N", McpToolRegistry.VERIFY_REQUEST_EXAMPLE);
        assertFixable(toolRegistry.callTool("verify_request", args("{\"path\": \"/a\", \"atLeast\": -1}")),
            "'atLeast' must be non-negative", "never happened", McpToolRegistry.VERIFY_REQUEST_EXAMPLE);
    }

    @Test
    public void sequenceErrorShowsTheObjectFormOfARequest() throws Exception {
        assertFixable(toolRegistry.callTool("verify_request_sequence", args("{\"requests\": [\"POST /orders\"]}")),
            "Each element of 'requests' must be an object", "not as a string such as \"GET /orders\"", McpToolRegistry.VERIFY_SEQUENCE_EXAMPLE);
    }

    @Test
    public void limitAndTypeErrorsGiveTheRangeAndTheChoice() throws Exception {
        assertFixable(toolRegistry.callTool("retrieve_recorded_requests", args("{\"limit\": 0}")),
            "'limit' must be between 1 and 500", "default of 50", McpToolRegistry.RETRIEVE_EXAMPLE);
        assertFixable(toolRegistry.callTool("explain_unmatched_requests", args("{\"limit\": 101}")),
            "'limit' must be between 1 and 100", "default of 10", McpToolRegistry.EXPLAIN_UNMATCHED_EXAMPLE);
        assertFixable(toolRegistry.callTool("clear_expectations", args("{\"type\": \"REQUESTS\"}")),
            "'type' must be one of: ALL, LOG, EXPECTATIONS", "keep the recorded requests", McpToolRegistry.CLEAR_EXAMPLE);
    }

    @Test
    public void forwardHostErrorSaysToLeaveOutTheScheme() throws Exception {
        assertFixable(toolRegistry.callTool("create_forward_expectation", args("{\"path\": \"/api\", \"host\": \" \"}")),
            "'host' is required and must not be blank", "not https://api.example.com", McpToolRegistry.FORWARD_EXAMPLE);
    }

    @Test
    public void rawExpectationSchemaErrorsPointAtTheSchemaAndExamplesResources() throws Exception {
        JsonNode result = toolRegistry.callTool("raw_expectation", args("{\"expectation\": {\"request\": {\"path\": \"/a\"}, \"httpResponse\": {}}}"));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("validationErrors").size(), greaterThan(0));
        assertThat(result.path("fix").asText(), containsString("mockserver://schema/expectation"));
        assertThat(result.path("fix").asText(), containsString("mockserver://examples"));
        assertThat(result.path("example"), is(objectMapper.readTree(McpToolRegistry.RAW_EXPECTATION_EXAMPLE)));
        assertThat(activeExpectationCount(), is(0));
    }

    @Test
    public void rawExpectationGivenAStringSaysToPassAnObject() throws Exception {
        assertFixable(toolRegistry.callTool("raw_expectation", args("{\"expectation\": \"{\\\"httpRequest\\\": {}}\"}")),
            null, "not as a string of JSON", McpToolRegistry.RAW_EXPECTATION_EXAMPLE);
    }

    @Test
    public void rawVerifyNamesEachSchemaErrorInsteadOfAGenericFailure() throws Exception {
        JsonNode result = toolRegistry.callTool("raw_verify", args("{\"verification\": {\"httpRequest\": {\"path\": \"/a\"}, \"times\": {\"atleast\": 1}}}"));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("message").asText(), startsWith("The verification does not match the MockServer verification schema"));
        assertThat(result.path("validationErrors").toString(), containsString("atleast"));
        assertThat(result.path("example"), is(objectMapper.readTree(McpToolRegistry.RAW_VERIFY_EXAMPLE)));
    }

    @Test
    public void rawVerifyWithoutAVerificationObjectSaysWhatToPass() throws Exception {
        assertFixable(toolRegistry.callTool("raw_verify", args("{}")),
            "'verification' must be a JSON object in MockServer verification format", "verify_request_sequence", McpToolRegistry.RAW_VERIFY_EXAMPLE);
    }

    @Test
    public void openApiWithoutASpecSaysWhatASpecCanBe() throws Exception {
        assertFixable(toolRegistry.callTool("create_expectation_from_openapi", args("{\"operationsAndResponses\": {\"listPets\": \"200\"}}")),
            "'specUrlOrPayload' is required and must be a non-blank string", "JSON or YAML document", McpToolRegistry.OPENAPI_EXAMPLE);
    }

    @Test
    public void openApiImportFailureSaysWhatToCheckWithoutEchoingTheParserError() throws Exception {
        JsonNode result = toolRegistry.callTool("create_expectation_from_openapi", args("{\"specUrlOrPayload\": \"{\\\"not\\\": \\\"a spec\\\"}\"}"));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("message").asText(), is("Failed to create expectations from OpenAPI"));
        assertThat(result.path("fix").asText(), containsString("retrieve_logs"));
    }

    @Test
    public void failedVerificationsCarryAHintAndPassingOnesDoNot() throws Exception {
        JsonNode failed = toolRegistry.callTool("verify_request", args("{\"path\": \"/never\", \"atLeast\": 1}"));
        JsonNode failedSequence = toolRegistry.callTool("verify_request_sequence", args(McpToolRegistry.VERIFY_SEQUENCE_EXAMPLE));
        JsonNode failedRaw = toolRegistry.callTool("raw_verify", args(McpToolRegistry.RAW_VERIFY_EXAMPLE));
        JsonNode passed = toolRegistry.callTool("verify_request", args("{\"path\": \"/never\", \"atLeast\": 0, \"atMost\": 0}"));

        for (JsonNode result : new JsonNode[]{failed, failedSequence, failedRaw}) {
            assertThat(result.toString(), result.path("verified").asBoolean(), is(false));
            assertThat(result.path("hint").asText(), is(McpToolRegistry.VERIFICATION_FAILED_HINT));
        }
        assertThat(passed.toString(), passed.path("verified").asBoolean(), is(true));
        assertThat(passed.has("hint"), is(false));
    }

    @Test
    public void descriptionsOfTheCoreToolsCarryAnExampleCall() {
        for (String tool : new String[]{"create_expectation", "verify_request", "verify_request_sequence", "raw_verify",
            "create_forward_expectation", "create_expectation_from_openapi"}) {
            assertThat(tool, toolRegistry.getTools().get(tool).getDescription(), containsString("Example: {"));
        }
        assertThat(toolRegistry.getTools().get("raw_expectation").getDescription(), containsString("mockserver://examples"));
    }

    private void assertFixable(JsonNode result, String message, String fixContains, String example) throws Exception {
        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        if (message != null) {
            assertThat(result.path("message").asText(), is(message));
        }
        assertThat(result.path("fix").asText(), containsString(fixContains));
        assertThat(result.path("example"), is(objectMapper.readTree(example)));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private ObjectNode args(String json) throws Exception {
        return (ObjectNode) objectMapper.readTree(json);
    }

    private int activeExpectationCount() {
        return httpState.getRequestMatchers().retrieveActiveExpectations(null).size();
    }
}
