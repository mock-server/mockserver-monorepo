package org.mockserver.log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.Format;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.RetrieveType;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.log.model.LogEntryMessages.FORWARD_FAILURE_MESSAGE_FORMAT;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A retrieve or explain that formats the log entries a query returned must not lose them to a reset made while it
 * formats: the entries stay intact until it has finished. Each reset runs from inside the formatting, once the
 * query's own scan has finished, so only the reader's own read can keep the entries.
 */
public class HttpStateResetWhileFormattingTest {

    private static final long EPOCH = 1_700_000_000_123L;
    private static final int ENTRIES = 5;

    private HttpState httpState;
    private ScheduledExecutorService schedulerExecutor;
    private final AtomicBoolean armed = new AtomicBoolean();
    private final AtomicBoolean resetWhileFormatting = new AtomicBoolean();

    @Before
    public void setUp() {
        Configuration configuration = configuration().logLevel(Level.WARN);
        Scheduler scheduler = mock(Scheduler.class);
        schedulerExecutor = Executors.newScheduledThreadPool(2);
        when(scheduler.getExecutorService()).thenReturn(schedulerExecutor);
        httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler);
    }

    @After
    public void tearDown() {
        if (httpState != null) {
            httpState.stop();
        }
        schedulerExecutor.shutdownNow();
    }

    @Test
    public void shouldKeepEveryEntryInTheLogEntriesRetrieveWhenTheLogIsResetWhileFormatting() {
        shouldKeepEveryEntryInTheLogsRetrieveWhenTheLogIsResetWhileFormatting(Format.LOG_ENTRIES);
    }

    @Test
    public void shouldKeepEveryEntryInTheTextLogsRetrieveWhenTheLogIsResetWhileFormatting() {
        shouldKeepEveryEntryInTheLogsRetrieveWhenTheLogIsResetWhileFormatting(Format.JSON);
    }

    private void shouldKeepEveryEntryInTheLogsRetrieveWhenTheLogIsResetWhileFormatting(Format format) {
        // given - the first entry formatted resets the log
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setEpochTime(EPOCH).setMessageFormat("value:{}").setArguments(new ResetsTheLogWhenRead()));
        for (int i = 0; i < ENTRIES; i++) {
            httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setEpochTime(EPOCH).setHttpRequest(request("/exchange-" + i)).setMessageFormat("received request:{}").setArguments(request("/exchange-" + i)));
        }
        armed.set(true);

        // when
        HttpResponse response = httpState.retrieve(request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", RetrieveType.LOGS.name())
            .withQueryStringParameter("format", format.name()));

        // then
        assertThat(resetWhileFormatting.get(), is(true));
        assertThat(response.getStatusCode(), is(200));
        for (int i = 0; i < ENTRIES; i++) {
            assertThat(response.getBodyAsString(), containsString("/exchange-" + i));
        }
    }

    @Test
    public void shouldExplainFromTheRecordedRequestWhenTheLogIsResetWhileExplaining() {
        // given - explaining the forward failure resets the log before the request's arrival time is read
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setCorrelationId("explained").setEpochTime(EPOCH).setHttpRequest(request("/explained")).setMessageFormat("received request:{}").setArguments(request("/explained")));
        httpState.log(forwardFailure("explained"));
        armed.set(true);

        // when
        HttpResponse response = httpState.explain(request("/mockserver/explain").withQueryStringParameter("correlationId", "explained"));

        // then - no expectation changed after the request arrived
        assertThat(resetWhileFormatting.get(), is(true));
        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getBodyAsString(), containsString("\"expectationsChangedSince\" : false"));
    }

    @Test
    public void shouldDescribeEveryForwardFailureWhenTheLogIsResetWhileDescribingThem() throws Exception {
        // given - describing the newest failure resets the log before the older one is described
        httpState.log(forwardFailure("older"));
        httpState.log(forwardFailure("newer"));
        armed.set(true);

        // when
        HttpResponse response = httpState.explainForwardFailures(null, 10);

        // then
        assertThat(resetWhileFormatting.get(), is(true));
        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getBodyAsString(), containsString("\"correlationId\" : \"older\""));
        assertThat(response.getBodyAsString(), containsString("\"path\" : \"/older\""));
    }

    private LogEntry forwardFailure(String correlationId) {
        HttpResponse badGateway = response().withStatusCode(502);
        return new LogEntry()
            .setType(NO_MATCH_RESPONSE)
            .setCorrelationId(correlationId)
            .setEpochTime(EPOCH)
            .setHttpRequest(request("/" + correlationId))
            .setHttpResponse(badGateway)
            .setMessageFormat(FORWARD_FAILURE_MESSAGE_FORMAT)
            .setArguments(request("/" + correlationId), new ResetsTheLogWhenRead(), badGateway);
    }

    private void resetOnceWhileFormatting() {
        if (armed.compareAndSet(true, false)) {
            MockServerEventLog log = httpState.getMockServerLog();
            log.reset();
            // the query's own scan no longer holds the entries, so without the reader's read they are emptied now
            long deadline = System.nanoTime() + SECONDS.toNanos(30);
            while (!log.queryScansIdle()) {
                if (System.nanoTime() >= deadline) {
                    throw new AssertionError("query scans never finished");
                }
                Thread.onSpinWait();
            }
            resetWhileFormatting.set(true);
        }
    }

    /**
     * A log message argument that resets the log the first time it is formatted.
     */
    public final class ResetsTheLogWhenRead {

        public String getValue() {
            resetOnceWhileFormatting();
            return "value";
        }

        @Override
        public String toString() {
            resetOnceWhileFormatting();
            return "value";
        }
    }
}
