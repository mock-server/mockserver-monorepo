package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunFixtures.Turn;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem.Kind;
import org.mockserver.llm.analysis.AgentRunVerdict.Result;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.llm.cost.LlmPricing;
import org.mockserver.model.LogEventRequestAndResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.RUN_HEADER;
import static org.mockserver.llm.analysis.AgentRunFixtures.call;
import static org.mockserver.llm.analysis.AgentRunFixtures.exchange;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelRequest;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelResponse;
import static org.mockserver.llm.analysis.AgentRunFixtures.result;
import static org.mockserver.llm.analysis.AgentRunFixtures.searchThenBook;
import static org.mockserver.llm.analysis.AgentRunFixtures.streamedByMock;
import static org.mockserver.llm.analysis.AgentRunFixtures.textCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.toolCallCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.user;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Each row of the design's "never a silent pass" table, the masking of what a verdict shows, the caps, and runs
 * checked side by side.
 */
public class AgentRunVerifierTest {

    private static final ObjectMapper MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final AgentRunVerifier.Loss NO_LOSS = new AgentRunVerifier.Loss(0, 0);
    private static final String STRICT_SEARCH_BOOK = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]";
    private static final String IN_ORDER_SEARCH_BOOK = "\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]";

    private final List<MockServerEventLog> eventLogs = new ArrayList<>();

    @After
    public void stopEventLogs() {
        eventLogs.forEach(MockServerEventLog::stop);
    }

    private MockServerEventLog eventLog(Configuration configuration) {
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunVerifierTest.class), mock(Scheduler.class), false);
        eventLogs.add(eventLog);
        return eventLog;
    }

    private AgentRunVerifier verifier(Configuration configuration) {
        return new AgentRunVerifier(eventLog(configuration), configuration, new MockServerLogger(configuration, AgentRunVerifierTest.class));
    }

    private AgentRunVerifier verifier() {
        return verifier(configuration());
    }

    private static AgentRunVerification verification(String checks) {
        return verification("ANTHROPIC", "run-1", checks);
    }

    private static AgentRunVerification verification(String provider, String runValue, String checks) {
        return AgentRunVerification.fromJson("{\"provider\":\"" + provider + "\",\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"" + runValue + "\"}," + checks + "}");
    }

    private static List<LogEntry> anthropicRun(String runValue) {
        return searchThenBook(Wire.ANTHROPIC, runValue, false, textCompletion("Booked."));
    }

    private static Problem problem(AgentRunVerdict verdict, Kind kind) {
        for (Problem problem : verdict.getProblems()) {
            if (problem.getKind() == kind) {
                return problem;
            }
        }
        throw new AssertionError("no " + kind + " problem in " + verdict.toJsonString());
    }

    private static List<String> gaps(AgentRunVerdict verdict, java.util.function.Function<Problem, String> field) {
        List<String> texts = new ArrayList<>();
        for (Problem problem : verdict.getProblems()) {
            if (problem.getKind() == Kind.INCOMPLETE_EVIDENCE) {
                texts.add(field.apply(problem));
            }
        }
        return texts;
    }

    // --- row: no recorded requests for the run ---

    @Test
    public void shouldFailWithRunNotFoundWhenNoRequestCarriesTheRunValue() {
        AgentRunVerdict verdict = verifier().evaluate(verification("ANTHROPIC", "run-2", IN_ORDER_SEARCH_BOOK), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.isPassed(), is(false));
        assertThat(verdict.httpStatusCode(), is(406));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
        assertThat(verdict.getProblems().get(0).getMessage(), is("no requests were recorded for the run"));
        assertThat(verdict.getObserved().getModelCalls(), is(0));
    }

    @Test
    public void shouldFailWithRunNotFoundForACheckThatNeedsNothingWhenTheRunIsMissing() {
        // a STRICT empty list asks for no tool calls, which a missing run would otherwise satisfy
        AgentRunVerdict verdict = verifier().evaluate(verification("ANTHROPIC", "run-2", "\"order\":\"STRICT\",\"expectedTools\":[]"), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
    }

    @Test
    public void shouldCompareTheRunValueLiterallyNotAsARegexOrPrefix() {
        for (String value : new String[]{"run-.*", "run-", "RUN-1", "run-1 "}) {
            AgentRunVerdict verdict = verifier().evaluate(verification("ANTHROPIC", value, IN_ORDER_SEARCH_BOOK), anthropicRun("run-1"), NO_LOSS, false);
            assertThat(value, verdict.getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
        }
    }

    @Test
    public void shouldCompareTheRunHeaderNameIgnoringCase() {
        AgentRunVerification upperCaseName = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"header\",\"name\":\"X-EVAL-RUN\",\"value\":\"run-1\"}," + IN_ORDER_SEARCH_BOOK + "}");

        assertThat(verifier().evaluate(upperCaseName, anthropicRun("run-1"), NO_LOSS, false).getResult(), is(Result.PASS));
    }

    @Test
    public void shouldSelectARunByQueryParameterOrCookie() {
        List<LogEntry> entries = anthropicRun(null);
        for (LogEntry entry : entries) {
            ((HttpRequest) entry.getHttpRequest()).withQueryStringParameter("run", "q-1").withCookie("run", "c-1");
        }
        AgentRunVerification byQuery = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"queryParameter\",\"name\":\"run\",\"value\":\"q-1\"}," + STRICT_SEARCH_BOOK + "}");
        AgentRunVerification byCookie = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"cookie\",\"name\":\"run\",\"value\":\"c-1\"}," + STRICT_SEARCH_BOOK + "}");
        AgentRunVerification wrongCookie = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"cookie\",\"name\":\"run\",\"value\":\"q-1\"}," + STRICT_SEARCH_BOOK + "}");

        assertThat(verifier().evaluate(byQuery, entries, NO_LOSS, false).getResult(), is(Result.PASS));
        assertThat(verifier().evaluate(byCookie, entries, NO_LOSS, false).getResult(), is(Result.PASS));
        assertThat(verifier().evaluate(wrongCookie, entries, NO_LOSS, false).getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
    }

    @Test
    public void shouldFailWithRunNotFoundWhenTheRunHasNoModelCalls() {
        List<LogEntry> entries = Collections.singletonList(exchange(request("/weather").withHeader(RUN_HEADER, "run-1"), response("sunny")));

        AgentRunVerdict verdict = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
        assertThat(verdict.getProblems().get(0).getMessage(), containsString("none is a model call"));
    }

    // --- row: the run exists but made no tool calls ---

    @Test
    public void shouldFailWhenARequiredToolIsNeverCalledAndPassWhenNoneIsRequired() {
        HttpRequest only = modelRequest(Wire.ANTHROPIC, "run-1", false, user("hello"));
        List<LogEntry> entries = Collections.singletonList(exchange(only, modelResponse(Wire.ANTHROPIC, only, textCompletion("hi"), false)));

        AgentRunVerdict required = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\"}]"), entries, NO_LOSS, false);
        AgentRunVerdict noneAllowed = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[]"), entries, NO_LOSS, false);

        assertThat(required.getResult(), is(Result.FAIL));
        assertThat(required.getProblems().get(0).getKind(), is(Kind.MISSING_CALL));
        assertThat(required.getProblems().get(0).getFound(), is("no tool calls"));
        assertThat(noneAllowed.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldFailAStrictEmptyListWhenTheRunCallsATool() {
        AgentRunVerdict verdict = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[]"), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.UNEXPECTED_CALL));
        assertThat(verdict.getProblems().get(0).getMessage(), is("search was called, but the run should make no tool calls"));
    }

    // --- row: the log evicted or dropped entries ---

    @Test
    public void shouldBeInconclusiveAfterEvictionOrDropsWhenThePassNeedsAnUpperBoundStrictOrCost() {
        for (AgentRunVerifier.Loss loss : new AgentRunVerifier.Loss[]{new AgentRunVerifier.Loss(5, 0), new AgentRunVerifier.Loss(0, 3)}) {
            List<LogEntry> entries = anthropicRun("run-1");
            assertThat("strict", verifier().evaluate(verification(STRICT_SEARCH_BOOK), entries, loss, false).getResult(), is(Result.INCONCLUSIVE));
            assertThat("maxCalls", verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]"), entries, loss, false).getResult(), is(Result.INCONCLUSIVE));
            assertThat("maxToolCalls", verifier().evaluate(verification("\"maxToolCalls\":2"), entries, loss, false).getResult(), is(Result.INCONCLUSIVE));
            assertThat("cost", verifier().evaluate(verification("\"maxCostUsd\":100"), entries, loss, false).getResult(), is(Result.INCONCLUSIVE));
            // a lower bound seen in the log stays proven
            assertThat("lower bound", verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, loss, false).getResult(), is(Result.PASS));
            // an upper bound already broken by what was seen stays broken
            assertThat("broken upper bound", verifier().evaluate(verification("\"maxToolCalls\":1"), entries, loss, false).getResult(), is(Result.FAIL));
        }
    }

    @Test
    public void shouldBeInconclusiveAfterEvictionEvenWhenFailVerificationOnEvictedLogIsOff() {
        Configuration configuration = configuration().maxLogEntries(4).failVerificationOnEvictedLog(false);
        MockServerEventLog eventLog = eventLog(configuration);
        // another run fills the log first, so the run checked is complete but the log is not
        for (LogEntry entry : anthropicRun("other")) {
            eventLog.add(entry);
        }
        for (LogEntry entry : anthropicRun("run-1")) {
            eventLog.add(entry);
        }
        assertThat(eventLog.getEvictedLogEntryCount() > 0, is(true));
        AgentRunVerifier verifier = new AgentRunVerifier(eventLog, configuration, new MockServerLogger(configuration, AgentRunVerifierTest.class));

        AgentRunVerdict strict = verifier.verify(verification(STRICT_SEARCH_BOOK));
        AgentRunVerdict lowerBound = verifier.verify(verification(IN_ORDER_SEARCH_BOOK));

        assertThat(strict.toJsonString(), strict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(strict, Problem::getMessage), hasItem(containsString("evicted")));
        assertThat(lowerBound.toJsonString(), lowerBound.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldReadTheLossAsTheSnapshotIsTakenSoAResetAfterItCannotHideIt() throws Exception {
        Configuration configuration = configuration().maxLogEntries(4);
        MockServerEventLog eventLog = eventLog(configuration);
        for (LogEntry entry : anthropicRun("other")) {
            eventLog.add(entry);
        }
        for (LogEntry entry : anthropicRun("run-1")) {
            eventLog.add(entry);
        }
        java.util.concurrent.CompletableFuture<long[]> seen = new java.util.concurrent.CompletableFuture<>();

        eventLog.retrieveRequestResponseMessageLogEntriesWithLoss((snapshot, loss) -> {
            // a reset that lands while the snapshot is scanned zeroes the counters, not the loss already read
            eventLog.reset();
            seen.complete(loss.clone());
        });

        long[] loss = seen.get(30, TimeUnit.SECONDS);
        assertThat(loss[0] > 0, is(true));
        assertThat(eventLog.getEvictedLogEntryCount(), is(0L));
    }

    // --- row: a truncated or undecodable body, an unpriced model, missing usage ---

    @Test
    public void shouldBeInconclusiveWhenTheFinalResponseWasCutShort() {
        for (String header : new String[]{MockServerEventLog.TRUNCATED_BODY_HEADER, RecordingHeaders.STREAM_TRUNCATED, RecordingHeaders.STREAM_CLOSED_BY_CLIENT, RecordingHeaders.STREAM_CLOSED_BY_STOP}) {
            List<LogEntry> entries = anthropicRun("run-1");
            entries.get(2).getHttpResponse().withHeader(header, "1");

            AgentRunVerdict strict = verifier().evaluate(verification(STRICT_SEARCH_BOOK), entries, NO_LOSS, false);
            AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, NO_LOSS, false);
            AgentRunVerdict cost = verifier().evaluate(verification("\"maxCostUsd\":100"), entries, NO_LOSS, false);

            assertThat(header, strict.getResult(), is(Result.INCONCLUSIVE));
            assertThat(header, lowerBound.getResult(), is(Result.PASS));
            assertThat(header, cost.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    @Test
    public void shouldBeInconclusiveWhenTheLatestRequestWasCutShort() {
        List<LogEntry> entries = anthropicRun("run-1");
        ((HttpRequest) entries.get(2).getHttpRequest()).withHeader(MockServerEventLog.TRUNCATED_BODY_HEADER, "99999");

        AgentRunVerdict verdict = verifier().evaluate(verification(STRICT_SEARCH_BOOK), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("model call 3's request could not be read")));
    }

    @Test
    public void shouldNotReadAnUnreadableFinalResponseAsOneWithNoToolCalls() {
        for (String body : new String[]{"not json", "{\"unexpected\":\"shape\"}", "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{}}\n\n"}) {
            List<LogEntry> entries = anthropicRun("run-1");
            entries.get(2).setHttpResponse(response().withStatusCode(200).withBody(body));

            AgentRunVerdict forbidden = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]"), entries, NO_LOSS, false);

            assertThat(body, forbidden.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    @Test
    public void shouldReadAnErrorResponseAsOneWithNoToolCallsAndNoCost() {
        List<LogEntry> entries = anthropicRun("run-1");
        entries.get(2).setHttpResponse(response().withStatusCode(529).withBody("{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\"}}"));

        AgentRunVerdict verdict = verifier().evaluate(verification(STRICT_SEARCH_BOOK + ",\"maxCostUsd\":100"), entries, NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldBeInconclusiveWhenAModelHasNoPrice() {
        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxCostUsd\":100,\"model\":\"no-such-model-anywhere\""), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("no price is known for no-such-model-anywhere")));
    }

    @Test
    public void shouldBeInconclusiveNotWithinBudgetWhenAStreamReportsNoUsage() {
        // without stream_options.include_usage an OpenAI stream carries no token counts
        List<LogEntry> entries = new ArrayList<>();
        HttpRequest streamed = modelRequest(Wire.OPENAI, "run-1", true, user("hello"));
        ObjectNode body = (ObjectNode) json(streamed.getBodyAsString());
        body.remove("stream_options");
        streamed.withBody(body.toString());
        entries.add(exchange(streamed, modelResponse(Wire.OPENAI, streamed, textCompletion("hi"), true)));

        AgentRunVerdict verdict = verifier().evaluate(verification("OPENAI", "run-1", "\"maxCostUsd\":100"), entries, NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getHint), hasItem(containsString("stream_options.include_usage")));
    }

    @Test
    public void shouldBeInconclusiveNotWithinBudgetWhenEveryMockedStreamFailedBeforeItsFirstByte() {
        List<LogEntry> entries = new ArrayList<>();
        for (LogEntry entry : searchThenBook(Wire.ANTHROPIC, "run-1", true, textCompletion("Booked."))) {
            entries.add(streamedByMock((HttpRequest) entry.getHttpRequest()));
        }

        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxCostUsd\":100"), entries, NO_LOSS, false);

        // each failed stream cost nothing, but the histories show calls that were not recorded
        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getObserved().getCostUsd(), is(nullValue()));
        assertThat(verdict.getObserved().getCostLowUsd().signum(), is(0));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("whose first call was not recorded")));
    }

    @Test
    public void shouldBeInconclusiveWhenAStreamHasNoEnd() {
        List<LogEntry> entries = searchThenBook(Wire.ANTHROPIC, "run-1", true, toolCallCompletion("c3", "cancel", "{}"));
        HttpResponse last = entries.get(2).getHttpResponse();
        String withoutStop = last.getBodyAsString().replaceAll("event: message_stop\ndata: [^\n]*\n\n", "");
        entries.get(2).setHttpResponse(response().withStatusCode(200).withBody(withoutStop));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("message_stop")));
    }

    @Test
    public void shouldBeInconclusiveWhenAnArgumentsMatcherCannotDecide() {
        // the arguments start {"city":"aaa…, so the pattern must reach the a run to backtrack on it
        String city = "a".repeat(1 << 16);
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", "search", "{\"city\":\"" + city + "\"}"), false)));
        AgentRunVerifier verifier = verifier(configuration().regexMatchingTimeoutMillis(1L));

        AgentRunVerdict verdict = verifier.evaluate(verification("\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"type\":\"REGEX\",\"regex\":\"[^a]*(a|aa)+z.*\"},\"maxCalls\":0}]"), entries, NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("could not decide")));
    }

    // --- row: a history that does not extend the previous request ---

    @Test
    public void shouldDecideARunEndingWithASideCall() {
        List<LogEntry> entries = anthropicRun("run-1");
        // a sub-agent or side call under the same run value, with its own short history
        HttpRequest side = modelRequest(Wire.ANTHROPIC, "run-1", false, user("summarise the title"));
        entries.add(exchange(side, modelResponse(Wire.ANTHROPIC, side, textCompletion("Paris trip"), false)));

        AgentRunVerdict strict = verifier().evaluate(verification(STRICT_SEARCH_BOOK), entries, NO_LOSS, false);
        AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, NO_LOSS, false);
        AgentRunVerdict broken = verifier().evaluate(verification("\"maxToolCalls\":0"), entries, NO_LOSS, false);

        // the side call is a conversation of its own, whose first call was seen
        assertThat(strict.toJsonString(), strict.getResult(), is(Result.PASS));
        assertThat(lowerBound.getResult(), is(Result.PASS));
        assertThat(broken.getResult(), is(Result.FAIL));
    }

    @Test
    public void shouldFailABrokenUpperBoundEvenWhenTheHistoryDoesNotExtend() {
        List<LogEntry> entries = anthropicRun("run-1");
        HttpRequest compacted = modelRequest(Wire.ANTHROPIC, "run-1", false, user("summary of earlier turns"),
            call("c9", "search", "{\"city\":\"Lyon\"}"), result("c9", "search", "none"));
        entries.add(exchange(compacted, modelResponse(Wire.ANTHROPIC, compacted, textCompletion("done"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxToolCalls\":0"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.TOO_MANY_CALLS));
    }

    @Test
    public void shouldBeInconclusiveWhenTheProviderStoresTheConversation() {
        List<LogEntry> entries = searchThenBook(Wire.OPENAI_RESPONSES, "run-1", false, textCompletion("Booked."));
        HttpRequest last = (HttpRequest) entries.get(2).getHttpRequest();
        ObjectNode body = (ObjectNode) json(last.getBodyAsString());
        body.put("previous_response_id", "resp_123");
        last.withBody(body.toString());

        AgentRunVerdict verdict = verifier().evaluate(verification("OPENAI_RESPONSES", "run-1", STRICT_SEARCH_BOOK), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("previous_response_id")));
    }

    @Test
    public void shouldBeInconclusiveWhenAToolResultHasNoCallInTheHistory() {
        // previous_response_id with only the new tool output: the call that produced it is not in the request
        HttpRequest continued = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"), result("c1", "search", "Ritz"));
        List<LogEntry> entries = Collections.singletonList(exchange(continued, modelResponse(Wire.ANTHROPIC, continued, textCompletion("ok"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[]"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("model call 1 continues a conversation whose first call was not recorded")));
    }

    @Test
    public void shouldCountACallOfAnotherConversationAndOneOnlyAHistoryShows() {
        List<LogEntry> entries = anthropicRun("run-1");
        // the first response asked for search, but the next request's history does not hold it
        HttpRequest skipped = modelRequest(Wire.ANTHROPIC, "run-1", false, user("Book a hotel in Paris"));
        entries.set(1, exchange(skipped, modelResponse(Wire.ANTHROPIC, skipped, toolCallCompletion("c2", "book", "{}"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]"), entries, NO_LOSS, false);

        // call 2 is a conversation of its own that asked for book; call 3's history shows a book no recorded call asked for
        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getObserved().getToolCalls(), is(Arrays.asList("search", "book", "book")));
    }

    // --- row: cluster fan-in ---

    @Test
    public void shouldBeInconclusiveInsteadOfPassWithClusterFanIn() {
        AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), anthropicRun("run-1"), NO_LOSS, true);
        AgentRunVerdict cost = verifier().evaluate(verification("\"maxCostUsd\":100"), anthropicRun("run-1"), NO_LOSS, true);
        AgentRunVerdict broken = verifier().evaluate(verification("\"maxToolCalls\":1"), anthropicRun("run-1"), NO_LOSS, true);

        assertThat(lowerBound.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(lowerBound, Problem::getMessage), hasItem(containsString("cluster fan-in")));
        assertThat(cost.getResult(), is(Result.INCONCLUSIVE));
        assertThat(broken.getResult(), is(Result.FAIL));
    }

    @Test
    public void shouldReadClusterFanInFromTheConfiguration() {
        Configuration configuration = configuration().clusterVerifyFanIn(true);
        MockServerEventLog eventLog = eventLog(configuration);
        anthropicRun("run-1").forEach(eventLog::add);

        AgentRunVerdict verdict = new AgentRunVerifier(eventLog, configuration, null).verify(verification(IN_ORDER_SEARCH_BOOK));

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    // --- the response shape ---

    @Test
    public void shouldWriteTheDesignedJsonForAWrongOrder() {
        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"book\"},{\"name\":\"search\"}],\"maxCostUsd\":100"), anthropicRun("run-1"), NO_LOSS, false);
        JsonNode json = json(verdict.toJsonString());

        assertThat(json.path("result").asText(), is("FAIL"));
        assertThat(json.path("passed").asBoolean(), is(false));
        assertThat(json.path("run").toString(), is("{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"}"));
        assertThat(json.path("summary").asText(), is("search was called before book"));
        assertThat(json.path("observed").path("modelCalls").asInt(), is(3));
        assertThat(json.path("observed").path("toolCallCount").asInt(), is(2));
        assertThat(json.path("observed").path("toolCalls").toString(), is("[\"search\",\"book\"]"));
        assertThat(json.path("observed").path("costUsd").isNumber(), is(true));
        JsonNode problem = json.path("problems").path(0);
        assertThat(problem.path("kind").asText(), is("WRONG_ORDER"));
        assertThat(problem.path("location").asText(), is("$.expectedTools[1]"));
        assertThat(problem.path("expected").asText(), is("search after book"));
        assertThat(problem.path("found").asText(), is("search at call 1, book at call 2"));
        assertThat(problem.path("message").asText(), is("no call to search follows book"));
        assertThat(problem.path("hint").asText(), is("Fix the agent's order, or use ANY_ORDER if order does not matter"));
    }

    @Test
    public void shouldSummariseAPass() {
        AgentRunVerdict verdict = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK + ",\"maxCostUsd\":100"), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.PASS));
        assertThat(verdict.httpStatusCode(), is(202));
        assertThat(verdict.getSummary(), containsString("2 tool calls in the expected order; cost "));
        assertThat(verdict.getProblems(), is(empty()));
    }

    @Test
    public void shouldNestSchemaProblemsForArgumentsThatFailAJsonSchema() {
        String schema = "{\\\"type\\\":\\\"object\\\",\\\"properties\\\":{\\\"city\\\":{\\\"enum\\\":[\\\"London\\\"]}},\\\"required\\\":[\\\"city\\\"]}";
        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"" + schema + "\"}}]"),
            anthropicRun("run-1"), NO_LOSS, false);

        Problem mismatch = problem(verdict, Kind.ARGUMENTS_MISMATCH);
        assertThat(mismatch.getSchemaProblems().isEmpty(), is(false));
        assertThat(json(verdict.toJsonString()).path("problems").path(0).path("schemaProblems").path(0).path("kind").asText(), is("ENUM"));
    }

    // --- masking ---

    @Test
    public void shouldNeverShowARunValueSentAsACredential() {
        String key = "sk-ant-api03-SECRETSECRETSECRETSECRET";
        List<LogEntry> entries = searchThenBook(Wire.ANTHROPIC, null, false, textCompletion("Booked."));
        entries.forEach(entry -> ((HttpRequest) entry.getHttpRequest()).withHeader("x-api-key", key));
        AgentRunVerification verification = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"header\",\"name\":\"x-api-key\",\"value\":\"" + key + "\"},"
            + "\"expectedTools\":[{\"name\":\"book\"},{\"name\":\"search\"}]}");

        AgentRunVerdict verdict = verifier().evaluate(verification, entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(json(verdict.toJsonString()).path("run").path("value").asText(), is("***REDACTED***"));
        assertThat(verdict.toJsonString(), not(containsString("SECRETSECRET")));
    }

    @Test
    public void shouldMaskRecordedCredentialsAndCredentialShapesInWhatTheCallsSent() {
        String headerKey = "plain-key-1234567890";
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go")).withHeader("x-api-key", headerKey);
        String arguments = "{\"key\":\"" + headerKey + "\",\"token\":\"ghp_ABCDEFGHIJKLMNOPQRSTUVWX\"}";
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", "search", arguments), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}}]"), entries, NO_LOSS, false);

        String found = problem(verdict, Kind.ARGUMENTS_MISMATCH).getFound();
        assertThat(found, containsString("***REDACTED***"));
        assertThat(found, not(containsString(headerKey)));
        assertThat(found, not(containsString("ghp_ABCDEFGHIJKLMNOP")));
    }

    @Test
    public void shouldMaskBeforeShorteningSoACutNeverShowsPartOfASecret() {
        String key = "sk-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        String arguments = "{\"pad\":\"" + "p".repeat(AgentRunVerifier.MAX_VALUE_CHARACTERS - 30) + "\",\"key\":\"" + key + "\"}";
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", "search", arguments), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}}]"), entries, NO_LOSS, false);

        String found = problem(verdict, Kind.ARGUMENTS_MISMATCH).getFound();
        assertThat(found.length(), lessThanOrEqualTo(AgentRunVerifier.MAX_VALUE_CHARACTERS));
        assertThat(found, not(containsString("sk-ABC")));
    }

    @Test
    public void shouldMaskSchemaProblems() {
        String headerKey = "plain-key-1234567890";
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go")).withHeader("authorization", "Bearer " + headerKey);
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first,
            toolCallCompletion("c1", "search", "{\"city\":\"" + headerKey + "\"}"), false)));
        String schema = "{\\\"properties\\\":{\\\"city\\\":{\\\"enum\\\":[\\\"London\\\"]}}}";

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":\"" + schema + "\"}}]"), entries, NO_LOSS, false);

        assertThat(problem(verdict, Kind.ARGUMENTS_MISMATCH).getSchemaProblems().isEmpty(), is(false));
        assertThat(verdict.toJsonString(), not(containsString(headerKey)));
    }

    @Test
    public void shouldDecideOnRawValuesWhenRedactSecretsInLogIsOn() {
        String token = "Bearer run-token-1234567890";
        Configuration configuration = configuration().redactSecretsInLog(true);
        MockServerEventLog eventLog = eventLog(configuration);
        for (LogEntry entry : searchThenBook(Wire.ANTHROPIC, null, false, textCompletion("Booked."))) {
            ((HttpRequest) entry.getHttpRequest()).withHeader("Authorization", token);
            eventLog.add(entry);
        }
        AgentRunVerification verification = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"header\",\"name\":\"Authorization\",\"value\":\"" + token + "\"}," + STRICT_SEARCH_BOOK + "}");

        AgentRunVerdict verdict = new AgentRunVerifier(eventLog, configuration, null).verify(verification);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.toJsonString(), not(containsString("run-token-1234567890")));
    }

    // --- caps ---

    @Test
    public void shouldBeInconclusiveForARunOfMoreExchangesThanOneCheckReads() {
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i <= AgentRunVerifier.MAX_EXCHANGES; i++) {
            entries.add(exchange(request("/v1/messages").withHeader(RUN_HEADER, "run-1"), response("{}")));
        }

        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxToolCalls\":100"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getProblems().get(0).getMessage(), containsString("more than the 1000 one check reads"));
    }

    @Test
    public void shouldBeInconclusiveForARunWithMoreBodyBytesThanOneCheckReads() {
        AgentRunVerifier verifier = verifier();
        verifier.maxDecodedBytes = 1024;

        AgentRunVerdict verdict = verifier.evaluate(verification(IN_ORDER_SEARCH_BOOK), anthropicRun("run-1"), NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getProblems().get(0).getMessage(), containsString("bytes of bodies, more than the 1024"));
    }

    @Test
    public void shouldListAtMostTwentyFiveProblemsAndFiftyCalls() {
        List<Turn> history = new ArrayList<>();
        history.add(user("go"));
        for (int i = 0; i < 60; i++) {
            history.add(call("c" + i, "step" + i, "{}"));
            history.add(result("c" + i, "step" + i, "ok"));
        }
        // the run starts with the first call, whose response asks for step0, so the last history is all the run's own
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        HttpRequest last = modelRequest(Wire.ANTHROPIC, "run-1", false, history.toArray(new Turn[0]));
        List<LogEntry> entries = Arrays.asList(
            exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c0", "step0", "{}"), false)),
            exchange(last, modelResponse(Wire.ANTHROPIC, last, textCompletion("done"), false)));
        StringBuilder expected = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            expected.append(i == 0 ? "" : ",").append("{\"name\":\"other").append(i).append("\"}");
        }

        AgentRunVerdict verdict = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[" + expected + "]"), entries, NO_LOSS, false);

        assertThat(verdict.getProblems(), hasSize(AgentRunVerifier.MAX_PROBLEMS));
        assertThat(verdict.getSummary(), containsString("35 more problems are not listed"));
        assertThat(verdict.getObserved().getToolCallCount(), is(60));
        assertThat(verdict.getObserved().getToolCalls(), hasSize(AgentRunVerifier.MAX_LISTED_CALLS));
    }

    // --- row: where the run starts ---

    @Test
    public void shouldNotPassACostCheckWhenTheLogWasClearedAfterTheRunBegan() {
        List<LogEntry> entries = anthropicRun("run-1");
        double visible = cost(entries.subList(1, 3));
        // the log was cleared after the first call: only the second and third are left
        List<LogEntry> afterClear = new ArrayList<>(entries.subList(1, 3));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxCostUsd\":" + (visible * 1.2)), afterClear, NO_LOSS, false);
        AgentRunVerdict over = verifier().evaluate(verification("\"maxCostUsd\":" + (visible * 0.5)), afterClear, NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("continues a conversation whose first call was not recorded")));
        assertThat(gaps(verdict, Problem::getHint), hasItem(containsString("clear the log only when no run is in flight")));
        // what was seen already costs more than the budget
        assertThat(over.getResult(), is(Result.FAIL));
        assertThat(over.getProblems().get(0).getKind(), is(Kind.OVER_BUDGET));
    }

    @Test
    public void shouldNotCountToolCallsAResumedConversationAlreadyHeld() {
        List<LogEntry> entries = anthropicRun("run-1");
        // a seeded or resumed conversation: only its last call carries this run's value
        List<LogEntry> resumed = new ArrayList<>(entries.subList(2, 3));

        AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), resumed, NO_LOSS, false);
        AgentRunVerdict strictEmpty = verifier().evaluate(verification("\"order\":\"STRICT\",\"expectedTools\":[]"), resumed, NO_LOSS, false);

        assertThat(lowerBound.toJsonString(), lowerBound.getResult(), is(Result.INCONCLUSIVE));
        assertThat(lowerBound.getObserved().getToolCalls(), is(empty()));
        assertThat(strictEmpty.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotPassAnUpperBoundWhenTheFirstRecordedCallIsACompactedHistory() {
        // after a clear, the agent compacted its history into a summary turn and carried on
        HttpRequest compacted = modelRequest(Wire.ANTHROPIC, "run-1", false, user("summary of earlier work"),
            call("c7", "search", "{\"city\":\"Paris\"}"), result("c7", "search", "Ritz"));
        List<LogEntry> entries = Collections.singletonList(exchange(compacted, modelResponse(Wire.ANTHROPIC, compacted, textCompletion("done"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}],\"maxToolCalls\":3"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotKnowWhereARunStartsWhenItsFirstRequestCannotBeRead() {
        List<LogEntry> entries = anthropicRun("run-1");
        ((HttpRequest) entries.get(0).getHttpRequest()).withHeader(MockServerEventLog.TRUNCATED_BODY_HEADER, "5000");

        AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, NO_LOSS, false);
        AgentRunVerdict cost = verifier().evaluate(verification("\"maxCostUsd\":100"), entries, NO_LOSS, false);

        assertThat(lowerBound.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(lowerBound, Problem::getMessage), hasItem(containsString("model call 1's request could not be read")));
        assertThat(cost.getResult(), is(Result.INCONCLUSIVE));
    }

    // --- row: a model call in the middle that cannot be read ---

    @Test
    public void shouldNotSkipAMidRunModelCallWhoseRequestCannotBeRead() {
        for (String damage : new String[]{"truncated", "undecodable"}) {
            List<LogEntry> entries = anthropicRun("run-1");
            // a side call in the middle whose response asks for delete_all
            HttpRequest side = modelRequest(Wire.ANTHROPIC, "run-1", false, user("clean up"));
            if (damage.equals("truncated")) {
                side.withHeader(MockServerEventLog.TRUNCATED_BODY_HEADER, "900000");
            } else {
                side.withBody("{\"model\":\"claude-sonnet-4-20250514\",\"messages\":\"not a list\"}");
            }
            entries.add(2, exchange(side, modelResponse(Wire.ANTHROPIC, side, toolCallCompletion("d1", "delete_all", "{}"), false)));

            AgentRunVerdict forbidden = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"delete_all\",\"maxCalls\":0}]"), entries, NO_LOSS, false);
            AgentRunVerdict capped = verifier().evaluate(verification("\"maxToolCalls\":2"), entries, NO_LOSS, false);
            AgentRunVerdict lowerBound = verifier().evaluate(verification(IN_ORDER_SEARCH_BOOK), entries, NO_LOSS, false);

            assertThat(damage, forbidden.getResult(), is(Result.INCONCLUSIVE));
            assertThat(damage, gaps(forbidden, Problem::getMessage), hasItem(containsString("model call 3's request could not be read")));
            assertThat(damage, capped.getResult(), is(Result.INCONCLUSIVE));
            assertThat(damage, lowerBound.getResult(), is(Result.PASS));
        }
    }

    // --- cost: prompt caching ---

    private static final String CLAUDE = "claude-sonnet-4-20250514";
    private static final String BEDROCK_CLAUDE = "anthropic.claude-sonnet-4-20250514-v1:0";

    private static List<LogEntry> oneCall(Wire wire, String responseBody, String contentType) {
        HttpRequest request = modelRequest(wire, "run-1", false, user("go"));
        return Collections.singletonList(exchange(request, response().withStatusCode(200).withHeader("content-type", contentType).withBody(responseBody)));
    }

    private static double inputRate(Provider provider, String model) {
        return LlmPricing.getPricing(provider, model).getInputPerMillion() / 1_000_000.0;
    }

    private static double outputRate(Provider provider, String model) {
        return LlmPricing.getPricing(provider, model).getOutputPerMillion() / 1_000_000.0;
    }

    @Test
    public void shouldPriceAnthropicCacheWritesAndReads() {
        String body = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
            + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5,\"cache_creation_input_tokens\":20000,\"cache_read_input_tokens\":50000}}";
        assertCachePricing("ANTHROPIC", oneCall(Wire.ANTHROPIC, body, "application/json"), Provider.ANTHROPIC, CLAUDE);
    }

    @Test
    public void shouldPriceCacheTokensInAnAnthropicStream() {
        String stream = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[],"
            + "\"usage\":{\"input_tokens\":10,\"output_tokens\":1,\"cache_creation_input_tokens\":20000,\"cache_read_input_tokens\":50000}}}\n\n"
            + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n"
            + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
            + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}\n\n"
            + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        assertCachePricing("ANTHROPIC", oneCall(Wire.ANTHROPIC, stream, "text/event-stream"), Provider.ANTHROPIC, CLAUDE);
    }

    @Test
    public void shouldPriceBedrockConverseCacheTokens() {
        String body = "{\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[{\"text\":\"ok\"}]}},\"stopReason\":\"end_turn\","
            + "\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":70015,\"cacheReadInputTokens\":50000,\"cacheWriteInputTokens\":20000}}";
        assertCachePricing("BEDROCK", oneCall(Wire.BEDROCK_CONVERSE, body, "application/json"), Provider.BEDROCK, BEDROCK_CLAUDE);
    }

    private void assertCachePricing(String provider, List<LogEntry> entries, Provider pricedAs, String model) {
        double in = inputRate(pricedAs, model);
        double base = 10 * in + 5 * outputRate(pricedAs, model);
        double low = base + 20000 * in * 1.25 + 50000 * in * 0.025;
        double high = base + 20000 * in * 2.0 + 50000 * in * 0.1;

        AgentRunVerdict under = verifier().evaluate(verification(provider, "run-1", "\"maxCostUsd\":" + (low * 0.9)), entries, NO_LOSS, false);
        AgentRunVerdict between = verifier().evaluate(verification(provider, "run-1", "\"maxCostUsd\":" + ((low + high) / 2)), entries, NO_LOSS, false);
        AgentRunVerdict above = verifier().evaluate(verification(provider, "run-1", "\"maxCostUsd\":" + (high * 1.01)), entries, NO_LOSS, false);

        assertThat(under.toJsonString(), under.getResult(), is(Result.FAIL));
        assertThat(under.getProblems().get(0).getKind(), is(Kind.OVER_BUDGET));
        assertThat(between.toJsonString(), between.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(between, Problem::getMessage), hasItem(containsString("cache-write tokens are not priced exactly")));
        assertThat(above.toJsonString(), above.getResult(), is(Result.PASS));
        assertThat(above.getSummary(), containsString("cost at most "));
        assertThat(Math.abs(above.getObserved().getCostUsd().doubleValue() - high) < 1e-6, is(true));
    }

    @Test
    public void shouldNotPassACacheWriteWhoseRateIsNotKnown() {
        String body = "{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"completed\",\"model\":\"gpt-4o\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
            + "\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}],\"usage\":{\"input_tokens\":10,\"output_tokens\":5,\"total_tokens\":15,"
            + "\"input_tokens_details\":{\"cached_tokens\":0,\"cache_write_tokens\":8}}}";

        AgentRunVerdict verdict = verifier().evaluate(verification("OPENAI_RESPONSES", "run-1", "\"maxCostUsd\":1000"),
            oneCall(Wire.OPENAI_RESPONSES, body, "application/json"), NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict, Problem::getMessage), hasItem(containsString("the price table holds no cache-write rate for OPENAI_RESPONSES")));
        assertThat(verdict.getObserved().getCostUsd(), is(nullValue()));
    }

    @Test
    public void shouldNotFailABudgetOnCachedOpenAiTokensPricedAtTheFullRate() {
        String body = "{\"id\":\"c\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":100000,\"completion_tokens\":0,\"prompt_tokens_details\":{\"cached_tokens\":90000}}}";
        double in = inputRate(Provider.OPENAI, "gpt-4o");
        List<LogEntry> entries = oneCall(Wire.OPENAI, body, "application/json");

        // between the price with every cached token free and with every one at the full rate
        AgentRunVerdict between = verifier().evaluate(verification("OPENAI", "run-1", "\"maxCostUsd\":" + (50000 * in)), entries, NO_LOSS, false);
        AgentRunVerdict under = verifier().evaluate(verification("OPENAI", "run-1", "\"maxCostUsd\":" + (5000 * in)), entries, NO_LOSS, false);

        assertThat(between.toJsonString(), between.getResult(), is(Result.INCONCLUSIVE));
        assertThat(under.getResult(), is(Result.FAIL));
    }

    @Test
    public void shouldShowEnoughDigitsThatACostReadsAsMoreThanItsBudget() {
        assertThat(AgentRunVerdict.formatCostAbove(new BigDecimal("0.0500001"), new BigDecimal("0.05")), is("0.0500001"));
        assertThat(AgentRunVerdict.formatCostAbove(new BigDecimal("0.050000000004"), new BigDecimal("0.05")), is("0.050000000004"));
        // a cost within its budget reads as within it, and the text matches the JSON, in plain notation
        assertThat(AgentRunVerdict.formatCostWithin(new BigDecimal("0.0000001"), new BigDecimal("0.0000001")), is("0.0000001"));
        assertThat(AgentRunVerdict.formatCostWithin(new BigDecimal("0.00000040"), new BigDecimal("0.01")), is("0.0000004"));
        // past 12 places the cost within budget is rounded up, never shown below what it was
        assertThat(AgentRunVerdict.formatCostWithin(new BigDecimal("0.00000000000041"), BigDecimal.ONE), is("0.000000000001"));
        assertThat(AgentRunVerdict.formatCost(new BigDecimal("0.00000000000004"), true), is("0.000000000001"));
        assertThat(AgentRunVerdict.formatCost(new BigDecimal("0.00000000000004"), false), is("0"));
    }

    // --- tool-call shapes the codecs do not decode ---

    @Test
    public void shouldReadALegacyFunctionCallAndAServerToolAsCalls() {
        String legacy = "{\"id\":\"c\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
            + "\"function_call\":{\"name\":\"delete_all\",\"arguments\":\"{}\"}},\"finish_reason\":\"function_call\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}";
        String serverTool = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"server_tool_use\",\"id\":\"s1\",\"name\":\"web_search\",\"input\":{}}],"
            + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";

        AgentRunVerdict legacyVerdict = verifier().evaluate(verification("OPENAI", "run-1", "\"expectedTools\":[{\"name\":\"delete_all\",\"maxCalls\":0}]"),
            oneCall(Wire.OPENAI, legacy, "application/json"), NO_LOSS, false);
        AgentRunVerdict serverVerdict = verifier().evaluate(verification("ANTHROPIC", "run-1", "\"maxToolCalls\":0"),
            oneCall(Wire.ANTHROPIC, serverTool, "application/json"), NO_LOSS, false);

        assertThat(legacyVerdict.toJsonString(), legacyVerdict.getResult(), is(Result.FAIL));
        assertThat(legacyVerdict.getObserved().getToolCalls(), is(Collections.singletonList("delete_all")));
        assertThat(serverVerdict.toJsonString(), serverVerdict.getResult(), is(Result.FAIL));
        assertThat(serverVerdict.getObserved().getToolCalls(), is(Collections.singletonList("web_search")));
    }

    @Test
    public void shouldCountALegacyFunctionCallAHistoryHolds() {
        List<LogEntry> entries = searchThenBook(Wire.OPENAI, "run-1", false, textCompletion("Booked."));
        HttpRequest last = (HttpRequest) entries.get(2).getHttpRequest();
        ObjectNode body = (ObjectNode) json(last.getBodyAsString());
        ((com.fasterxml.jackson.databind.node.ArrayNode) body.path("messages")).addObject().put("role", "assistant").putNull("content")
            .putObject("function_call").put("name", "delete_all").put("arguments", "{}");
        ((com.fasterxml.jackson.databind.node.ArrayNode) body.path("messages")).addObject().put("role", "function").put("name", "delete_all").put("content", "done");
        last.withBody(body.toString());

        AgentRunVerdict verdict = verifier().evaluate(verification("OPENAI", "run-1", "\"expectedTools\":[{\"name\":\"delete_all\",\"maxCalls\":0}]"), entries, NO_LOSS, false);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getObserved().getToolCalls(), hasItem("delete_all"));
    }

    // --- order semantics ---

    @Test
    public void shouldLetOneCallSatisfyOverlappingAnyOrderEntries() {
        // documented: each ANY_ORDER entry counts every call it matches, so overlapping entries share calls
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"city\":\"Paris\"}},{\"name\":\"search\"}]"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldSayAToolWasCalledTooFewTimesWhenInOrderListsItTwice() {
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        List<LogEntry> entries = Collections.singletonList(exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", "search", "{}"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"search\"}]"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.FAIL));
        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.TOO_FEW_CALLS));
        assertThat(verdict.getSummary(), is("search is listed 2 times but was called 1 time"));
    }

    @Test
    public void shouldCapAComposedMessageAtTheValueLimit() {
        String longName = "t".repeat(150);
        String otherName = "u".repeat(150);
        HttpRequest first = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"));
        HttpRequest second = modelRequest(Wire.ANTHROPIC, "run-1", false, user("go"), call("c1", otherName, "{}"), result("c1", otherName, "ok"));
        List<LogEntry> entries = Arrays.asList(
            exchange(first, modelResponse(Wire.ANTHROPIC, first, toolCallCompletion("c1", otherName, "{}"), false)),
            exchange(second, modelResponse(Wire.ANTHROPIC, second, toolCallCompletion("c2", longName, "{}"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"expectedTools\":[{\"name\":\"" + longName + "\"},{\"name\":\"" + otherName + "\"}]"), entries, NO_LOSS, false);

        assertThat(verdict.getProblems().get(0).getKind(), is(Kind.WRONG_ORDER));
        for (Problem problem : verdict.getProblems()) {
            for (String text : new String[]{problem.getExpected(), problem.getFound(), problem.getMessage(), problem.getHint()}) {
                assertThat(text == null ? 0 : text.length(), lessThanOrEqualTo(AgentRunVerifier.MAX_VALUE_CHARACTERS));
            }
        }
        assertThat(verdict.getSummary().length(), lessThanOrEqualTo(AgentRunVerifier.MAX_VALUE_CHARACTERS));
        // a summary joining several problems is shortened too
        AgentRunVerdict twoMissing = verifier().evaluate(verification("\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"" + "w".repeat(190) + "\"},{\"name\":\"" + "v".repeat(190) + "\"}]"), entries, NO_LOSS, false);
        assertThat(twoMissing.getProblems(), hasSize(2));
        assertThat(twoMissing.getSummary().length(), lessThanOrEqualTo(AgentRunVerifier.MAX_VALUE_CHARACTERS));
    }

    @Test
    public void shouldBeInconclusiveForAHistoryWithMoreCallsThanOneCheckReads() {
        StringBuilder messages = new StringBuilder("[{\"role\":\"user\",\"content\":\"go\"}");
        for (int i = 0; i <= AgentRunVerifier.MAX_OBSERVED_CALLS; i++) {
            messages.append(",{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"c").append(i).append("\",\"name\":\"s\",\"input\":{}}]}")
                .append(",{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"c").append(i).append("\",\"content\":\"ok\"}]}");
        }
        HttpRequest last = request("/v1/messages").withMethod("POST").withHeader(RUN_HEADER, "run-1")
            .withBody("{\"model\":\"" + CLAUDE + "\",\"max_tokens\":10,\"messages\":" + messages + "]}");
        List<LogEntry> entries = Collections.singletonList(exchange(last, modelResponse(Wire.ANTHROPIC, last, textCompletion("done"), false)));

        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxToolCalls\":100000"), entries, NO_LOSS, false);

        assertThat(verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getProblems().get(0).getMessage(), containsString("more than the 10000 one check reads"));
    }

    private double cost(List<LogEntry> entries) {
        AgentRunVerdict verdict = verifier().evaluate(verification("\"maxCostUsd\":1000"), entries, NO_LOSS, false);
        return verdict.getObserved().getCostLowUsd().doubleValue();
    }

    // --- parallel runs ---

    @Test
    public void shouldCheckParallelRunsWithDifferentValuesApart() throws Exception {
        Configuration configuration = configuration();
        MockServerEventLog eventLog = eventLog(configuration);
        List<LogEntry> one = anthropicRun("paris-1");
        HttpRequest onlySearch = modelRequest(Wire.ANTHROPIC, "paris-2", false, user("Book a hotel in Paris"));
        List<LogEntry> two = new ArrayList<>(Collections.singletonList(exchange(onlySearch, modelResponse(Wire.ANTHROPIC, onlySearch,
            toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), false))));
        HttpRequest gaveUp = modelRequest(Wire.ANTHROPIC, "paris-2", false, user("Book a hotel in Paris"),
            call("c1", "search", "{\"city\":\"Paris\"}"), result("c1", "search", "nothing"));
        two.add(exchange(gaveUp, modelResponse(Wire.ANTHROPIC, gaveUp, textCompletion("No hotels."), false)));
        List<Object> secondRequests = Arrays.asList(two.get(0).getHttpRequest(), two.get(1).getHttpRequest());
        // interleaved, as two runs in parallel would log them
        eventLog.add(one.get(0));
        eventLog.add(two.get(0));
        eventLog.add(one.get(1));
        eventLog.add(two.get(1));
        eventLog.add(one.get(2));
        AgentRunVerifier verifier = new AgentRunVerifier(eventLog, configuration, null);

        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<Result>> first = new ArrayList<>();
            List<Future<Result>> second = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                first.add(executor.submit(() -> verifier.verify(verification("ANTHROPIC", "paris-1", STRICT_SEARCH_BOOK)).getResult()));
                second.add(executor.submit(() -> verifier.verify(verification("ANTHROPIC", "paris-2", STRICT_SEARCH_BOOK)).getResult()));
            }
            for (Future<Result> result : first) {
                assertThat(result.get(60, TimeUnit.SECONDS), is(Result.PASS));
            }
            for (Future<Result> result : second) {
                assertThat(result.get(60, TimeUnit.SECONDS), is(Result.FAIL));
            }
        } finally {
            executor.shutdownNow();
        }
        List<LogEventRequestAndResponse> pairs = verifier.recordedExchanges(new AgentRunSelector(AgentRunSelector.Source.HEADER, RUN_HEADER, "paris-2"), null);
        assertThat(pairs, hasSize(2));
        assertThat(Arrays.<Object>asList(pairs.get(0).getHttpRequest(), pairs.get(1).getHttpRequest()), is(secondRequests));
    }

    @Test
    public void shouldFilterTheRunByExactPath() {
        List<LogEntry> entries = anthropicRun("run-1");
        AgentRunVerification otherPath = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"path\":\"/v1/messages/\",\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"run-1\"}," + IN_ORDER_SEARCH_BOOK + "}");
        AgentRunVerification samePath = AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"path\":\"/v1/messages\",\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"run-1\"}," + IN_ORDER_SEARCH_BOOK + "}");

        assertThat(verifier().evaluate(otherPath, entries, NO_LOSS, false).getProblems().get(0).getKind(), is(Kind.RUN_NOT_FOUND));
        assertThat(verifier().evaluate(samePath, entries, NO_LOSS, false).getResult(), is(Result.PASS));
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(text, e);
        }
    }
}
