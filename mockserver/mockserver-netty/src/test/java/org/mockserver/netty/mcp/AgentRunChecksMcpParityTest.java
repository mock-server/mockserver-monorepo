package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * The REST agent-run checks and their MCP tools run the same core check, so for the same arguments they return the
 * same JSON, with and without a {@code run}.
 */
public class AgentRunChecksMcpParityTest {

    private static final ObjectMapper MAPPER = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private static final String RUN = "{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}";
    private static final String QUESTION = "{\"role\":\"user\",\"content\":\"Find a hotel in Paris\"}";
    private static final String SEARCH_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}";

    private HttpState httpState;
    private McpToolRegistry toolRegistry;

    @Before
    public void recordAnAgentRun() {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        when(server.getLocalPorts()).thenReturn(Arrays.asList(1080));
        when(server.isRunning()).thenReturn(true);
        // the log read is pinned, so a test that sets the JVM-wide default to a few milliseconds cannot time it out
        org.mockserver.configuration.Configuration configuration = configuration().maxFutureTimeoutInMillis(60_000L);
        MockServerLogger logger = new MockServerLogger(configuration, AgentRunChecksMcpParityTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        toolRegistry = new McpToolRegistry(httpState, server);

        record(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + "]}"),
            "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"total_tokens\":1500}}");
        record(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + ",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},"
                + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"Ritz\"}]}"),
            "{\"id\":\"chatcmpl-2\",\"object\":\"chat.completion\",\"created\":2,\"model\":\"gpt-4o\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"hotel\\\":\\\"Ritz\\\"}\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1100,\"completion_tokens\":20,\"total_tokens\":1120}}");
    }

    @After
    public void stopHttpState() {
        httpState.stop();
    }

    private static HttpRequest modelCall(String body) {
        return request().withMethod("POST").withPath("/v1/chat/completions")
            .withHeader("content-type", "application/json").withHeader("x-eval-run", "run-1").withBody(body);
    }

    // as the server records a mocked call: the request on its own, then the request with its response
    private void record(HttpRequest request, String responseBody) {
        String correlationId = UUID.randomUUID().toString();
        httpState.getMockServerLog().add(new LogEntry().setType(RECEIVED_REQUEST).setCorrelationId(correlationId)
            .setHttpRequest(request).setMessageFormat("received request:{}").setArguments(request));
        HttpResponse response = response().withHeader("content-type", "application/json").withBody(responseBody);
        httpState.getMockServerLog().add(new LogEntry().setType(EXPECTATION_RESPONSE).setCorrelationId(correlationId)
            .setHttpRequest(request).setHttpResponse(response).setMessageFormat("returning response:{}for request:{}").setArguments(response, request));
    }

    private HttpResponse rest(String check, String body) throws Exception {
        CompletableFuture<HttpResponse> response = new CompletableFuture<>();
        httpState.handle(request("/mockserver/llm/" + check).withMethod("PUT").withBody(body), new ResponseWriter(configuration(), new MockServerLogger()) {
            @Override
            public void sendResponse(HttpRequest request, HttpResponse httpResponse) {
                response.complete(httpResponse);
            }
        }, false);
        return response.get(30, TimeUnit.SECONDS);
    }

    private int assertSameJson(String tool, String check, String arguments) throws Exception {
        JsonNode mcp = MAPPER.readTree(MAPPER.writeValueAsString(toolRegistry.callTool(tool, MAPPER.readTree(arguments))));
        HttpResponse rest = rest(check, arguments);
        assertThat(tool + " " + arguments, mcp.has("error"), is(false));
        assertThat(tool + " " + arguments, MAPPER.readTree(rest.getBodyAsString()), is(mcp));
        return rest.getStatusCode();
    }

    @Test
    public void shouldReturnTheSameJsonOverRestAndMcp() throws Exception {
        List<String> scopes = Arrays.asList("", ",\"run\":" + RUN);
        for (String scope : scopes) {
            assertThat(assertSameJson("verify_tool_call", "verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\"" + scope + "}"), is(202));
            assertThat(assertSameJson("verify_tool_call", "verifyToolCall", "{\"provider\":\"AUTO\",\"toolName\":\"book\"" + scope + "}"), is(406));
            assertThat(assertSameJson("verify_cost_budget", "verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.05" + scope + "}"), is(202));
            assertThat(assertSameJson("verify_cost_budget", "verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.001" + scope + "}"), is(406));
            assertThat(assertSameJson("verify_structured_output", "verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"{\\\"type\\\":\\\"object\\\",\\\"required\\\":[\\\"hotel\\\"]}\"" + scope + "}"), is(202));
            assertThat(assertSameJson("verify_structured_output", "verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"{\\\"required\\\":[\\\"city\\\"]}\"" + scope + "}"), is(406));
            assertThat(assertSameJson("explain_agent_run", "explainAgentRun", "{\"provider\":\"OPENAI\"" + scope + "}"), is(200));
        }
        assertThat(assertSameJson("explain_agent_run", "explainAgentRun",
            "{\"provider\":\"OPENAI\",\"isolationType\":\"header\",\"isolationKey\":\"x-eval-run\",\"isolationValue\":\"run-1\"}"), is(200));
        assertThat(assertSameJson("verify_agent_run", "verifyAgentRun",
            "{\"provider\":\"AUTO\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}}],\"maxToolCalls\":1,\"maxCostUsd\":0.05}"), is(202));
        assertThat(assertSameJson("verify_agent_run", "verifyAgentRun",
            "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"book\"}]}"), is(406));
    }

    @Test
    public void shouldGiveEveryCheckAResultSummaryAndTextOnBothSurfaces() throws Exception {
        String[][] checks = {
            {"verify_agent_run", "verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"book\"}]}"},
            {"verify_tool_call", "verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atMost\":0,\"atLeast\":0,\"run\":" + RUN + "}"},
            {"verify_cost_budget", "verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.001,\"run\":" + RUN + "}"},
            {"verify_structured_output", "verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"{\\\"required\\\":[\\\"city\\\"]}\",\"run\":" + RUN + "}"}
        };
        for (String[] check : checks) {
            assertThat(assertSameJson(check[0], check[1], check[2]), is(406));
            JsonNode reply = MAPPER.readTree(rest(check[1], check[2]).getBodyAsString());
            assertThat(check[1] + " " + reply, reply.path("result").asText(), is("FAIL"));
            assertThat(check[1] + " " + reply, reply.path("passed").asBoolean(), is(false));
            assertThat(check[1] + " " + reply, reply.path("summary").isTextual(), is(true));
            assertThat(check[1] + " " + reply, reply.path("text").asText().startsWith("FAIL: "), is(true));
            assertThat(check[1] + " " + reply, reply.path("text").asText().contains("\n- "), is(true));
        }
    }

    @Test
    public void shouldRefuseAnUnknownFieldOverRestAndOnlyAMisspeltRunOverMcp() throws Exception {
        String extra = "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"note\":\"kept for old callers\"}";
        assertThat(toolRegistry.callTool("verify_tool_call", MAPPER.readTree(extra)).has("error"), is(false));
        HttpResponse refused = rest("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atMots\":1}");
        assertThat(refused.getBodyAsString(), refused.getStatusCode(), is(400));
        assertThat(refused.getBodyAsString(), MAPPER.readTree(refused.getBodyAsString()).path("error").asText().contains("did you mean 'atMost'?"), is(true));

        String[][] misspelt = {
            {"verify_tool_call", "verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"Run\":" + RUN + "}"},
            {"verify_cost_budget", "verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":1,\"runs\":" + RUN + "}"},
            {"verify_structured_output", "verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"{}\",\"rn\":" + RUN + "}"},
            {"explain_agent_run", "explainAgentRun", "{\"provider\":\"OPENAI\",\"isolationvalue\":\"run-1\"}"},
            {"verify_tool_call", "verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":null}"}
        };
        for (String[] check : misspelt) {
            JsonNode mcp = toolRegistry.callTool(check[0], MAPPER.readTree(check[2]));
            HttpResponse rest = rest(check[1], check[2]);
            assertThat(check[2] + " " + mcp, mcp.path("error").asBoolean(), is(true));
            assertThat(check[2] + " " + rest.getBodyAsString(), rest.getStatusCode(), is(400));
            assertThat(check[2] + " " + mcp, mcp.path("message").asText().contains(check[2].contains("null") ? "$.run is null" : "did you mean"), is(true));
        }
    }

    @Test
    public void shouldGiveTheSameReasonForBadInputOverRestAndMcp() throws Exception {
        String[] arguments = {
            "{\"toolName\":\"search\"}",
            "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atLeast\":2,\"atMost\":1}",
            "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":{\"source\":\"header\",\"name\":\"x-eval-run\"}}"
        };
        for (String argument : arguments) {
            JsonNode mcp = toolRegistry.callTool("verify_tool_call", MAPPER.readTree(argument));
            HttpResponse rest = rest("verifyToolCall", argument);
            assertThat(argument, mcp.path("error").asBoolean(), is(true));
            assertThat(argument, rest.getStatusCode(), is(400));
            // the same problems, located in the same arguments; REST's message also names the check
            JsonNode restError = MAPPER.readTree(rest.getBodyAsString());
            assertThat(argument, restError.path("kind").asText(), is(mcp.path("kind").asText()));
            assertThat(argument, locationsAndMessages(restError), is(locationsAndMessages(mcp)));
            assertThat(argument, restError.path("error").asText(), startsWith("invalid verifyToolCall request: "));
        }
    }

    private static java.util.List<String> locationsAndMessages(JsonNode error) {
        java.util.List<String> problems = new java.util.ArrayList<>();
        error.path("problems").forEach(problem -> problems.add(problem.path("location").asText() + " " + problem.path("message").asText()));
        return problems;
    }
}
