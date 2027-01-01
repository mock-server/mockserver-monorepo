package org.mockserver.inprocess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.llm.analysis.AgentRunVerdict;
import org.mockserver.llm.analysis.AgentRunVerification;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpResponse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * The agent-run checks of an in-process server: each REST endpoint through {@link InProcessMockServer#handle}, and
 * {@link InProcessMockServer#verifyAgentRun}, over traffic the server recorded as it served a two-call agent run.
 */
public class InProcessMockServerAgentRunTest {

    static final String RUN = "{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}";
    private static final String QUESTION = "{\"role\":\"user\",\"content\":\"Find a hotel in Paris\"}";
    private static final String SEARCH_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}";

    private InProcessMockServer server;

    @Before
    public void recordAnAgentRun() {
        server = new InProcessMockServer();
        server.upsert(
            new Expectation(request().withMethod("POST").withPath("/v1/chat/completions"), Times.once(), TimeToLive.unlimited(), 10)
                .thenRespond(response().withHeader("content-type", "application/json").withBody("{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},\"finish_reason\":\"tool_calls\"}],"
                    + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"total_tokens\":1500}}")),
            new Expectation(request().withMethod("POST").withPath("/v1/chat/completions"))
                .thenRespond(response().withHeader("content-type", "application/json").withBody("{\"id\":\"chatcmpl-2\",\"object\":\"chat.completion\",\"created\":2,\"model\":\"gpt-4o\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"hotel\\\":\\\"Ritz\\\"}\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":1100,\"completion_tokens\":20,\"total_tokens\":1120}}"))
        );
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + "]}").getStatusCode(), is(200));
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + ",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},"
            + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"Ritz\"}]}").getStatusCode(), is(200));
    }

    @After
    public void closeServer() {
        server.close();
    }

    private HttpResponse modelCall(String body) {
        return server.handle(request().withMethod("POST").withPath("/v1/chat/completions")
            .withHeader("content-type", "application/json").withHeader("x-eval-run", "run-1").withBody(body));
    }

    private HttpResponse check(String check, String body) {
        return server.handle(request().withMethod("PUT").withPath("/mockserver/llm/" + check).withBody(body));
    }

    private static void assertStatus(HttpResponse response, int statusCode) {
        assertThat(response.getBodyAsString(), response.getStatusCode(), is(statusCode));
    }

    @Test
    public void shouldServeEveryAgentRunCheck() {
        assertStatus(check("verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}}],\"maxToolCalls\":1,\"maxCostUsd\":0.05}"), 202);
        assertStatus(check("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atMost\":1,\"run\":" + RUN + "}"), 202);
        assertStatus(check("verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.05,\"run\":" + RUN + "}"), 202);
        assertStatus(check("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\",\"required\":[\"hotel\"]},\"run\":" + RUN + "}"), 202);
        HttpResponse explained = check("explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + "}");
        assertStatus(explained, 200);
        assertThat(explained.getBodyAsString(), containsString("\"search\""));

        HttpResponse failed = check("verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"maxToolCalls\":0}");
        assertStatus(failed, 406);
        assertThat(failed.getBodyAsString(), containsString("TOO_MANY_CALLS"));
    }

    @Test
    public void shouldVerifyAnAgentRunAndThrowWhenItFails() {
        AgentRunVerdict verdict = server.verifyAgentRun(AgentRunVerification.fromJson("{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"search\"}],\"maxCostUsd\":0.05}"));
        assertThat(verdict.isPassed(), is(true));
        assertThat(verdict.getObserved().getToolCalls().toString(), is("[search]"));

        AssertionError failure = assertThrows(AssertionError.class,
            () -> server.verifyAgentRun(AgentRunVerification.fromJson("{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"book\"}]}")));
        assertThat(failure.getMessage(), containsString("MISSING_CALL"));
        assertThat(failure.getMessage(), containsString("\"passed\" : false"));
    }
}
