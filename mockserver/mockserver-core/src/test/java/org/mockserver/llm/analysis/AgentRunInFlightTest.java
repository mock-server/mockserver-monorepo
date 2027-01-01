package org.mockserver.llm.analysis;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.DeferredLogArgument;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.time.EpochService;

import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.call;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelRequest;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelResponse;
import static org.mockserver.llm.analysis.AgentRunFixtures.result;
import static org.mockserver.llm.analysis.AgentRunFixtures.toolCallCompletion;
import static org.mockserver.llm.analysis.AgentRunFixtures.user;
import static org.mockserver.model.HttpResponse.response;

/**
 * A call of the run whose request the log holds and whose reply it does not yet: a check waits for the reply, reads
 * it if it lands, and is never a pass while it is missing.
 */
public class AgentRunInFlightTest {

    private static final String AT_MOST_ONE_TOOL_CALL = "{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"header\",\"name\":\"x-eval-run\",\"value\":\"run-1\"},"
        + "\"expectedTools\":[{\"name\":\"search\"}],\"maxToolCalls\":1}";

    private final Configuration configuration = configuration();
    private MockServerEventLog eventLog;

    @After
    public void stop() {
        if (eventLog != null) {
            eventLog.stop();
        }
    }

    /** A verifier that runs {@code duringWait} at its first pause, and counts its pauses. */
    private static final class Waiting extends AgentRunVerifier {
        final AtomicInteger pauses = new AtomicInteger();
        private final Runnable duringWait;

        Waiting(MockServerEventLog eventLog, Configuration configuration, Runnable duringWait) {
            super(eventLog, configuration, null);
            this.duringWait = duringWait;
        }

        @Override
        protected void pause(long millis) throws InterruptedException {
            if (pauses.getAndIncrement() == 0 && duringWait != null) {
                duringWait.run();
            }
            super.pause(millis);
        }
    }

    private MockServerEventLog log() {
        eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunInFlightTest.class), mock(Scheduler.class), false);
        return eventLog;
    }

    private static LogEntry arrival(HttpRequest request, String correlationId) {
        return new LogEntry().setType(LogEntry.LogMessageType.RECEIVED_REQUEST).setCorrelationId(correlationId)
            .setHttpRequest(request).setMessageFormat("received request:{}").setArguments(request);
    }

    private static LogEntry mocked(HttpRequest request, HttpResponse response, String correlationId) {
        return new LogEntry().setType(LogEntry.LogMessageType.EXPECTATION_RESPONSE).setCorrelationId(correlationId)
            .setHttpRequest(request).setHttpResponse(response).setMessageFormat("returning response:{}for request:{}");
    }

    private static LogEntry forwarded(HttpRequest request, HttpResponse response, String correlationId) {
        return new LogEntry().setType(LogEntry.LogMessageType.FORWARDED_REQUEST).setCorrelationId(correlationId)
            .setHttpRequest(request).setHttpResponse(response)
            .setMessageFormat("returning response:{}for forwarded request\n\n in json:{}\n\n in curl:{}")
            .setArguments(response, request, DeferredLogArgument.curl(null, request, InetSocketAddress.createUnresolved("api.anthropic.com", 443)));
    }

    private static HttpRequest first(boolean stream) {
        return modelRequest(Wire.ANTHROPIC, "run-1", stream, user("Book a hotel in Paris"));
    }

    private static HttpRequest second(boolean stream) {
        return modelRequest(Wire.ANTHROPIC, "run-1", stream, user("Book a hotel in Paris"),
            call("c1", "search", "{\"city\":\"Paris\"}"), result("c1", "search", "Ritz"));
    }

    // the run's first call answered, and its second call logged on arrival; returns the second call's correlation id
    private String firstAnsweredSecondArrived(MockServerEventLog log, boolean stream) {
        String firstId = UUID.randomUUID().toString();
        log.add(arrival(first(stream), firstId));
        log.add(mocked(first(stream), modelResponse(Wire.ANTHROPIC, first(stream), toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), false), firstId));
        String secondId = UUID.randomUUID().toString();
        log.add(arrival(second(stream), secondId));
        return secondId;
    }

    private static HttpResponse bookReply(boolean stream) {
        return modelResponse(Wire.ANTHROPIC, second(stream), toolCallCompletion("c2", "book", "{\"hotel\":\"Ritz\"}"), stream);
    }

    @Test
    public void shouldReadAReplyLoggedWhileTheCheckWaitsWhateverTheReplyIs() {
        // the reply's entry as each path logs it: mocked or forwarded, whole or streamed
        java.util.Map<String, Function<String, LogEntry>> replies = new java.util.LinkedHashMap<>();
        replies.put("mocked whole", id -> mocked(second(false), bookReply(false), id));
        replies.put("mocked stream", id -> mocked(second(true), bookReply(false).withHeader(RecordingHeaders.STREAMED_WHOLE_FORM, "true"), id));
        replies.put("forwarded whole", id -> forwarded(second(false), bookReply(false), id));
        replies.put("forwarded stream", id -> forwarded(second(true), bookReply(true), id));
        for (java.util.Map.Entry<String, Function<String, LogEntry>> reply : replies.entrySet()) {
            MockServerEventLog log = log();
            boolean stream = reply.getKey().endsWith("stream");
            String secondId = firstAnsweredSecondArrived(log, stream);
            Waiting verifier = new Waiting(log, configuration, () -> log.add(reply.getValue().apply(secondId)));

            AgentRunVerdict verdict = verifier.verify(AgentRunVerification.fromJson(AT_MOST_ONE_TOOL_CALL));

            // without the wait the second call would be missed, and two tool calls would pass as one
            assertThat(reply.getKey() + ": " + verdict.toJsonString(), verdict.getResult(), is(AgentRunVerdict.Result.FAIL));
            assertThat(reply.getKey(), verdict.getObserved().getToolCallCount(), is(2));
            assertThat(reply.getKey(), verifier.pauses.get() >= 1, is(true));
            log.stop();
        }
    }

    @Test
    public void shouldNotPassWhileAModelCallOfTheRunHasNoReply() {
        MockServerEventLog log = log();
        firstAnsweredSecondArrived(log, true);
        Waiting verifier = new Waiting(log, configuration, null);

        long start = System.nanoTime();
        AgentRunVerdict verdict = verifier.verify(AgentRunVerification.fromJson(AT_MOST_ONE_TOOL_CALL));
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(AgentRunVerdict.Result.INCONCLUSIVE));
        assertThat(verdict.toJsonString(), verdict.getSummary(), containsString("had no reply in the log"));
        assertThat(waitedMillis >= AgentRunVerifier.IN_FLIGHT_WAIT_MILLIS, is(true));
    }

    @Test
    public void shouldBeInconclusiveNotRunNotFoundWhileTheRunsOnlyCallHasNoReply() {
        MockServerEventLog log = log();
        log.add(arrival(first(true), UUID.randomUUID().toString()));

        AgentRunVerdict verdict = new Waiting(log, configuration, null).verify(AgentRunVerification.fromJson(AT_MOST_ONE_TOOL_CALL));

        assertThat(verdict.toJsonString(), verdict.getResult(), is(AgentRunVerdict.Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotWaitForAnotherRunsCallOrACallAnsweredWithA404() {
        MockServerEventLog log = log();
        String firstId = UUID.randomUUID().toString();
        log.add(arrival(first(false), firstId));
        log.add(mocked(first(false), modelResponse(Wire.ANTHROPIC, first(false), toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), false), firstId));
        String unmatchedId = UUID.randomUUID().toString();
        log.add(arrival(second(false), unmatchedId));
        log.add(new LogEntry().setType(LogEntry.LogMessageType.NO_MATCH_RESPONSE).setCorrelationId(unmatchedId).setHttpRequest(second(false))
            .setHttpResponse(response().withStatusCode(404)).setMessageFormat("no expectation for:{}returning response:{}"));
        log.add(arrival(modelRequest(Wire.ANTHROPIC, "run-2", true, user("another run")), UUID.randomUUID().toString()));
        Waiting verifier = new Waiting(log, configuration, null);

        AgentRunVerdict verdict = verifier.verify(AgentRunVerification.fromJson(AT_MOST_ONE_TOOL_CALL));

        assertThat(verdict.toJsonString(), verdict.getResult(), is(AgentRunVerdict.Result.PASS));
        assertThat(verifier.pauses.get(), is(0));
    }

    @Test
    public void shouldNotWaitForACallThatArrivedLongAgoYetNotPassOnIt() {
        MockServerEventLog log = log();
        String firstId = UUID.randomUUID().toString();
        log.add(arrival(first(false), firstId));
        log.add(mocked(first(false), modelResponse(Wire.ANTHROPIC, first(false), toolCallCompletion("c1", "search", "{\"city\":\"Paris\"}"), false), firstId));
        // answered, if at all, without a reply entry (an overload 503, a request filter that failed): never about to be logged
        log.add(arrival(second(false), UUID.randomUUID().toString()).setEpochTime(EpochService.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10)));
        Waiting verifier = new Waiting(log, configuration, null);

        AgentRunVerdict verdict = verifier.verify(AgentRunVerification.fromJson(AT_MOST_ONE_TOOL_CALL));

        assertThat(verdict.toJsonString(), verdict.getResult(), is(AgentRunVerdict.Result.INCONCLUSIVE));
        assertThat(verifier.pauses.get(), is(0));
    }
}
