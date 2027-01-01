package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.llm.analysis.AgentRunSelector;
import org.mockserver.llm.analysis.AgentRunVerification;
import org.mockserver.llm.analysis.AgentRunVerifier;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * The MCP side of the agent-run checks: verify_agent_run returns the core verdict unchanged, and the older LLM check
 * tools read one run when given {@code run}. A run filter that is partial or unknown is an error, never a check of the
 * whole log.
 */
public class McpAgentRunToolsTest {

    private static final String RUN_HEADER = "x-eval-run";
    private static final String PATH = "/v1/chat/completions";

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private Configuration configuration;
    private HttpState httpState;
    private McpToolRegistry toolRegistry;
    private McpSessionManager sessionManager;
    private McpRequestProcessor processor;

    @Before
    public void setUp() {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        configuration = configuration();
        httpState = new HttpState(configuration, new MockServerLogger(), mock(Scheduler.class));
        toolRegistry = new McpToolRegistry(httpState, server);
        sessionManager = new McpSessionManager(httpState.getMockServerLogger());
        processor = new McpRequestProcessor(httpState, server, sessionManager, toolRegistry);
    }

    @After
    public void tearDown() {
        sessionManager.shutdown();
        httpState.stop();
    }

    // ---- verify_agent_run ----

    @Test
    public void verifyAgentRunReturnsTheCoreVerdictUnchanged() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        ObjectNode arguments = verification("paris-1", "get_weather");

        JsonNode overMcp = toolRegistry.callTool("verify_agent_run", arguments);
        JsonNode core = new AgentRunVerifier(httpState.getMockServerLog(), httpState.getConfiguration(), null)
            .verify(AgentRunVerification.fromJson(arguments.toString()))
            .toJson(objectMapper);

        assertThat(overMcp.toString(), overMcp.path("result").asText(), is("PASS"));
        assertThat(overMcp.path("passed").asBoolean(), is(true));
        assertThat(overMcp.path("observed").path("toolCalls").toString(), is("[\"get_weather\"]"));
        assertThat(overMcp, is(core));
    }

    @Test
    public void verifyAgentRunReportsAFailedCheckAsANormalResult() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");

        JsonNode result = callOverMcp("verify_agent_run", verification("paris-1", "book_table"));

        assertThat(result.toString(), result.path("isError").asBoolean(), is(false));
        JsonNode verdict = objectMapper.readTree(result.path("content").get(0).path("text").asText());
        assertThat(verdict.path("result").asText(), is("FAIL"));
        assertThat(verdict.path("passed").asBoolean(), is(false));
        assertThat(verdict.path("problems").get(0).path("kind").asText(), is("MISSING_CALL"));
        assertThat(result.path("structuredContent"), is(verdict));
    }

    @Test
    public void verifyAgentRunReportsARunWithNoRequestsAsNotFoundNotAsAnError() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");

        JsonNode result = toolRegistry.callTool("verify_agent_run", verification("paris-9", "get_weather"));

        assertThat(result.toString(), result.has("error"), is(false));
        assertThat(result.path("passed").asBoolean(), is(false));
        assertThat(result.path("problems").get(0).path("kind").asText(), is("RUN_NOT_FOUND"));
    }

    @Test
    public void verifyAgentRunRejectsArgumentsThatNameNoRunOrNoCheck() throws Exception {
        ObjectNode noRun = verification("paris-1", "get_weather");
        noRun.remove("run");
        ObjectNode noCheck = verification("paris-1", "get_weather");
        noCheck.remove("expectedTools");
        ObjectNode unknownField = verification("paris-1", "get_weather").put("runs", 3);

        assertError(toolRegistry.callTool("verify_agent_run", noRun), "$.run is required");
        assertError(toolRegistry.callTool("verify_agent_run", noCheck), "at least one check is required");
        assertError(toolRegistry.callTool("verify_agent_run", unknownField), "unknown field 'runs'");
        JsonNode overMcp = callOverMcp("verify_agent_run", noRun);
        assertThat(overMcp.path("isError").asBoolean(), is(true));
    }

    @Test
    public void verifyAgentRunSchemaDescribesTheRestBody() {
        JsonNode schema = toolRegistry.getTools().get("verify_agent_run").getInputSchema();

        List<String> properties = fieldNames(schema.path("properties"));
        assertThat(properties, containsInAnyOrder("provider", "run", "order", "expectedTools", "maxToolCalls", "maxCostUsd", "path", "model"));
        assertThat(fieldNames(schema.path("properties").path("expectedTools").path("items").path("properties")),
            containsInAnyOrder("name", "arguments", "minCalls", "maxCalls"));
        assertThat(schema.path("required").toString(), is("[\"run\"]"));
        assertThat(schema.path("properties").path("order").path("enum").toString(), is("[\"STRICT\",\"IN_ORDER\",\"ANY_ORDER\"]"));
    }

    // ---- run on the older checks ----

    @Test
    public void verifyToolCallCountsOnlyTheNamedRun() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        logWeatherRun(RUN_HEADER, "tokyo-1", "Tokyo");

        JsonNode paris = toolRegistry.callTool("verify_tool_call", toolCall("Tokyo").set("run", run("paris-1")));
        JsonNode tokyo = toolRegistry.callTool("verify_tool_call", toolCall("Tokyo").set("run", run("tokyo-1")));

        assertThat(paris.toString(), paris.path("count").asInt(), is(0));
        assertThat(paris.path("satisfied").asBoolean(), is(false));
        assertThat(paris.path("run").path("value").asText(), is("paris-1"));
        assertThat(tokyo.toString(), tokyo.path("count").asInt(), is(1));
        assertThat(tokyo.path("satisfied").asBoolean(), is(true));
    }

    @Test
    public void aRunValueIsComparedLiterallyNotAsARegex() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");

        JsonNode toolCall = toolRegistry.callTool("verify_tool_call", toolCall("Paris").set("run", run("paris-.*")));
        JsonNode explained = toolRegistry.callTool("explain_agent_run", explain().set("run", run("paris-.*")));

        assertThat(toolCall.toString(), toolCall.path("count").asInt(), is(0));
        assertThat(explained.toString(), explained.path("messageCount").asInt(), is(0));
    }

    @Test
    public void verifyCostBudgetAndStructuredOutputReadOnlyTheNamedRun() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        logWeatherRun(RUN_HEADER, "tokyo-1", "Tokyo");
        ObjectNode cost = objectMapper.createObjectNode().put("provider", "OPENAI").put("maxCostUsd", 1.0);
        ObjectNode structured = objectMapper.createObjectNode().put("provider", "OPENAI").put("schema", "{\"type\": \"string\"}");

        JsonNode wholeLogCost = toolRegistry.callTool("verify_cost_budget", cost.deepCopy());
        JsonNode runCost = toolRegistry.callTool("verify_cost_budget", cost.deepCopy().set("run", run("paris-1")));
        JsonNode runOutput = toolRegistry.callTool("verify_structured_output", structured.deepCopy().set("run", run("tokyo-1")));

        assertThat(wholeLogCost.toString(), wholeLogCost.path("checked").asInt(), is(4));
        assertThat(runCost.toString(), runCost.path("checked").asInt(), is(2));
        assertThat(runCost.path("totalInputTokens").asLong(), is(100L));
        assertThat(runCost.path("run").path("value").asText(), is("paris-1"));
        assertThat(runOutput.toString(), runOutput.path("checked").asInt(), is(1));
        assertThat(runOutput.path("skippedNoOutput").asInt(), is(1));
        assertThat(runOutput.path("run").path("value").asText(), is("tokyo-1"));
    }

    @Test
    public void aPartialOrUnknownRunIsAnErrorOnEveryTool() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        List<ObjectNode> badRuns = List.of(
            objectMapper.createObjectNode().put("source", "path").put("name", "x").put("value", "y"),
            objectMapper.createObjectNode().put("source", "header").put("name", RUN_HEADER),
            objectMapper.createObjectNode().put("source", "header").put("name", RUN_HEADER).put("value", ""),
            objectMapper.createObjectNode().put("source", "header").put("name", RUN_HEADER).put("value", "paris-1").put("regex", true)
        );
        List<ObjectNode> calls = List.of(
            toolCall("Paris"),
            objectMapper.createObjectNode().put("provider", "OPENAI").put("maxCostUsd", 1.0),
            objectMapper.createObjectNode().put("provider", "OPENAI").put("schema", "{\"type\": \"string\"}"),
            explain(),
            verification("paris-1", "get_weather")
        );
        List<String> tools = List.of("verify_tool_call", "verify_cost_budget", "verify_structured_output", "explain_agent_run", "verify_agent_run");

        for (int i = 0; i < tools.size(); i++) {
            for (ObjectNode badRun : badRuns) {
                JsonNode result = toolRegistry.callTool(tools.get(i), calls.get(i).deepCopy().set("run", badRun));
                assertError(result, "$.run");
            }
            JsonNode notAnObject = toolRegistry.callTool(tools.get(i), calls.get(i).deepCopy().put("run", "paris-1"));
            assertError(notAnObject, "$.run must be an object");
        }
    }

    // ---- explain_agent_run and its older fields ----

    @Test
    public void explainAgentRunTakesRunOrItsOlderFieldsWithTheSameResult() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        logWeatherRun(RUN_HEADER, "tokyo-1", "Tokyo");

        JsonNode byRun = toolRegistry.callTool("explain_agent_run", explain().set("run", run("tokyo-1")));
        JsonNode byAliases = toolRegistry.callTool("explain_agent_run", explain()
            .put("isolationType", "header").put("isolationKey", RUN_HEADER).put("isolationValue", "tokyo-1"));

        assertThat(byRun.toString(), byRun.path("messageCount").asInt(), is(3));
        assertThat(byRun.path("callGraph").toString(), containsString("Tokyo"));
        assertThat(byRun.path("callGraph").toString(), not(containsString("Paris")));
        assertThat(byAliases, is(byRun));
    }

    @Test
    public void explainAgentRunReadsAQueryParameterRunByItsOlderName() throws Exception {
        logWeatherRun(null, "run-7", "Lima");

        JsonNode result = toolRegistry.callTool("explain_agent_run", explain()
            .put("isolationType", "query_parameter").put("isolationKey", "run").put("isolationValue", "run-7"));

        assertThat(result.toString(), result.path("messageCount").asInt(), is(3));
        assertThat(result.path("run").path("source").asText(), is("queryParameter"));
    }

    @Test
    public void explainAgentRunRefusesAPartialUnknownOrDoubleFilter() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");

        assertError(toolRegistry.callTool("explain_agent_run", explain().put("isolationType", "header").put("isolationKey", RUN_HEADER)),
            "isolationValue is missing");
        assertError(toolRegistry.callTool("explain_agent_run", explain().put("isolationValue", "paris-1")),
            "isolationType and isolationKey are missing");
        assertError(toolRegistry.callTool("explain_agent_run", explain()
                .put("isolationType", "body").put("isolationKey", RUN_HEADER).put("isolationValue", "paris-1")),
            "isolationType must be one of: header, query_parameter, cookie");
        assertError(toolRegistry.callTool("explain_agent_run", explain()
                .put("isolationType", "header").put("isolationKey", RUN_HEADER).put("isolationValue", "paris-1")
                .set("run", run("paris-1"))),
            "not both");
    }

    // ---- what a run-scoped result shows ----

    @Test
    public void aCredentialRunIsChosenOnItsRawValueAndNeverShown() throws Exception {
        String secret = "hunter2-run-key-77";
        logWeatherRun("Authorization", "Bearer " + secret, "Paris " + secret);
        ObjectNode credentialRun = objectMapper.createObjectNode().put("source", "header").put("name", "Authorization").put("value", "Bearer " + secret);

        JsonNode explained = toolRegistry.callTool("explain_agent_run", explain().set("run", credentialRun));
        JsonNode verdict = toolRegistry.callTool("verify_agent_run", verification("unused", "get_weather").set("run", credentialRun));

        assertThat(explained.toString(), explained.path("messageCount").asInt(), is(3));
        assertThat(explained.path("run").path("value").asText(), is(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(explained.toString(), not(containsString(secret)));
        assertThat(verdict.toString(), verdict.path("passed").asBoolean(), is(true));
        assertThat(verdict.toString(), not(containsString(secret)));
    }

    @Test
    public void aRunCheckIsInconclusiveAndAnExplanationRefusedWhenClusterFanInIsOn() throws Exception {
        logWeatherRun(RUN_HEADER, "paris-1", "Paris");
        configuration.clusterVerifyFanIn(true);

        // a check decides as verify_agent_run does: it cannot see the run whole, so it is inconclusive
        JsonNode checked = toolRegistry.callTool("verify_tool_call", toolCall("Paris").set("run", run("paris-1")));
        ObjectNode explain = objectMapper.createObjectNode().put("provider", "OPENAI");
        explain.set("run", run("paris-1"));
        JsonNode explained = toolRegistry.callTool("explain_agent_run", explain);

        assertThat(checked.toString(), checked.path("result").asText(), is("INCONCLUSIVE"));
        assertThat(checked.toString(), checked.path("text").asText(), containsString("cluster fan-in is on"));
        assertError(explained, "clusterVerifyFanIn is on");
    }

    // ---- helpers ----

    private void logWeatherRun(String headerName, String runValue, String city) throws Exception {
        String firstBody = "{\"model\": \"gpt-4o-mini\", \"messages\": [{\"role\": \"user\", \"content\": \"Weather in " + city + "?\"}]}";
        String arguments = objectMapper.writeValueAsString("{\"city\": \"" + city.split(" ")[0] + "\"}");
        String secondBody = "{\"model\": \"gpt-4o-mini\", \"messages\": [" +
            "{\"role\": \"user\", \"content\": \"Weather in " + city + "?\"}," +
            "{\"role\": \"assistant\", \"content\": null, \"tool_calls\": [{\"id\": \"call_1\", \"type\": \"function\", \"function\": {\"name\": \"get_weather\", \"arguments\": " + arguments + "}}]}," +
            "{\"role\": \"tool\", \"tool_call_id\": \"call_1\", \"content\": \"sunny\"}]}";
        String toolCallResponse = "{\"id\": \"chatcmpl-1\", \"object\": \"chat.completion\", \"created\": 1, \"model\": \"gpt-4o-mini\", " +
            "\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\", \"content\": null, \"tool_calls\": [{\"id\": \"call_1\", \"type\": \"function\", " +
            "\"function\": {\"name\": \"get_weather\", \"arguments\": " + arguments + "}}]}, \"finish_reason\": \"tool_calls\"}], " +
            "\"usage\": {\"prompt_tokens\": 40, \"completion_tokens\": 8, \"total_tokens\": 48}}";
        String answerResponse = "{\"id\": \"chatcmpl-2\", \"object\": \"chat.completion\", \"created\": 2, \"model\": \"gpt-4o-mini\", " +
            "\"choices\": [{\"index\": 0, \"message\": {\"role\": \"assistant\", \"content\": \"It is sunny.\"}, \"finish_reason\": \"stop\"}], " +
            "\"usage\": {\"prompt_tokens\": 60, \"completion_tokens\": 10, \"total_tokens\": 70}}";
        log(modelRequest(headerName, runValue, firstBody), jsonResponse(toolCallResponse));
        log(modelRequest(headerName, runValue, secondBody), jsonResponse(answerResponse));
    }

    private static HttpRequest modelRequest(String headerName, String runValue, String body) {
        HttpRequest request = request().withMethod("POST").withPath(PATH).withHeader("Content-Type", "application/json").withBody(body);
        return headerName != null ? request.withHeader(headerName, runValue) : request.withQueryStringParameter("run", runValue);
    }

    private static HttpResponse jsonResponse(String body) {
        return response().withStatusCode(200).withHeader("Content-Type", "application/json").withBody(body);
    }

    private void log(HttpRequest request, HttpResponse response) throws Exception {
        httpState.log(new LogEntry()
            .setType(EXPECTATION_RESPONSE)
            .setCorrelationId(UUID.randomUUID().toString())
            .setHttpRequest(request)
            .setHttpResponse(response)
            .setMessageFormat("returning response:{}for request:{}"));
        AgentRunSelector selector = request.getFirstHeader(RUN_HEADER).isEmpty() && request.getFirstHeader("Authorization").isEmpty()
            ? new AgentRunSelector(AgentRunSelector.Source.QUERY_PARAMETER, "run", request.getFirstQueryStringParameter("run"))
            : request.getFirstHeader(RUN_HEADER).isEmpty()
            ? new AgentRunSelector(AgentRunSelector.Source.HEADER, "Authorization", request.getFirstHeader("Authorization"))
            : new AgentRunSelector(AgentRunSelector.Source.HEADER, RUN_HEADER, request.getFirstHeader(RUN_HEADER));
        AgentRunVerifier verifier = new AgentRunVerifier(httpState.getMockServerLog(), httpState.getConfiguration(), null);
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline
            && verifier.recordedExchanges(selector, null).stream().noneMatch(exchange -> request.getBodyAsString().equals(((HttpRequest) exchange.getHttpRequest()).getBodyAsString()))) {
            Thread.sleep(20);
        }
    }

    private ObjectNode run(String value) {
        return objectMapper.createObjectNode().put("source", "header").put("name", RUN_HEADER).put("value", value);
    }

    private ObjectNode verification(String runValue, String tool) {
        ObjectNode verification = objectMapper.createObjectNode();
        verification.set("run", run(runValue));
        verification.putArray("expectedTools").addObject().put("name", tool);
        return verification;
    }

    private ObjectNode toolCall(String argumentsRegex) {
        return objectMapper.createObjectNode().put("provider", "OPENAI").put("toolName", "get_weather").put("argumentsRegex", argumentsRegex);
    }

    private ObjectNode explain() {
        return objectMapper.createObjectNode().put("provider", "OPENAI");
    }

    private JsonNode callOverMcp(String tool, ObjectNode arguments) throws Exception {
        McpRequestProcessor.McpResult init = processor.handlePost(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null);
        String sessionId = init.getSessionId();
        processor.handlePost("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", sessionId);
        ObjectNode call = objectMapper.createObjectNode().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call");
        call.putObject("params").put("name", tool).set("arguments", arguments);
        McpRequestProcessor.McpResult result = processor.handlePost(objectMapper.writeValueAsString(call), sessionId);
        return objectMapper.readTree(result.getBody()).path("result");
    }

    private static void assertError(JsonNode result, String messagePart) {
        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.toString(), result.path("message").asText(), containsString(messagePart));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
