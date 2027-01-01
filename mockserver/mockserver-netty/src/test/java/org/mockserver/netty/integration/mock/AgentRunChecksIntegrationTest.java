package org.mockserver.netty.integration.mock;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.netty.MockServer;
import org.mockserver.serialization.ObjectMapperFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.core.Is.is;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * End to end over HTTP: MockServer mocks a two-call OpenAI agent run, records it, then answers each agent-run check
 * under {@code /mockserver/llm/} about that run, with no bare alias.
 */
public class AgentRunChecksIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private static final String RUN = "{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}";
    private static final String QUESTION = "{\"role\":\"user\",\"content\":\"Find a hotel in Paris\"}";
    private static final String SEARCH_CALL = "{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"city\\\":\\\"Paris\\\"}\"}}";

    private static MockServer mockServer;

    @BeforeClass
    public static void recordAnAgentRun() throws Exception {
        mockServer = new MockServer(configuration());
        String first = "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-4o\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},\"finish_reason\":\"tool_calls\"}],"
            + "\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":500,\"total_tokens\":1500}}";
        String second = "{\"id\":\"chatcmpl-2\",\"object\":\"chat.completion\",\"created\":2,\"model\":\"gpt-4o\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"hotel\\\":\\\"Ritz\\\"}\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":1100,\"completion_tokens\":20,\"total_tokens\":1120}}";
        HttpResponse<String> created = put("/mockserver/expectation", "["
            + "{\"priority\":10,\"times\":{\"remainingTimes\":1},\"httpRequest\":{\"method\":\"POST\",\"path\":\"/v1/chat/completions\"},"
            + "\"httpResponse\":{\"headers\":{\"content-type\":[\"application/json\"]},\"body\":" + ObjectMapperFactory.createObjectMapper().writeValueAsString(first) + "}},"
            + "{\"httpRequest\":{\"method\":\"POST\",\"path\":\"/v1/chat/completions\"},"
            + "\"httpResponse\":{\"headers\":{\"content-type\":[\"application/json\"]},\"body\":" + ObjectMapperFactory.createObjectMapper().writeValueAsString(second) + "}}]");
        assertThat(created.statusCode(), is(201));
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + "]}").statusCode(), is(200));
        assertThat(modelCall("{\"model\":\"gpt-4o\",\"messages\":[" + QUESTION + ",{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + SEARCH_CALL + "]},"
            + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"Ritz\"}]}").statusCode(), is(200));
    }

    @AfterClass
    public static void stopServer() {
        if (mockServer != null) {
            mockServer.stop();
        }
    }

    private static HttpResponse<String> modelCall(String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getLocalPort() + "/v1/chat/completions"))
            .timeout(Duration.ofSeconds(30)).header("content-type", "application/json").header("x-eval-run", "run-1")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getLocalPort() + path))
            .timeout(Duration.ofSeconds(30))
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return ObjectMapperFactory.createObjectMapper().readTree(response.body());
    }

    @Test
    public void shouldAnswerEveryAgentRunCheckOverHttp() throws Exception {
        HttpResponse<String> passed = put("/mockserver/llm/verifyAgentRun", "{\"provider\":\"AUTO\",\"run\":" + RUN
            + ",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}}],\"maxToolCalls\":1,\"maxCostUsd\":0.05}");
        assertThat(passed.body(), passed.statusCode(), is(202));
        assertThat(passed.headers().firstValue("content-type").orElse(""), startsWith("application/json"));
        assertThat(json(passed).path("result").asText(), is("PASS"));

        HttpResponse<String> failed = put("/mockserver/llm/verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"expectedTools\":[{\"name\":\"book\"}]}");
        assertThat(failed.statusCode(), is(406));
        assertThat(json(failed).path("problems").get(0).path("kind").asText(), is("MISSING_CALL"));

        assertThat(put("/mockserver/llm/verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":" + RUN + "}").statusCode(), is(202));
        assertThat(put("/mockserver/llm/verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.05,\"run\":" + RUN + "}").statusCode(), is(202));
        assertThat(put("/mockserver/llm/verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"required\":[\"hotel\"]},\"run\":" + RUN + "}").statusCode(), is(202));
        HttpResponse<String> explained = put("/mockserver/llm/explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + "}");
        assertThat(explained.statusCode(), is(200));
        assertThat(json(explained).path("toolCallSequence").toString(), is("[\"search\"]"));

        HttpResponse<String> partialRun = put("/mockserver/llm/verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":{\"source\":\"header\"}}");
        assertThat(partialRun.statusCode(), is(400));
        assertThat(json(partialRun).path("error").asText(), containsString("$.run.name"));
    }

    @Test
    public void shouldServeNoBareAlias() throws Exception {
        HttpResponse<String> bare = put("/llm/verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + RUN + ",\"maxToolCalls\":1}");

        // the path falls to the data plane, where no expectation matches it
        assertThat(bare.statusCode(), is(404));
    }
}
