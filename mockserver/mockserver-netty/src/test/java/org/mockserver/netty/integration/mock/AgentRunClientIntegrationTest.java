package org.mockserver.netty.integration.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.AgentCheckResult;
import org.mockserver.client.AgentRun;
import org.mockserver.client.AgentRunAssertionError;
import org.mockserver.client.AgentRunVerdict;
import org.mockserver.client.CostBudgetCheck;
import org.mockserver.client.StructuredOutputCheck;
import org.mockserver.client.ToolCallCheck;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.client.AgentRunCheck.agentRunCheck;
import static org.mockserver.client.AgentRunCheck.expectedTool;
import static org.mockserver.client.AgentRunExplainRequest.agentRunExplainRequest;
import static org.mockserver.integration.ClientAndServer.startClientAndServer;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * The Java client's agent-run checks against a running MockServer: it records a two-turn OpenAI run that calls one
 * tool, then each check answers about that run.
 */
public class AgentRunClientIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private static final String RUN_VALUE = "java-" + UUID.randomUUID();
    private static final AgentRun RUN = AgentRun.header("x-eval-run", RUN_VALUE);
    private static final String QUESTION = "{\"role\":\"user\",\"content\":\"Find a hotel in Paris\"}";
    private static final String SEARCH_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}";

    private static ClientAndServer mockServer;

    @BeforeClass
    public static void recordAnAgentRun() throws Exception {
        mockServer = startClientAndServer();
        String first = "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},\"finish_reason\":\"tool_calls\"}],"
            + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":50,\"total_tokens\":1050}}";
        String second = "{\"id\":\"chatcmpl-2\",\"object\":\"chat.completion\",\"created\":2,\"model\":\"gpt-4o\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"hotel\\\":\\\"Ritz\\\"}\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":1100,\"completion_tokens\":20,\"total_tokens\":1120}}";
        mockServer.when(request().withMethod("POST").withPath("/v1/chat/completions").withHeader("x-eval-run", RUN_VALUE), Times.once(), TimeToLive.unlimited(), 10)
            .respond(response().withHeader("content-type", "application/json").withBody(first));
        mockServer.when(request().withMethod("POST").withPath("/v1/chat/completions").withHeader("x-eval-run", RUN_VALUE))
            .respond(response().withHeader("content-type", "application/json").withBody(second));
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + "]}"), is(200));
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + ",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},"
            + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"Ritz\"}]}"), is(200));
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    private static int modelCall(String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getPort() + "/v1/chat/completions"))
            .timeout(Duration.ofSeconds(30)).header("content-type", "application/json").header("x-eval-run", RUN_VALUE)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    public void shouldPassAndFailAnAgentRunBothWays() {
        AgentRunVerdict passed = mockServer.verifyAgentRun(agentRunCheck().withRun(RUN).withExpectedTools(expectedTool("search").withArguments("{\"city\":\"Paris\"}")));
        assertThat(passed.passed(), is(true));
        assertThat(passed.result(), is("PASS"));
        assertThat(passed.observed().toolCalls(), contains("search"));

        AgentRunVerdict failed = mockServer.checkAgentRun(agentRunCheck().withRun(RUN).withExpectedTools(expectedTool("book")));
        assertThat(failed.passed(), is(false));
        assertThat(failed.statusCode(), is(406));
        assertThat(failed.problems().get(0).kind(), is("MISSING_CALL"));

        AgentRunAssertionError error = assertThrows(AgentRunAssertionError.class, () -> mockServer.verifyAgentRun(agentRunCheck().withRun(RUN).withExpectedTools(expectedTool("book"))));
        assertThat(error.getMessage(), is(failed.text()));
        assertThat(error.getMessage(), startsWith("FAIL: "));
        assertThat(error.getBody(), containsString("MISSING_CALL"));
    }

    @Test
    public void shouldAnswerTheOtherChecks() {
        AgentCheckResult toolCall = mockServer.checkToolCall(ToolCallCheck.toolCallCheck().withProvider("OPENAI").withToolName("search").withRun(RUN));
        assertThat(toolCall.json().toString(), toolCall.passed(), is(true));
        assertThat(toolCall.result(), is("PASS"));

        AgentCheckResult cost = mockServer.checkCostBudget(CostBudgetCheck.costBudgetCheck().withProvider("OPENAI").withMaxCostUsd(new BigDecimal("0.05")).withRun(RUN));
        assertThat(cost.json().toString(), cost.passed(), is(true));

        AgentCheckResult output = mockServer.checkStructuredOutput(StructuredOutputCheck.structuredOutputCheck().withProvider("OPENAI")
            .withSchema("{\"type\":\"object\",\"required\":[\"hotel\"]}").withRun(RUN));
        assertThat(output.json().toString(), output.passed(), is(true));

        JsonNode summary = mockServer.explainAgentRun(agentRunExplainRequest().withProvider("OPENAI").withRun(RUN));
        assertThat(summary.path("toolCallSequence").toString(), is("[\"search\"]"));
    }
}
