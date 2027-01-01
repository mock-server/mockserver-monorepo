package org.mockserver.mockservlet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.log.model.LogEntry;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * The agent-run checks under {@code /mockserver/llm/} answered by the WAR: each check over a recorded run, and the
 * control-plane gate in front of each.
 */
public class MockServerServletAgentRunChecksTest {

    private static final String RUN = "{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}";
    private static final String QUESTION = "{\"role\":\"user\",\"content\":\"Find a hotel in Paris\"}";
    private static final String SEARCH_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}";
    private static final List<String> CHECKS = Arrays.asList("verifyAgentRun", "verifyToolCall", "verifyCostBudget", "verifyStructuredOutput", "explainAgentRun");

    private MockServerServlet servlet;
    private HttpState httpState;

    @Before
    public void recordAnAgentRun() {
        servlet = new MockServerServlet();
        httpState = (HttpState) ReflectionTestUtils.getField(servlet, "httpStateHandler");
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
    public void destroyServlet() {
        servlet.destroy();
    }

    private static HttpRequest modelCall(String body) {
        return request().withMethod("POST").withPath("/v1/chat/completions")
            .withHeader("content-type", "application/json").withHeader("x-eval-run", "run-1").withBody(body);
    }

    private void record(HttpRequest request, String responseBody) {
        String correlationId = UUID.randomUUID().toString();
        httpState.getMockServerLog().add(new LogEntry().setType(RECEIVED_REQUEST).setCorrelationId(correlationId)
            .setHttpRequest(request).setMessageFormat("received request:{}").setArguments(request));
        HttpResponse response = response().withHeader("content-type", "application/json").withBody(responseBody);
        httpState.getMockServerLog().add(new LogEntry().setType(EXPECTATION_RESPONSE).setCorrelationId(correlationId)
            .setHttpRequest(request).setHttpResponse(response).setMessageFormat("returning response:{}for request:{}").setArguments(response, request));
    }

    private MockHttpServletResponse put(String path, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", path);
        request.addHeader("content-type", "application/json");
        request.setContent(body.getBytes(UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        servlet.service(request, response);
        return response;
    }

    private static String body(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), UTF_8);
    }

    private static void assertStatus(MockHttpServletResponse response, int statusCode) {
        assertThat(body(response), response.getStatus(), is(statusCode));
    }

    @Test
    public void shouldAnswerEveryAgentRunCheck() {
        MockHttpServletResponse passed = put("/mockserver/llm/verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN
            + ",\"expectedTools\":[{\"name\":\"search\"}],\"maxToolCalls\":1,\"maxCostUsd\":0.05}");
        assertThat(body(passed), passed.getStatus(), is(202));
        assertThat(passed.getContentType(), startsWith("application/json"));
        assertThat(body(passed), containsString("\"result\" : \"PASS\""));

        MockHttpServletResponse failed = put("/mockserver/llm/verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"maxToolCalls\":0}");
        assertStatus(failed, 406);
        assertThat(body(failed), containsString("TOO_MANY_CALLS"));

        assertStatus(put("/mockserver/llm/verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":" + RUN + "}"), 202);
        assertStatus(put("/mockserver/llm/verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.05,\"run\":" + RUN + "}"), 202);
        assertStatus(put("/mockserver/llm/verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"required\":[\"hotel\"]},\"run\":" + RUN + "}"), 202);
        MockHttpServletResponse explained = put("/mockserver/llm/explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + "}");
        assertStatus(explained, 200);
        assertThat(body(explained), containsString("\"search\""));
        assertStatus(put("/mockserver/llm/explainAgentRun", "{\"provider\":\"OPENAI\",\"isolationType\":\"header\"}"), 400);
    }

    @Test
    public void shouldRefuseAnUnauthenticatedCallerOnEveryCheck() {
        httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
            @Override
            public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                return false;
            }

            @Override
            public AuthenticationResult authenticate(HttpRequest request) {
                return AuthenticationResult.unauthenticated();
            }
        });
        for (String check : CHECKS) {
            MockHttpServletResponse response = put("/mockserver/llm/" + check, "{\"provider\":\"OPENAI\",\"run\":" + RUN + "}");
            assertThat(check, response.getStatus(), is(401));
            assertThat(check, body(response), startsWith("Unauthorized for control plane"));
        }
    }
}
