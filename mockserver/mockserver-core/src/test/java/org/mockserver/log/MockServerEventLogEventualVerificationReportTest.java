package org.mockserver.log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.verify.VerificationSequence;
import org.mockserver.verify.VerificationTimes;
import org.slf4j.event.Level;

import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.verify.Verification.verification;

/**
 * A verification that waits builds its failure report once, when it gives up, however many log events arrive while it
 * waits: each event only re-counts the matching requests. Measured for N and for 10N events.
 */
public class MockServerEventLogEventualVerificationReportTest {

    private static final int N = 20;
    private static final long TIMEOUT_MILLIS = 1500;

    private final Configuration configuration = configuration();
    private Scheduler scheduler;
    private HttpState httpState;
    private MockServerLogger mockServerLogger;
    private MockServerEventLog eventLog;

    @Before
    public void createEventLog() {
        configuration.logLevel(Level.INFO);
        scheduler = new Scheduler(configuration, new MockServerLogger(configuration, MockServerLogger.class));
        httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler);
        mockServerLogger = httpState.getMockServerLogger();
        eventLog = httpState.getMockServerLog();
    }

    @After
    public void stop() {
        httpState.stop();
        scheduler.shutdown();
    }

    @Test
    public void shouldBuildAWaitingVerificationsReportOnceForNAndFor10NEvents() throws Exception {
        assertThat("reports built while " + N + " events arrived", reportsBuiltByAFailingVerifyWhile(N), is(1L));
        eventLog.reset();
        assertThat("reports built while " + (10 * N) + " events arrived", reportsBuiltByAFailingVerifyWhile(10 * N), is(1L));
    }

    @Test
    public void shouldBuildAWaitingVerificationSequencesReportOnceForNAndFor10NEvents() throws Exception {
        assertThat("reports built while " + N + " events arrived", reportsBuiltByAFailingSequenceWhile(N), is(1L));
        eventLog.reset();
        assertThat("reports built while " + (10 * N) + " events arrived", reportsBuiltByAFailingSequenceWhile(10 * N), is(1L));
    }

    private long reportsBuiltByAFailingVerifyWhile(int events) throws Exception {
        long before = eventLog.verificationReportsBuiltForTesting();
        Future<String> result = eventLog.verify(verification()
            .withRequest(request("/awaited"))
            .withTimes(VerificationTimes.atLeast(1))
            .withTimeout(TIMEOUT_MILLIS));
        recordRequests(events);
        String failure = result.get(30, SECONDS);
        // the one report is the whole report, as a verification that did not wait gives
        assertThat(failure, startsWith("Request not found at least once, expected:<"));
        assertThat(failure, containsString("among " + events + " total requests"));
        return eventLog.verificationReportsBuiltForTesting() - before;
    }

    private long reportsBuiltByAFailingSequenceWhile(int events) throws Exception {
        long before = eventLog.verificationReportsBuiltForTesting();
        Future<String> result = eventLog.verify(new VerificationSequence()
            .withRequests(request("/first"), request("/second"))
            .withTimeout(TIMEOUT_MILLIS));
        recordRequests(events);
        assertThat(result.get(30, SECONDS), startsWith("Request sequence not found, expected:<"));
        return eventLog.verificationReportsBuiltForTesting() - before;
    }

    private void recordRequests(int events) {
        for (int i = 0; i < events; i++) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(RECEIVED_REQUEST)
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(request("/other-" + i))
            );
        }
    }
}
