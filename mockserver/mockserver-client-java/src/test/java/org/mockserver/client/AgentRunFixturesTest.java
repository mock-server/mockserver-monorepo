package org.mockserver.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.echo.http.EchoServer;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.MediaType;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.client.AgentRunCheck.agentRunCheck;
import static org.mockserver.client.AgentRunCheck.expectedTool;
import static org.mockserver.model.HttpResponse.response;

/**
 * Every case in {@code test-fixtures/agent-runs}: the typed check sends the fixture's body, and the answer MockServer
 * gave decodes, is a pass only for 202, and raises the usual errors from the verify methods.
 */
public class AgentRunFixturesTest {

    private static final Path FIXTURES = Paths.get("../../test-fixtures/agent-runs");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Comparator<JsonNode> NUMBERS_BY_VALUE = (a, b) ->
        a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1;
    private static final ObjectMapper DECIMAL_MAPPER = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private EchoServer echoServer;
    private MockServerClient mockServerClient;

    @Before
    public void startServer() {
        echoServer = new EchoServer(false);
        mockServerClient = new MockServerClient("localhost", echoServer.getPort());
    }

    @After
    public void stopServer() {
        echoServer.stop();
    }

    private static List<JsonNode> fixtures() throws IOException {
        List<JsonNode> fixtures = new ArrayList<>();
        try (Stream<Path> files = Files.list(FIXTURES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".json")).sorted().collect(Collectors.toList())) {
                fixtures.add(OBJECT_MAPPER.readTree(file.toFile()));
            }
        }
        assertThat(fixtures, hasSize(greaterThanOrEqualTo(15)));
        return fixtures;
    }

    private static String check(JsonNode fixture) {
        return fixture.path("request").path("path").asText().replace("/mockserver/llm/", "");
    }

    private String answer(JsonNode fixture) throws IOException {
        String body = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(fixture.path("response").path("json"));
        echoServer.withNextResponse(response().withStatusCode(fixture.path("response").path("status").asInt()).withBody(body, MediaType.JSON_UTF_8));
        return body;
    }

    private static AgentRun run(JsonNode body) {
        JsonNode run = body.path("run");
        return run.isMissingNode() ? null : new AgentRun(text(run, "source"), text(run, "name"), text(run, "value"));
    }

    private static String text(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asText() : null;
    }

    private static Integer integer(JsonNode node, String field) {
        return node.has(field) ? node.get(field).asInt() : null;
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        return node.has(field) ? node.get(field).decimalValue() : null;
    }

    private static AgentRunCheck agentRun(JsonNode body) {
        List<ExpectedTool> tools = new ArrayList<>();
        for (JsonNode tool : body.path("expectedTools")) {
            tools.add(expectedTool(text(tool, "name")).withArguments(tool.get("arguments")).withMinCalls(integer(tool, "minCalls")).withMaxCalls(integer(tool, "maxCalls")));
        }
        return agentRunCheck()
            .withProvider(text(body, "provider"))
            .withRun(run(body))
            .withOrder(text(body, "order"))
            .withExpectedTools(body.has("expectedTools") ? tools.toArray(new ExpectedTool[0]) : null)
            .withMaxToolCalls(integer(body, "maxToolCalls"))
            .withMaxCostUsd(decimal(body, "maxCostUsd"))
            .withPath(text(body, "path"))
            .withModel(text(body, "model"));
    }

    /**
     * The check the fixture describes, built from the typed request, as the two ways to call it.
     */
    private Supplier<Object> call(JsonNode fixture, boolean verify) {
        JsonNode body = fixture.path("request").path("body");
        switch (check(fixture)) {
            case "verifyAgentRun":
                return verify ? () -> mockServerClient.verifyAgentRun(agentRun(body)) : () -> mockServerClient.checkAgentRun(agentRun(body));
            case "verifyToolCall": {
                ToolCallCheck check = ToolCallCheck.toolCallCheck().withProvider(text(body, "provider")).withToolName(text(body, "toolName"))
                    .withArgumentsRegex(text(body, "argumentsRegex")).withAtLeast(integer(body, "atLeast")).withAtMost(integer(body, "atMost"))
                    .withPath(text(body, "path")).withRun(run(body));
                return verify ? () -> mockServerClient.verifyToolCall(check) : () -> mockServerClient.checkToolCall(check);
            }
            case "verifyCostBudget": {
                CostBudgetCheck check = CostBudgetCheck.costBudgetCheck().withProvider(text(body, "provider")).withMaxCostUsd(decimal(body, "maxCostUsd"))
                    .withModel(text(body, "model")).withPath(text(body, "path")).withRun(run(body));
                return verify ? () -> mockServerClient.verifyCostBudget(check) : () -> mockServerClient.checkCostBudget(check);
            }
            case "verifyStructuredOutput": {
                StructuredOutputCheck check = StructuredOutputCheck.structuredOutputCheck().withProvider(text(body, "provider"))
                    .withSchema(body.get("schema")).withPath(text(body, "path")).withRun(run(body));
                return verify ? () -> mockServerClient.verifyStructuredOutput(check) : () -> mockServerClient.checkStructuredOutput(check);
            }
            case "explainAgentRun": {
                AgentRunExplainRequest request = AgentRunExplainRequest.agentRunExplainRequest().withProvider(text(body, "provider"))
                    .withPath(text(body, "path")).withRun(run(body));
                return () -> mockServerClient.explainAgentRun(request);
            }
            default:
                throw new AssertionError("no client call for " + fixture.path("request").path("path").asText());
        }
    }

    private void assertSentAsTheFixture(JsonNode fixture) throws IOException {
        HttpRequest sent = echoServer.getLastRequest();
        String description = fixture.path("description").asText();
        assertThat(description, sent.getMethod().getValue(), is(fixture.path("request").path("method").asText()));
        assertThat(description, sent.getPath().getValue(), is(fixture.path("request").path("path").asText()));
        assertThat(description, sent.getFirstHeader("accept"), is("application/json"));
        assertThat(description, OBJECT_MAPPER.readTree(sent.getBodyAsString()), is(fixture.path("request").path("body")));
    }

    @Test
    public void shouldSendEachCheckAsTheFixtureAndReturnTheAnswerWhetherOrNotItPassed() throws IOException {
        for (JsonNode fixture : fixtures()) {
            int status = fixture.path("response").path("status").asInt();
            String description = fixture.path("description").asText();
            String body = answer(fixture);

            if (status == 400) {
                ServerErrorException error = assertThrows(ServerErrorException.class, () -> call(fixture, false).get());
                assertThat(description, error.getStatus(), is(400));
                assertThat(description, error.getMessage(), is(fixture.path("response").path("json").path("text").asText()));
            } else if (check(fixture).equals("explainAgentRun")) {
                JsonNode summary = (JsonNode) call(fixture, false).get();
                assertThat(description, summary, is(fixture.path("response").path("json")));
            } else if (check(fixture).equals("verifyAgentRun")) {
                AgentRunVerdict result = (AgentRunVerdict) call(fixture, false).get();
                JsonNode json = fixture.path("response").path("json");
                assertThat(description, result.statusCode(), is(status));
                assertThat(description, result.passed(), is(status == 202));
                assertThat(description, result.result(), is(json.path("result").asText()));
                assertThat(description, result.summary(), is(json.path("summary").asText()));
                assertThat(description, result.text(), is(json.path("text").asText()));
                assertThat(description, result.run(), is(run(json)));
                assertThat(description, result.observed().modelCalls(), is(json.path("observed").path("modelCalls").asInt()));
                assertThat(description, result.observed().toolCalls(), hasSize(json.path("observed").path("toolCalls").size()));
                assertThat(description, result.problems(), hasSize(json.path("problems").size()));
                for (int i = 0; i < json.path("problems").size(); i++) {
                    assertThat(description, result.problems().get(i).kind(), is(json.path("problems").get(i).path("kind").asText()));
                    assertThat(description, result.problems().get(i).message(), is(json.path("problems").get(i).path("message").asText()));
                }
                assertThat(description, result.json(), is(DECIMAL_MAPPER.readTree(body)));
            } else {
                AgentCheckResult result = (AgentCheckResult) call(fixture, false).get();
                JsonNode json = fixture.path("response").path("json");
                assertThat(description, result.statusCode(), is(status));
                assertThat(description, result.passed(), is(status == 202));
                assertThat(description, result.result(), is(json.path("result").asText()));
                assertThat(description, result.summary(), is(json.path("summary").asText()));
                assertThat(description, result.text(), is(json.path("text").asText()));
                assertThat(description, result.problems(), hasSize(json.path("problems").size()));
                for (int i = 0; i < json.path("problems").size(); i++) {
                    assertThat(description, result.problems().get(i).kind(), is(json.path("problems").get(i).path("kind").asText()));
                }
                assertThat(description, result.json(), is(DECIMAL_MAPPER.readTree(body)));
            }
            assertSentAsTheFixture(fixture);
        }
    }

    @Test
    public void shouldPassOrRaiseTheServersWordsFromEachVerify() throws IOException {
        for (JsonNode fixture : fixtures()) {
            if (check(fixture).equals("explainAgentRun")) {
                continue;
            }
            int status = fixture.path("response").path("status").asInt();
            String description = fixture.path("description").asText();
            String body = answer(fixture);

            if (status == 202) {
                assertThat(description, call(fixture, true).get(), notNullValue());
            } else if (status == 406) {
                AgentRunAssertionError error = assertThrows(AgentRunAssertionError.class, () -> call(fixture, true).get());
                assertThat(description, error.getMessage(), is(fixture.path("response").path("json").path("text").asText()));
                assertThat(description, error.getStatusCode(), is(406));
                assertThat(description, error.getBody(), is(body));
            } else {
                ServerErrorException error = assertThrows(ServerErrorException.class, () -> call(fixture, true).get());
                assertThat(description, error.getStatus(), is(status));
                assertThat(description, error.getMessage(), is(fixture.path("response").path("json").path("text").asText()));
            }
            assertSentAsTheFixture(fixture);
        }
    }

    @Test
    public void shouldReportAnInconclusiveRunAsMockServerCouldNotTell() throws IOException {
        for (String name : new String[]{"verifyAgentRun-inconclusive", "verifyCostBudget-inconclusive"}) {
            JsonNode fixture = OBJECT_MAPPER.readTree(FIXTURES.resolve(name + ".json").toFile());
            answer(fixture);

            AgentRunAssertionError error = assertThrows(AgentRunAssertionError.class, () -> call(fixture, true).get());

            assertThat(name, error.getMessage(), startsWith("INCONCLUSIVE: "));
            assertThat(name, error.getMessage(), containsString("no price is known for acme-local-7b"));
            assertThat(name, error.getBody(), containsString("\"result\" : \"INCONCLUSIVE\""));
        }
    }

    @Test
    public void shouldRaiseTheWholeAnswerWhenItHasNoText() {
        String body = "{\"result\":\"FAIL\",\"passed\":false,\"summary\":\"cancel was not called\"}";
        echoServer.withNextResponse(response().withStatusCode(406).withBody(body, MediaType.JSON_UTF_8));

        AgentRunAssertionError error = assertThrows(AgentRunAssertionError.class,
            () -> mockServerClient.verifyToolCall(ToolCallCheck.toolCallCheck().withToolName("cancel")));

        assertThat(error.getMessage(), is(body));
        assertThat(error.getBody(), is(body));
    }

    @Test
    public void shouldDecodeAVerdictFromANewerServer() throws IOException {
        JsonNode fixture = OBJECT_MAPPER.readTree(FIXTURES.resolve("verifyAgentRun-newer-server.json").toFile());
        answer(fixture);

        AgentRunVerdict result = (AgentRunVerdict) call(fixture, false).get();

        assertThat(result.passed(), is(false));
        assertThat(result.result(), is("PARTIAL"));
        assertThat(result.text(), startsWith("PARTIAL: "));
        assertThat(result.problems().get(1).kind(), is("LOOPED_TOOL"));
        assertThat(result.json().path("confidence").asDouble(), is(0.4));
        assertThat(result.json().path("observed").path("retries").asInt(), is(1));
    }

    @Test
    public void shouldKeepTheCostAsSent() throws IOException {
        JsonNode fixture = OBJECT_MAPPER.readTree(FIXTURES.resolve("verifyAgentRun-pass.json").toFile());
        answer(fixture);

        AgentRunVerdict result = mockServerClient.verifyAgentRun(agentRun(fixture.path("request").path("body")));

        assertThat(result.observed().costUsd(), is(new BigDecimal("0.00975")));
        assertThat(result.observed().toolCalls(), contains("search", "book"));
        assertThat(result.problems(), empty());
    }

    @Test
    public void shouldSendEmptyAndZeroValuesAsWritten() throws IOException {
        JsonNode cases = OBJECT_MAPPER.readTree(FIXTURES.resolve("requests/empty-and-zero-values.json").toFile()).path("cases");
        assertThat(cases.size(), greaterThanOrEqualTo(9));
        for (JsonNode testCase : cases) {
            String name = testCase.path("name").asText();
            String path = "/mockserver/llm/" + testCase.path("check").asText();
            ObjectNode fixture = OBJECT_MAPPER.createObjectNode();
            fixture.put("description", name);
            fixture.putObject("request").put("method", "PUT").put("path", path).set("body", testCase.path("body"));
            echoServer.withNextResponse(response().withStatusCode(path.endsWith("explainAgentRun") ? 200 : 202).withBody("{}", MediaType.JSON_UTF_8));

            call(fixture, false).get();

            HttpRequest sent = echoServer.getLastRequest();
            JsonNode body = OBJECT_MAPPER.readTree(sent.getBodyAsString());
            assertThat(name + " sent " + body, body.equals(NUMBERS_BY_VALUE, testCase.path("body")), is(true));
        }
    }

    @Test
    public void shouldSendOnlyTheFieldsThatWereSet() {
        assertThat(agentRunCheck().withRun(AgentRun.header("x-eval-run", "paris-3")).toJson(),
            is("{\"run\":{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"paris-3\"}}"));
        assertThat(agentRunCheck().withExpectedTools(expectedTool("search")).toJson(), is("{\"expectedTools\":[{\"name\":\"search\"}]}"));
        assertThat(ToolCallCheck.toolCallCheck().withToolName("search").toJson(), is("{\"toolName\":\"search\"}"));
        assertThat(CostBudgetCheck.costBudgetCheck().toJson(), is("{}"));
    }

    @Test
    public void shouldReadAnyOtherStatusAsAnError() {
        echoServer.withNextResponse(response().withStatusCode(200).withBody("{\"result\":\"PASS\",\"passed\":true}", MediaType.JSON_UTF_8));

        ServerErrorException error = assertThrows(ServerErrorException.class,
            () -> mockServerClient.checkAgentRun(agentRunCheck().withRun(AgentRun.header("x-eval-run", "paris-3"))));

        assertThat(error.getStatus(), is(200));
    }
}
