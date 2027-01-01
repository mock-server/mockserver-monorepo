package org.mockserver.llm.analysis;

import org.junit.Test;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.llm.analysis.LlmResponseToolCalls.Result;
import org.mockserver.llm.analysis.LlmResponseToolCalls.Status;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.ToolUse;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelRequest;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelResponse;
import static org.mockserver.llm.analysis.AgentRunFixtures.textCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.toolCallCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.user;
import static org.mockserver.model.HttpResponse.response;

/**
 * Tool calls read from each provider's final response, whole and streamed, and the cases that must not read as a
 * response with no calls.
 */
public class LlmResponseToolCallsTest {

    @Test
    public void shouldReadTheToolCallFromEveryProviderWholeAndStreamed() throws Exception {
        List<String> failures = new ArrayList<>();
        for (Wire wire : Wire.values()) {
            for (boolean stream : new boolean[]{false, true}) {
                HttpRequest request = modelRequest(wire, "run-1", stream, user("weather?"));
                HttpResponse response = modelResponse(wire, request, toolCallCompletion("call_1", "get_weather", "{\"city\":\"London\",\"units\":\"celsius\"}"), stream);
                Result result = LlmResponseToolCalls.read(wire.provider, response, null);
                String label = wire + (stream ? " streamed" : " whole");
                if (!result.isRead() || result.getCalls().size() != 1) {
                    failures.add(label + ": " + result.getStatus() + " " + result.getReason() + " " + result.getCalls());
                    continue;
                }
                ToolUse call = result.getCalls().get(0);
                if (!"get_weather".equals(call.getName())
                    || !ObjectMapperFactory.createObjectMapper().readTree(call.getArguments()).equals(ObjectMapperFactory.createObjectMapper().readTree("{\"city\":\"London\",\"units\":\"celsius\"}"))) {
                    failures.add(label + ": read " + call.getName() + " " + call.getArguments());
                }
                Result text = LlmResponseToolCalls.read(wire.provider, modelResponse(wire, request, textCompletion("sunny"), stream), null);
                if (!text.isRead() || !text.getCalls().isEmpty()) {
                    failures.add(label + " text: " + text.getStatus() + " " + text.getReason() + " " + text.getCalls());
                }
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    @Test
    public void shouldNotReadAMissingOrCutShortResponseAsOneWithNoCalls() {
        assertThat(LlmResponseToolCalls.read(Provider.ANTHROPIC, null, "llm").getStatus(), is(Status.NOT_RECORDED));
        HttpRequest request = modelRequest(Wire.ANTHROPIC, "run-1", false, user("weather?"));
        HttpResponse truncated = modelResponse(Wire.ANTHROPIC, request, textCompletion("sunny"), false).withHeader(MockServerEventLog.TRUNCATED_BODY_HEADER, "10");
        assertThat(LlmResponseToolCalls.read(Provider.ANTHROPIC, truncated, null).getStatus(), is(Status.INCOMPLETE));
        assertThat(LlmResponseToolCalls.read(Provider.ANTHROPIC, response().withBody("<html>oops</html>"), null).getStatus(), is(Status.UNREADABLE));
        assertThat(LlmResponseToolCalls.read(Provider.OPENAI, response().withBody("{\"object\":\"list\"}"), null).getStatus(), is(Status.UNREADABLE));
    }

    @Test
    public void shouldReadAnErrorStatusAsNoCalls() {
        Result result = LlmResponseToolCalls.read(Provider.OPENAI, response().withStatusCode(429).withBody("{\"error\":{\"message\":\"slow down\"}}"), null);

        assertThat(result.isRead(), is(true));
        assertThat(result.getCalls(), is(empty()));
    }

    @Test
    public void shouldNeedTheEndOfAStream() {
        HttpRequest request = modelRequest(Wire.OPENAI, "run-1", true, user("weather?"));
        String body = modelResponse(Wire.OPENAI, request, toolCallCompletion("call_1", "get_weather", "{}"), true).getBodyAsString();
        String withoutEnd = body.replace("data: [DONE]\n\n", "").replaceAll("\"finish_reason\":\"[a-z_]+\"", "\"finish_reason\":null");

        assertThat(LlmResponseToolCalls.read(Provider.OPENAI, response().withBody(withoutEnd), null).getStatus(), is(Status.INCOMPLETE));
    }
}
