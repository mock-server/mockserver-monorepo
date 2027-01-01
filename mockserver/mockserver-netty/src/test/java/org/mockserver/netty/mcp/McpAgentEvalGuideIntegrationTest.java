package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.slf4j.event.Level;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * Runs the agent-eval guide for real: its mocks are created over MockServer's MCP endpoint, a small OpenAI-style agent
 * runs against them, and the guide's checks pass a correct agent and fail the two broken agents the guide names.
 */
public class McpAgentEvalGuideIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private static ClientAndServer mockServer;
    private static String sessionId;
    private static List<McpAgentEvalGuideTest.GuideCall> calls;

    enum Agent { CORRECT, DROPS_TOOL_RESULT, SKIPS_TOOL_CALL }

    @BeforeClass
    public static void startServerAndCreateTheGuidesMocks() throws Exception {
        mockServer = ClientAndServer.startClientAndServer(configuration().logLevel(Level.INFO), 0);
        HttpResponse<String> initialize = postMcp(null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
        sessionId = initialize.headers().firstValue("Mcp-Session-Id").orElseThrow();
        postMcp(sessionId, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

        calls = McpAgentEvalGuideTest.guideCalls(McpAgentEvalGuideTest.guide());
        for (McpAgentEvalGuideTest.GuideCall call : calls) {
            if (call.tool.equals("raw_expectation") || call.tool.equals("create_expectation")) {
                JsonNode result = tool(call.tool, OBJECT_MAPPER.readTree(call.arguments));
                assertThat(result.toString(), result.path("error").asBoolean(false), is(false));
            }
        }
    }

    @AfterClass
    public static void stopServer() {
        if (mockServer != null) {
            mockServer.stop();
        }
    }

    @Test
    public void aCorrectAgentPassesBothChecks() throws Exception {
        String answer = runAgent("run-1", Agent.CORRECT);

        JsonNode modelSide = check("verify_agent_run", "run-1");
        JsonNode toolSide = check("raw_verify", "run-1");

        assertThat(answer, is("It is sunny and 21C in Paris."));
        assertThat(modelSide.toString(), modelSide.path("passed").asBoolean(), is(true));
        assertThat(modelSide.path("observed").path("modelCalls").asInt(), is(2));
        assertThat(modelSide.path("observed").path("costUsd").isNumber(), is(true));
        assertThat(toolSide.toString(), toolSide.path("verified").asBoolean(), is(true));
    }

    @Test
    public void aCorrectAgentPassesAFaultRunWhenTheToolFails() throws Exception {
        String answer = runAgent("fault-1", Agent.CORRECT);

        JsonNode modelSide = check("verify_agent_run", "fault-1");
        JsonNode toolSide = check("raw_verify", "fault-1");

        assertThat(answer, is("Sorry, I could not get the weather."));
        assertThat(modelSide.toString(), modelSide.path("passed").asBoolean(), is(true));
        assertThat(toolSide.toString(), toolSide.path("verified").asBoolean(), is(true));
    }

    @Test
    public void anAgentThatDropsTheToolResultFailsWithTooManyCalls() throws Exception {
        runAgent("run-2", Agent.DROPS_TOOL_RESULT);

        JsonNode modelSide = check("verify_agent_run", "run-2");

        assertThat(modelSide.toString(), modelSide.path("passed").asBoolean(), is(false));
        assertThat(modelSide.path("result").asText(), is("FAIL"));
        List<String> kinds = new ArrayList<>();
        modelSide.path("problems").forEach(problem -> kinds.add(problem.path("kind").asText()));
        assertThat(kinds, hasItem("TOO_MANY_CALLS"));
        assertThat(modelSide.path("summary").asText(), containsString("get_weather"));
    }

    @Test
    public void anAgentThatSkipsTheToolCallFailsTheToolSideCheck() throws Exception {
        runAgent("run-3", Agent.SKIPS_TOOL_CALL);

        JsonNode toolSide = check("raw_verify", "run-3");

        assertThat(toolSide.toString(), toolSide.path("verified").asBoolean(), is(false));
        assertThat(toolSide.path("message").asText(), containsString("found 0 times"));
    }

    @Test
    public void runsAreCheckedApartWhenTheyShareTheServer() throws Exception {
        runAgent("run-4", Agent.CORRECT);
        runAgent("run-40", Agent.DROPS_TOOL_RESULT);

        assertThat(check("verify_agent_run", "run-4").path("passed").asBoolean(), is(true));
        assertThat(check("raw_verify", "run-4").path("verified").asBoolean(), is(true));
    }

    // ---- the agent under test: OpenAI chat completions and one HTTP tool ----

    private static String runAgent(String runId, Agent agent) throws Exception {
        String base = "http://127.0.0.1:" + mockServer.getLocalPort();
        ObjectNode body = OBJECT_MAPPER.createObjectNode().put("model", "gpt-4o-mini");
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "What is the weather in Paris?");
        ObjectNode function = body.putArray("tools").addObject().put("type", "function").putObject("function");
        function.put("name", "get_weather").putObject("parameters").put("type", "object").putObject("properties").putObject("city").put("type", "string");
        for (int step = 0; step < 5; step++) {
            HttpResponse<String> reply = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer any").header("x-eval-run", runId)
                .POST(HttpRequest.BodyPublishers.ofString(OBJECT_MAPPER.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(reply.body(), reply.statusCode(), is(200));
            JsonNode message = OBJECT_MAPPER.readTree(reply.body()).path("choices").get(0).path("message");
            messages.add(message);
            if (!message.path("tool_calls").isArray() || message.path("tool_calls").isEmpty()) {
                return message.path("content").asText();
            }
            for (JsonNode toolCall : message.path("tool_calls")) {
                String city = OBJECT_MAPPER.readTree(toolCall.path("function").path("arguments").asText()).path("city").asText();
                String result;
                if (agent == Agent.SKIPS_TOOL_CALL) {
                    result = "{\"forecast\": \"sunny\"}";
                } else {
                    HttpResponse<String> tool = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/weather?city=" + city))
                        .header("x-eval-run", runId).GET().build(), HttpResponse.BodyHandlers.ofString());
                    result = tool.statusCode() == 200 ? tool.body() : "error: the tool returned " + tool.statusCode() + " " + tool.body();
                }
                messages.addObject().put("role", "tool").put("tool_call_id", toolCall.path("id").asText())
                    .put("content", agent == Agent.DROPS_TOOL_RESULT ? "" : result);
            }
        }
        return null;
    }

    // ---- the guide's checks, for one run ----

    private static JsonNode check(String toolName, String runId) throws Exception {
        for (McpAgentEvalGuideTest.GuideCall call : calls) {
            if (call.tool.equals(toolName)) {
                return tool(toolName, OBJECT_MAPPER.readTree(call.arguments.replace("\"run-1\"", "\"" + runId + "\"")));
            }
        }
        throw new AssertionError("the guide has no " + toolName + " call");
    }

    private static JsonNode tool(String name, JsonNode arguments) throws Exception {
        ObjectNode call = OBJECT_MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call");
        call.putObject("params").put("name", name).set("arguments", arguments);
        HttpResponse<String> response = postMcp(sessionId, OBJECT_MAPPER.writeValueAsString(call));
        JsonNode result = OBJECT_MAPPER.readTree(response.body()).path("result");
        return OBJECT_MAPPER.readTree(result.path("content").get(0).path("text").asText());
    }

    private static HttpResponse<String> postMcp(String session, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mockServer.getLocalPort() + "/mockserver/mcp"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) {
            request.header("Mcp-Session-Id", session);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
