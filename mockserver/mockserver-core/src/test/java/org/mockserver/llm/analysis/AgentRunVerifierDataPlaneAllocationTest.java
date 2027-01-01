package org.mockserver.llm.analysis;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;

/**
 * A run check reads the log only when it is asked for: logging an exchange costs the same bytes whether or not a
 * verifier exists and has run, because nothing on the write path knows about it.
 */
public class AgentRunVerifierDataPlaneAllocationTest {

    private static final int OPERATIONS = 50_000;
    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 5;

    private final Configuration configuration = configuration().maxLogEntries(1_000);
    private final MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunVerifierDataPlaneAllocationTest.class), mock(Scheduler.class), false);
    private final HttpRequest loggedRequest = request("/v1/messages").withMethod("POST").withHeader(AgentRunFixtures.RUN_HEADER, "run-1").withBody("{\"model\":\"claude-sonnet-4-20250514\",\"messages\":[]}");
    private final HttpResponse loggedResponse = response("{\"type\":\"message\",\"content\":[]}");

    @After
    public void stopEventLog() {
        eventLog.stop();
    }

    @Test
    public void shouldAddNoBytesToLoggingAnExchangeOnceAVerifierHasRun() {
        assumeC1Only("bytes per logged exchange before and after a verifier ran");
        logExchanges(OPERATIONS);
        long withoutVerifier = perOperation();

        AgentRunVerifier verifier = new AgentRunVerifier(eventLog, configuration, new MockServerLogger(configuration, AgentRunVerifierDataPlaneAllocationTest.class));
        AgentRunVerdict verdict = verifier.verify(AgentRunVerification.fromJson("{\"provider\":\"ANTHROPIC\",\"run\":{\"source\":\"header\",\"name\":\"" + AgentRunFixtures.RUN_HEADER + "\",\"value\":\"run-1\"},\"maxToolCalls\":10}"));
        logExchanges(OPERATIONS);
        long withVerifier = perOperation();

        assertThat("the verifier read the log it was given", verdict.getObserved().getModelCalls() > 0, is(true));
        assertThat("bytes per logged exchange after a verifier ran (" + withVerifier + ") beyond before (" + withoutVerifier + ")", Math.max(0, withVerifier - withoutVerifier), lessThan(16L));
    }

    private long perOperation() {
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            logExchanges(OPERATIONS);
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }

    private void logExchanges(int count) {
        for (int i = 0; i < count; i++) {
            eventLog.add(new LogEntry()
                .setType(EXPECTATION_RESPONSE)
                .setCorrelationId("c")
                .setHttpRequest(loggedRequest)
                .setHttpResponse(loggedResponse)
                .setMessageFormat("returning response:{}for request:{}"));
        }
    }
}
