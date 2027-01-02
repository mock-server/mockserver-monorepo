package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunFixtures.Turn;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.log.MockServerEventLog;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.RUN_HEADER;
import static org.mockserver.llm.analysis.AgentRunFixtures.call;
import static org.mockserver.llm.analysis.AgentRunFixtures.exchange;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelRequest;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelResponse;
import static org.mockserver.llm.analysis.AgentRunFixtures.result;
import static org.mockserver.llm.analysis.AgentRunFixtures.searchThenBook;
import static org.mockserver.llm.analysis.AgentRunFixtures.textCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.toolCallCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.user;
import static org.mockserver.model.HttpRequest.request;

/**
 * The REST agent-run checks under {@code /mockserver/llm/}, through {@link HttpState#handle}, which the Netty server,
 * the WAR and the in-process server all route through: status codes, the design's examples, bad input, masking,
 * authentication, namespace-bound callers and the event-loop offload. Uses instance configuration only.
 */
public class AgentRunChecksEndpointTest {

    private static final ObjectMapper MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final List<String> CHECKS = Arrays.asList("verifyAgentRun", "verifyToolCall", "verifyCostBudget", "verifyStructuredOutput", "explainAgentRun");

    private HttpState httpState;

    private static class CapturingResponseWriter extends ResponseWriter {
        final CompletableFuture<HttpResponse> response = new CompletableFuture<>();
        volatile Thread writer;

        CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            writer = Thread.currentThread();
            this.response.complete(response);
        }
    }

    private void start(Configuration configuration) {
        // pinned, so a test that sets the JVM-wide default to a few milliseconds cannot make a log read time out
        if (configuration.maxFutureTimeoutInMillis() == null || configuration.maxFutureTimeoutInMillis() < 30_000L) {
            configuration.maxFutureTimeoutInMillis(60_000L);
        }
        MockServerLogger logger = new MockServerLogger(configuration, AgentRunChecksEndpointTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
    }

    private void start() {
        start(configuration());
    }

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    // as the server records each call: the received request on its own, then the exchange
    private void log(List<LogEntry> entries) {
        for (LogEntry entry : entries) {
            httpState.getMockServerLog().add(new LogEntry().setType(LogEntry.LogMessageType.RECEIVED_REQUEST).setCorrelationId(entry.getCorrelationId())
                .setHttpRequest(entry.getHttpRequest()).setMessageFormat("received request:{}").setArguments(entry.getHttpRequest()));
            httpState.getMockServerLog().add(entry);
        }
    }

    private HttpResponse put(String check, String body) throws Exception {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        assertThat(httpState.handle(request("/mockserver/llm/" + check).withMethod("PUT").withBody(body), responseWriter, false), is(true));
        return responseWriter.response.get(30, TimeUnit.SECONDS);
    }

    private static JsonNode json(HttpResponse response) throws Exception {
        return MAPPER.readTree(response.getBodyAsString());
    }

    private static String run(String value) {
        return "{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"" + value + "\"}";
    }

    private static String designRequest(String runValue, String maxCostUsd) {
        return "{\"provider\":\"AUTO\",\"run\":" + run(runValue) + ",\"order\":\"IN_ORDER\","
            + "\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}},{\"name\":\"book\",\"maxCalls\":1}],"
            + "\"maxToolCalls\":4,\"maxCostUsd\":" + maxCostUsd + "}";
    }

    // --- the design's examples ---

    @Test
    public void shouldAnswerAPassingRunWith202AndTheVerdict() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));

        HttpResponse response = put("verifyAgentRun", designRequest("paris-3", "0.05"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(202));
        // the response writer sets the content-type header from the body
        assertThat(response.getBody().getContentType(), startsWith("application/json"));
        JsonNode verdict = json(response);
        assertThat(verdict.path("result").asText(), is("PASS"));
        assertThat(verdict.path("passed").asBoolean(), is(true));
        assertThat(verdict.path("run").toString(), is(run("paris-3")));
        assertThat(verdict.path("observed").path("toolCalls").toString(), is("[\"search\",\"book\"]"));
        assertThat(verdict.path("observed").path("modelCalls").asInt(), is(3));
        assertThat(verdict.path("problems").toString(), is("[]"));
    }

    @Test
    public void shouldAnswerAWrongOrderWith406() throws Exception {
        start();
        Turn question = user("Book a hotel in Paris");
        Turn book = call("c1", "book", "{\"hotel\":\"Ritz\",\"nights\":2}");
        Turn booked = result("c1", "book", "booked b1");
        Turn search = call("c2", "search", "{\"city\":\"Paris\"}");
        Turn found = result("c2", "search", "Ritz");
        HttpRequest first = modelRequest(Wire.OPENAI, "paris-4", false, question);
        HttpRequest second = modelRequest(Wire.OPENAI, "paris-4", false, question, book, booked);
        HttpRequest third = modelRequest(Wire.OPENAI, "paris-4", false, question, book, booked, search, found);
        log(Arrays.asList(
            exchange(first, modelResponse(Wire.OPENAI, first, toolCallCompletion("c1", "book", "{\"hotel\":\"Ritz\",\"nights\":2}"), false)),
            exchange(second, modelResponse(Wire.OPENAI, second, toolCallCompletion("c2", "search", "{\"city\":\"Paris\"}"), false)),
            exchange(third, modelResponse(Wire.OPENAI, third, textCompletion("Booked"), false))
        ));

        HttpResponse response = put("verifyAgentRun", designRequest("paris-4", "0.05"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(406));
        JsonNode verdict = json(response);
        assertThat(verdict.path("result").asText(), is("FAIL"));
        assertThat(verdict.path("passed").asBoolean(), is(false));
        assertThat(verdict.path("observed").path("toolCalls").toString(), is("[\"book\",\"search\"]"));
        assertThat(verdict.path("problems").get(0).path("kind").asText(), is("WRONG_ORDER"));
        assertThat(verdict.path("problems").get(0).path("location").asText(), is("$.expectedTools[1]"));
    }

    @Test
    public void shouldAnswerAnOverBudgetRunWith406() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-5", false, textCompletion("Booked the Ritz")));

        HttpResponse response = put("verifyAgentRun", designRequest("paris-5", "0.001"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(406));
        JsonNode verdict = json(response);
        assertThat(verdict.path("result").asText(), is("FAIL"));
        assertThat(verdict.path("problems").get(0).path("kind").asText(), is("OVER_BUDGET"));
        assertThat(verdict.path("problems").get(0).path("location").asText(), is("$.maxCostUsd"));
    }

    @Test
    public void shouldAnswerAnInconclusiveRunWith406() throws Exception {
        start(configuration().clusterVerifyFanIn(true));
        log(searchThenBook(Wire.OPENAI, "paris-6", false, textCompletion("Booked the Ritz")));

        HttpResponse response = put("verifyAgentRun", designRequest("paris-6", "0.05"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(406));
        assertThat(json(response).path("result").asText(), is("INCONCLUSIVE"));
        assertThat(json(response).path("passed").asBoolean(), is(false));
    }

    @Test
    public void shouldAnswerAnUnknownRunWith406() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));

        HttpResponse response = put("verifyAgentRun", designRequest("no-such-run", "0.05"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(406));
        assertThat(json(response).path("problems").get(0).path("kind").asText(), is("RUN_NOT_FOUND"));
    }

    // --- bad input ---

    @Test
    public void shouldAnswerAVerificationWithoutARunOrACheckWith400() throws Exception {
        start();

        HttpResponse noRun = put("verifyAgentRun", "{\"provider\":\"OPENAI\",\"maxToolCalls\":1}");
        HttpResponse noCheck = put("verifyAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + run("r") + "}");
        HttpResponse notJson = put("verifyAgentRun", "{not json");

        assertThat(noRun.getBodyAsString(), noRun.getStatusCode(), is(400));
        assertThat(json(noRun).path("error").asText(), containsString("run"));
        assertThat(noCheck.getBodyAsString(), noCheck.getStatusCode(), is(400));
        assertThat(notJson.getBodyAsString(), notJson.getStatusCode(), is(400));
        assertThat(json(notJson).has("error"), is(true));
    }

    @Test
    public void shouldAnswerAnUnknownOrPartialRunFilterWith400OnEveryCheck() throws Exception {
        start();
        String[] badRuns = {
            "{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\"}",
            "{\"source\":\"path\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"r\"}",
            "{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"r\",\"regex\":true}",
            "\"r\""
        };
        Map<String, String> bodies = Map.of(
            "verifyAgentRun", "{\"provider\":\"OPENAI\",\"maxToolCalls\":1,\"run\":%s}",
            "verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":%s}",
            "verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":1,\"run\":%s}",
            "verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\"},\"run\":%s}",
            "explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":%s}"
        );
        for (String check : CHECKS) {
            for (String badRun : badRuns) {
                HttpResponse response = put(check, String.format(bodies.get(check), badRun));
                assertThat(check + " " + badRun + " " + response.getBodyAsString(), response.getStatusCode(), is(400));
                assertThat(check + " " + badRun, json(response).path("error").asText(), containsString("$.run"));
            }
        }
    }

    @Test
    public void shouldAnswerAPartialOrUnknownIsolationFilterWith400() throws Exception {
        start();

        HttpResponse partial = put("explainAgentRun", "{\"provider\":\"OPENAI\",\"isolationType\":\"header\",\"isolationKey\":\"" + RUN_HEADER + "\"}");
        HttpResponse unknown = put("explainAgentRun", "{\"provider\":\"OPENAI\",\"isolationType\":\"path\",\"isolationKey\":\"k\",\"isolationValue\":\"v\"}");
        HttpResponse both = put("explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + run("r") + ",\"isolationType\":\"header\",\"isolationKey\":\"k\",\"isolationValue\":\"v\"}");

        assertThat(partial.getBodyAsString(), partial.getStatusCode(), is(400));
        assertThat(json(partial).path("error").asText(), containsString("go together"));
        assertThat(unknown.getBodyAsString(), unknown.getStatusCode(), is(400));
        assertThat(both.getBodyAsString(), both.getStatusCode(), is(400));
    }

    @Test
    public void shouldListTheSupportedProvidersForAnUnknownProvider() throws Exception {
        start();

        HttpResponse response = put("verifyToolCall", "{\"provider\":\"NOPE\",\"toolName\":\"search\"}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(400));
        assertThat(json(response).path("kind").asText(), is("INVALID_REQUEST"));
        assertThat(json(response).path("error").asText(), is("invalid verifyToolCall request: $.provider: is not a provider MockServer has a codec for, found \"NOPE\""));
        assertThat(json(response).path("problems").path(0).path("location").asText(), is("$.provider"));
        assertThat(json(response).path("problems").path(0).path("found").asText(), is("NOPE"));
        assertThat(json(response).path("problems").path(0).path("expected").asText(), containsString("OPENAI"));
        assertThat(json(response).path("fix").asText(), containsString("AUTO"));
    }

    @Test
    public void shouldSayProviderNamesAreUpperCaseForALowerCaseProvider() throws Exception {
        start();

        for (String[] call : new String[][]{{"verifyToolCall", ",\"toolName\":\"search\""}, {"verifyCostBudget", ",\"maxCostUsd\":1"}, {"explainAgentRun", ""}}) {
            String check = call[0];
            HttpResponse response = put(check, "{\"provider\":\"openai\"" + call[1] + "}");

            assertThat(check + " " + response.getBodyAsString(), response.getStatusCode(), is(400));
            assertThat(check, json(response).path("error").asText(), is("invalid " + check + " request: $.provider: is not a provider MockServer has a codec for, found \"openai\"; provider names are upper case, such as \"OPENAI\""));
            assertThat(check, json(response).path("problems").path(0).path("found").asText(), is("openai"));
        }
        HttpResponse unknown = put("verifyToolCall", "{\"provider\":\"nope\",\"toolName\":\"search\"}");
        assertThat(json(unknown).path("error").asText(), is("invalid verifyToolCall request: $.provider: is not a provider MockServer has a codec for, found \"nope\"; provider names are upper case"));
    }

    @Test
    public void shouldNameAnUnknownFieldThatLooksLikeACredentialRatherThanMaskIt() throws Exception {
        start();

        HttpResponse response = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"apiKey\":\"sk-SECRETMARKER-0123456789\"}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(400));
        JsonNode problem = json(response).path("problems").path(0);
        assertThat(problem.path("kind").asText(), is("NOT_ALLOWED"));
        assertThat(problem.path("location").asText(), is("$.apiKey"));
        assertThat(problem.path("found").asText(), is("apiKey"));
        assertThat(problem.path("message").asText(), startsWith("unknown field 'apiKey'"));
        assertThat(response.getBodyAsString(), not(containsString("SECRETMARKER")));
    }

    @Test
    public void shouldSuggestTheFieldAnUnknownFieldWasProbablyMeantToBe() throws Exception {
        start();

        HttpResponse response = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolNmae\":\"search\"}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(400));
        JsonNode problem = json(response).path("problems").path(0);
        assertThat(problem.path("location").asText(), is("$.toolNmae"));
        assertThat(problem.path("message").asText(), startsWith("unknown field 'toolNmae': did you mean 'toolName'?"));
        assertThat(problem.path("hint").asText(), is("did you mean 'toolName'?"));
    }

    @Test
    public void shouldSuggestTheFieldAShortenedFieldName() throws Exception {
        start();

        HttpResponse response = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"tool\":\"search\"}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(400));
        JsonNode problem = json(response).path("problems").path(0);
        assertThat(problem.path("location").asText(), is("$.tool"));
        assertThat(problem.path("message").asText(), startsWith("unknown field 'tool': did you mean 'toolName'?"));
    }

    // --- the checks MCP offers too ---

    @Test
    public void shouldAnswerToolCallChecksWith202Or406() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));

        HttpResponse called = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":" + run("paris-3") + "}");
        HttpResponse tooOften = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atMost\":0,\"atLeast\":0,\"run\":" + run("paris-3") + "}");
        HttpResponse otherRun = put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"run\":" + run("paris-9") + "}");

        assertThat(called.getBodyAsString(), called.getStatusCode(), is(202));
        assertThat(json(called).path("satisfied").asBoolean(), is(true));
        assertThat(json(called).path("run").toString(), is(run("paris-3")));
        assertThat(tooOften.getBodyAsString(), tooOften.getStatusCode(), is(406));
        assertThat(otherRun.getBodyAsString(), otherRun.getStatusCode(), is(406));
        assertThat(json(otherRun).path("count").asInt(), is(0));
    }

    @Test
    public void shouldSayTheResultOnceAndKeepTheDeprecatedMessageTheSameAsText() throws Exception {
        start(configuration().maxLogEntries(2));
        log(searchThenBook(Wire.OPENAI, "paris-4", false, textCompletion("Booked the Ritz")));

        // the log lost entries, so an upper bound is undecided
        JsonNode undecided = json(put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"book\",\"atMost\":1,\"run\":" + run("paris-4") + "}"));

        assertThat(undecided.toString(), undecided.path("result").asText(), is("INCONCLUSIVE"));
        assertThat(undecided.toString(), undecided.path("text").asText().startsWith("INCONCLUSIVE: "), is(true));
        assertThat(undecided.toString(), undecided.path("text").asText().toLowerCase().contains("inconclusive: inconclusive"), is(false));
        assertThat(undecided.toString(), undecided.path("message").asText(), is(undecided.path("text").asText()));
    }

    @Test
    public void shouldNotPassACostCheckWithNothingPriced() throws Exception {
        start();

        HttpResponse nothing = put("verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":5}");

        assertThat(nothing.getBodyAsString(), nothing.getStatusCode(), is(406));
        assertThat(json(nothing).path("withinBudget").asBoolean(), is(true));
        assertThat(json(nothing).path("budgetCheckAuthoritative").asBoolean(), is(false));
    }

    @Test
    public void shouldNotPassACostCheckWithAnUnpricedModel() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));

        HttpResponse unpriced = put("verifyCostBudget", "{\"provider\":\"OPENAI\",\"model\":\"no-such-model\",\"maxCostUsd\":5,\"run\":" + run("paris-3") + "}");
        HttpResponse priced = put("verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":5,\"run\":" + run("paris-3") + "}");
        HttpResponse over = put("verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":0.000001,\"run\":" + run("paris-3") + "}");

        assertThat(unpriced.getBodyAsString(), unpriced.getStatusCode(), is(406));
        assertThat(json(unpriced).path("unpriceable").asInt(), is(3));
        assertThat(priced.getBodyAsString(), priced.getStatusCode(), is(202));
        assertThat(json(priced).path("checked").asInt(), is(3));
        assertThat(over.getBodyAsString(), over.getStatusCode(), is(406));
        assertThat(json(over).path("withinBudget").asBoolean(), is(false));
    }

    @Test
    public void shouldAnswerStructuredOutputChecksWith202Or406() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("{\"hotel\":\"Ritz\"}")));

        HttpResponse conforms = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\",\"required\":[\"hotel\"]},\"run\":" + run("paris-3") + "}");
        HttpResponse asText = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"{\\\"type\\\":\\\"object\\\",\\\"required\\\":[\\\"hotel\\\"]}\",\"run\":" + run("paris-3") + "}");
        HttpResponse breaks = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\",\"required\":[\"city\"]},\"run\":" + run("paris-3") + "}");
        HttpResponse none = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\"},\"run\":" + run("paris-9") + "}");

        assertThat(conforms.getBodyAsString(), conforms.getStatusCode(), is(202));
        assertThat(json(conforms).path("checked").asInt(), is(1));
        assertThat(json(conforms).path("skippedNoOutput").asInt(), is(2));
        assertThat(asText.getBodyAsString(), asText.getStatusCode(), is(202));
        assertThat(breaks.getBodyAsString(), breaks.getStatusCode(), is(406));
        assertThat(json(breaks).path("nonConforming").asInt(), is(1));
        assertThat(none.getBodyAsString(), none.getStatusCode(), is(406));
    }

    @Test
    public void shouldTakeAStructuredOutputSchemaOnlyInline() throws Exception {
        start();

        HttpResponse filePath = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":\"org/mockserver/model/schema/httpRequest.json\"}");
        HttpResponse array = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":[]}");
        HttpResponse missing = put("verifyStructuredOutput", "{\"provider\":\"OPENAI\"}");

        assertThat(filePath.getBodyAsString(), filePath.getStatusCode(), is(400));
        assertThat(json(filePath).path("error").asText(), is("invalid verifyStructuredOutput request: $.schema: must be a JSON Schema given inline, as a JSON object or its text"));
        assertThat(array.getBodyAsString(), array.getStatusCode(), is(400));
        assertThat(missing.getBodyAsString(), missing.getStatusCode(), is(400));
        assertThat(json(missing).path("error").asText(), is("invalid verifyStructuredOutput request: $.schema: is required and must not be blank"));
        assertThat(json(missing).path("problems").path(0).path("kind").asText(), is("REQUIRED"));
    }

    @Test
    public void shouldExplainARunWith200() throws Exception {
        start();
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));
        log(searchThenBook(Wire.OPENAI, "paris-9", false, textCompletion("Booked the Ritz")));

        HttpResponse byRun = put("explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + run("paris-3") + "}");
        HttpResponse byIsolation = put("explainAgentRun", "{\"provider\":\"OPENAI\",\"isolationType\":\"header\",\"isolationKey\":\"" + RUN_HEADER + "\",\"isolationValue\":\"paris-3\"}");

        assertThat(byRun.getBodyAsString(), byRun.getStatusCode(), is(200));
        assertThat(json(byRun).path("toolCallSequence").toString(), is("[\"search\",\"book\"]"));
        assertThat(byIsolation.getBodyAsString(), byIsolation.getStatusCode(), is(200));
        assertThat(json(byIsolation).path("toolCallSequence").toString(), is("[\"search\",\"book\"]"));
        assertThat(json(byIsolation).path("run").path("source").asText(), is("header"));
    }

    // --- masking ---

    @Test
    public void shouldNeverShowACredentialRunValueOrASecretTheRunCarries() throws Exception {
        start();
        String apiKey = "sk-proj-AbCdEfGhIjKlMnOpQrStUvWxYz0123456789";
        HttpRequest first = modelRequest(Wire.OPENAI, null, false, user("my key is " + apiKey)).withHeader("x-api-key", apiKey);
        log(Arrays.asList(exchange(first, modelResponse(Wire.OPENAI, first, textCompletion("{\"hotel\":\"" + apiKey + "\"}"), false))));
        String keyRun = "{\"source\":\"header\",\"name\":\"x-api-key\",\"value\":\"" + apiKey + "\"}";

        List<HttpResponse> responses = Arrays.asList(
            put("verifyAgentRun", "{\"provider\":\"OPENAI\",\"maxToolCalls\":0,\"run\":" + keyRun + "}"),
            put("verifyToolCall", "{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atLeast\":0,\"run\":" + keyRun + "}"),
            put("verifyCostBudget", "{\"provider\":\"OPENAI\",\"maxCostUsd\":1,\"run\":" + keyRun + "}"),
            put("verifyStructuredOutput", "{\"provider\":\"OPENAI\",\"schema\":{\"type\":\"object\",\"properties\":{\"hotel\":{\"type\":\"integer\"}}},\"run\":" + keyRun + "}"),
            put("explainAgentRun", "{\"provider\":\"OPENAI\",\"run\":" + keyRun + "}")
        );

        for (int i = 0; i < CHECKS.size(); i++) {
            String body = responses.get(i).getBodyAsString();
            assertThat(CHECKS.get(i) + " " + body, body, not(containsString("AbCdEfGhIjKlMnOp")));
            assertThat(CHECKS.get(i), json(responses.get(i)).path("run").path("value").asText(), is("***REDACTED***"));
        }
        // the checks ran on the raw run: it was found, and its prompt explained
        assertThat(responses.get(0).getBodyAsString(), responses.get(0).getStatusCode(), is(202));
        assertThat(json(responses.get(4)).path("messageCount").asInt(), is(1));
        assertThat(json(responses.get(3)).path("nonConforming").asInt(), is(1));
    }

    // --- routing, authentication and namespaces ---

    @Test
    public void shouldServeNoBareAlias() {
        start();
        for (String check : CHECKS) {
            CapturingResponseWriter responseWriter = new CapturingResponseWriter();
            assertThat(check, httpState.handle(request("/llm/" + check).withMethod("PUT").withBody("{}"), responseWriter, false), is(false));
            assertThat(check, responseWriter.response.isDone(), is(false));
        }
    }

    @Test
    public void shouldRefuseAnUnauthenticatedCallerOnEveryCheck() throws Exception {
        start();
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
            HttpResponse response = put(check, "{\"provider\":\"OPENAI\"}");
            assertThat(check + " " + response.getBodyAsString(), response.getStatusCode(), is(401));
            assertThat(check, response.getBodyAsString(), startsWith("Unauthorized for control plane"));
        }
    }

    @Test
    public void shouldRefuseACallerBoundToNamespacesOnEveryCheck() throws Exception {
        start(configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"))));
        httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
            @Override
            public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                return true;
            }

            @Override
            public AuthenticationResult authenticate(HttpRequest request) {
                return AuthenticationResult.authenticated("team-a", "verified-test", Map.of(), Set.of("team-a"));
            }
        });
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));
        for (String check : CHECKS) {
            HttpResponse response = put(check, "{\"provider\":\"OPENAI\",\"run\":" + run("paris-3") + "}");
            assertThat(check + " " + response.getBodyAsString(), response.getStatusCode(), is(403));
            assertThat(check, response.getBodyAsString(), containsString("controlPlaneNamespaceMapping binds to namespaces"));
        }
    }

    // --- the event loop and the concurrency cap ---

    @Test
    public void shouldRunTheCheckOffTheCallingThread() throws Exception {
        Configuration configuration = configuration();
        MockServerLogger logger = new MockServerLogger(configuration, AgentRunChecksEndpointTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger));
        log(searchThenBook(Wire.OPENAI, "paris-3", false, textCompletion("Booked the Ritz")));
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();

        assertThat(httpState.handle(request("/mockserver/llm/verifyAgentRun").withMethod("PUT").withBody(designRequest("paris-3", "0.05")), responseWriter, false), is(true));

        HttpResponse offloaded = responseWriter.response.get(30, TimeUnit.SECONDS);
        assertThat(offloaded.getBodyAsString(), offloaded.getStatusCode(), is(202));
        assertThat(responseWriter.writer == Thread.currentThread(), is(false));
    }

    @Test
    public void shouldAnswer429WhenTooManyChecksAreRunning() throws Exception {
        start();
        int taken = httpState.getAgentRunChecks().running().drainPermits();
        try {
            HttpResponse response = put("explainAgentRun", "{\"provider\":\"OPENAI\"}");

            assertThat(response.getBodyAsString(), response.getStatusCode(), is(429));
            assertThat(json(response).path("error").asText(), containsString("at most " + httpState.getAgentRunChecks().limit()));
            assertThat(json(response).path("kind").asText(), is("TOO_MANY_REQUESTS"));
            assertThat(json(response).path("docs").asText(), is("https://www.mock-server.com/mock_server/errors.html#TOO_MANY_REQUESTS"));
            assertThat(json(response).path("fix").asText(), not(is("")));
        } finally {
            httpState.getAgentRunChecks().running().release(taken);
        }
        HttpResponse explained = put("explainAgentRun", "{\"provider\":\"OPENAI\"}");
        assertThat(explained.getBodyAsString(), explained.getStatusCode(), is(200));
    }

    @Test
    public void shouldNeverReadAnUnreadableLogAsAnEmptyRun() throws Exception {
        // an event log whose read never completes, so every read times out
        Configuration configuration = configuration().maxFutureTimeoutInMillis(50L);
        HttpState unreadable = mock(HttpState.class);
        when(unreadable.getMockServerLog()).thenReturn(mock(MockServerEventLog.class));
        when(unreadable.getConfiguration()).thenReturn(configuration);
        when(unreadable.getMockServerLogger()).thenReturn(new MockServerLogger(configuration, AgentRunChecksEndpointTest.class));
        AgentRunChecks checks = new AgentRunChecks(unreadable);

        HttpResponse forbidden = checks.handle(request("/mockserver/llm/verifyToolCall").withMethod("PUT")
            .withBody("{\"provider\":\"OPENAI\",\"toolName\":\"search\",\"atLeast\":0,\"atMost\":0,\"run\":" + run("paris-3") + "}"));
        HttpResponse verdict = checks.handle(request("/mockserver/llm/verifyAgentRun").withMethod("PUT")
            .withBody("{\"provider\":\"OPENAI\",\"maxToolCalls\":0,\"run\":" + run("paris-3") + "}"));

        assertThat(forbidden.getBodyAsString(), forbidden.getStatusCode(), is(406));
        assertThat(json(forbidden).path("result").asText(), is("INCONCLUSIVE"));
        assertThat(json(forbidden).path("text").asText(), containsString("maxFutureTimeoutInMillis"));
        assertThat(verdict.getBodyAsString(), verdict.getStatusCode(), is(406));
        assertThat(json(verdict).path("result").asText(), is("INCONCLUSIVE"));
    }
}
