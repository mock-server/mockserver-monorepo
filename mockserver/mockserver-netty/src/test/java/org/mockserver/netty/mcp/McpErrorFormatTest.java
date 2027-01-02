package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * An MCP tool error, and a JSON-RPC error's {@code data}, carry MockServer's error format: the kind, each problem located
 * in the tool's own argument names (or in the JSON-RPC request), the fix and the docs link, beside the wording callers
 * already match on.
 */
public class McpErrorFormatTest {

    private static final String PROMPT = "debug_unmatched_request";
    private static final String DOCS = "https://www.mock-server.com/mock_server/errors.html#";

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private HttpState httpState;
    private McpSessionManager sessionManager;
    private McpToolRegistry toolRegistry;
    private McpRequestProcessor processor;
    private String sessionId;
    private int nextId = 10;

    @Before
    public void setUp() {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        httpState = new HttpState(configuration(), new MockServerLogger(), mock(Scheduler.class));
        sessionManager = new McpSessionManager(httpState.getMockServerLogger());
        toolRegistry = new McpToolRegistry(httpState, server);
        processor = new McpRequestProcessor(httpState, server, sessionManager, toolRegistry);
        sessionId = processor.handlePost("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null).getSessionId();
        processor.handlePost("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", sessionId);
    }

    @After
    public void tearDown() {
        sessionManager.shutdown();
        httpState.stop();
    }

    @Test
    public void shouldLocateARefusedArgumentAndSayHowToFixIt() throws Exception {
        JsonNode result = toolRegistry.callTool("retrieve_recorded_requests", objectMapper.readTree("{\"limit\": 0}"));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("message").asText(), startsWith("'limit' must be between 1 and 500"));
        assertThat(result.path("kind").asText(), is("INVALID_REQUEST"));
        assertThat(result.path("problems").get(0).path("location").asText(), is("$.limit"));
        assertThat(result.path("problems").get(0).path("pointer").asText(), is("/limit"));
        assertThat(result.path("problems").get(0).path("kind").asText(), is("RANGE"));
        assertThat(result.path("fix").asText(), not(is("")));
        assertThat(result.path("docs").asText(), is(DOCS + "INVALID_REQUEST"));
        assertThat("MCP carries JSON, not the text form", result.has("text"), is(false));
    }

    @Test
    public void shouldNameTheClosestArgumentForAMisspeltOne() throws Exception {
        JsonNode result = toolRegistry.callTool("create_expectation", objectMapper.readTree("{\"path\": \"/a\", \"stauts\": 200}"));

        assertThat(result.toString(), result.path("kind").asText(), is("INVALID_REQUEST"));
        JsonNode problem = result.path("problems").get(0);
        assertThat(problem.path("location").asText(), is("$.stauts"));
        assertThat(problem.path("kind").asText(), is("NOT_ALLOWED"));
        assertThat(problem.path("hint").asText(), containsString("statusCode"));
        assertThat("the old fields are kept", result.path("unknownParameters").get(0).asText(), is("stauts"));
    }

    @Test
    public void shouldLocateAMisspeltChaosArgumentUnderChaos() throws Exception {
        JsonNode result = toolRegistry.callTool("create_expectation", objectMapper.readTree("{\"path\": \"/a\", \"chaos\": {\"errorStatsu\": 503}}"));

        assertThat(result.toString(), result.path("problems").get(0).path("location").asText(), is("$.chaos.errorStatsu"));
    }

    @Test
    public void shouldLocateAChaosValueAtItsArgument() throws Exception {
        JsonNode result = toolRegistry.callTool("create_expectation",
            objectMapper.readTree("{\"method\": \"GET\", \"path\": \"/a\", \"chaos\": {\"latency\": {\"value\": 10, \"timeUnit\": \"FORTNIGHTS\"}}}"));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("problems").get(0).path("location").asText(), is("$.chaos.latency.timeUnit"));
    }

    @Test
    public void shouldLocateAnExpectationsSchemaProblemsUnderTheExpectationArgument() throws Exception {
        ObjectNode arguments = objectMapper.createObjectNode();
        arguments.set("expectation", objectMapper.readTree("{\"httpRequest\": {\"path\": 5}, \"httpResponse\": {}}"));

        JsonNode result = toolRegistry.callTool("raw_expectation", arguments);

        assertThat(result.toString(), result.path("kind").asText(), is("INVALID_EXPECTATION"));
        assertThat(result.path("problems").get(0).path("location").asText(), startsWith("$.expectation."));
        assertThat(result.has("schemaProblems"), is(false));
    }

    @Test
    public void shouldMarkAJsonRpcErrorsDataWithTheErrorFormat() throws Exception {
        ObjectNode params = objectMapper.createObjectNode().put("name", "retrieve_recorded_request");

        JsonNode error = call("tools/call", params).path("error");

        assertThat(error.path("code").asInt(), is(JsonRpcMessage.METHOD_NOT_FOUND));
        assertThat(error.path("message").asText(), is("Unknown tool: retrieve_recorded_request"));
        JsonNode data = error.path("data");
        assertThat(data.path("kind").asText(), is("NOT_FOUND"));
        assertThat(data.path("problems").get(0).path("location").asText(), is("$.params.name"));
        assertThat(data.path("problems").get(0).path("hint").asText(), containsString("retrieve_recorded_requests"));
        assertThat(data.path("docs").asText(), is(DOCS + "NOT_FOUND"));
    }

    @Test
    public void shouldLocateAMissingJsonRpcParameter() throws Exception {
        JsonNode error = call("resources/read", objectMapper.createObjectNode()).path("error");

        assertThat(error.path("code").asInt(), is(JsonRpcMessage.INVALID_PARAMS));
        assertThat(error.path("message").asText(), is("Missing resource URI"));
        assertThat(error.path("data").path("problems").get(0).path("location").asText(), is("$.params.uri"));
        assertThat(error.path("data").path("fix").asText(), containsString("resources/list"));
    }

    @Test
    public void shouldKeepAPromptsMissingArgumentsBesideTheProblems() throws Exception {
        JsonNode error = call("prompts/get", objectMapper.createObjectNode().put("name", PROMPT)).path("error");

        JsonNode data = error.path("data");
        assertThat(data.path("missingArguments").size(), greaterThan(0));
        assertThat(data.path("problems").get(0).path("location").asText(), startsWith("$.params.arguments."));
        assertThat(data.path("problems").get(0).path("kind").asText(), is("REQUIRED"));
    }

    @Test
    public void shouldAnswerAParseErrorWithValidJsonRpc() throws Exception {
        McpRequestProcessor.McpResult result = processor.handlePost("{\"jsonrpc\": \"2.0\", \"id\": ", sessionId);

        JsonNode response = objectMapper.readTree(result.getBody());
        assertThat(result.getStatusCode(), is(400));
        assertThat(response.path("jsonrpc").asText(), is("2.0"));
        assertThat(response.path("error").path("code").asInt(), is(JsonRpcMessage.PARSE_ERROR));
        assertThat(response.path("error").path("message").asText(), is("Parse error"));
        assertThat(response.path("error").path("data").path("kind").asText(), is("MALFORMED_JSON"));
    }

    @Test
    public void shouldCarryTheQuotedLineOfADocumentThatCouldNotBeParsed() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "the document could not be loaded")
            .excerpt("info: {title: orders [", 1, 22, null)
            .build();

        String excerpt = "info: {title: orders [\n" + " ".repeat(21) + "^";
        for (ObjectNode result : new ObjectNode[]{McpToolErrors.toolError(objectMapper, error, error.getMessage()), McpToolErrors.data(objectMapper, error)}) {
            assertThat(result.toString(), result.path("excerpt").asText(), is(excerpt));
        }
    }

    private JsonNode call(String method, ObjectNode params) throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", nextId++);
        request.put("method", method);
        request.set("params", params);
        McpRequestProcessor.McpResult result = processor.handlePost(objectMapper.writeValueAsString(request), sessionId);
        return objectMapper.readTree(result.getBody());
    }
}
