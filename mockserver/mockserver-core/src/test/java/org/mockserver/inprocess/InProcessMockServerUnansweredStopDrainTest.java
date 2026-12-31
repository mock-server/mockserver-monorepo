package org.mockserver.inprocess;

import org.junit.After;
import org.junit.Test;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A request whose handling throws, and whose failure response cannot be written either, gets no response, so
 * close() must not wait stopDrainMillis for it. The log listener is process-wide, so this runs in the sequential phase.
 */
public class InProcessMockServerUnansweredStopDrainTest {

    private static final String FAILING_PATH = "/log-listener-fails";

    private InProcessMockServer mockServer;

    @After
    public void closeAndClearListener() {
        try {
            if (mockServer != null) {
                mockServer.close();
            }
        } finally {
            MockServerLogger.setGlobalLogEventListener(null);
        }
    }

    @Test
    public void shouldNotWaitForARequestWhoseFailureResponseAlsoThrew() {
        // a listener that throws for this request's log entries: processing it throws, and so does logging that failure
        mockServer = new InProcessMockServer(configuration()
            .stopDrainMillis(60_000L)
            .logEventListener(InProcessMockServerUnansweredStopDrainTest::failForThePath));

        IllegalStateException unanswered = assertThrows(IllegalStateException.class, () -> mockServer.handleAsync(request(FAILING_PATH)));
        assertThat(unanswered.getMessage(), is("log listener failed"));

        // when
        long start = System.nanoTime();
        mockServer.close();

        // then - well inside stopDrainMillis, as no response is coming for that request
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(20_000L));
    }

    private static void failForThePath(LogEntry logEntry) {
        if (logEntry.getHttpRequest() instanceof HttpRequest httpRequest
            && httpRequest.getPath() != null
            && FAILING_PATH.equals(httpRequest.getPath().getValue())) {
            throw new IllegalStateException("log listener failed");
        }
    }
}
