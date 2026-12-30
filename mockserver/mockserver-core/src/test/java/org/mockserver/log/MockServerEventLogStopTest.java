package org.mockserver.log;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static java.util.Collections.nCopies;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;

public class MockServerEventLogStopTest {

    private static final int ENTRIES = 20;

    @Test
    public void shouldNotClearEntriesWhileAQueryIsStillScanningThem() throws Exception {
        // given
        Configuration configuration = configuration().logLevel(Level.WARN);
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerEventLogStopTest.class), mock(Scheduler.class), true);
        for (int i = 0; i < ENTRIES; i++) {
            eventLog.add(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request("/exchange-" + i)));
        }
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        CountDownLatch scanFinished = new CountDownLatch(1);
        AtomicReference<List<LogEntry.LogMessageType>> typesScanned = new AtomicReference<>();
        eventLog.querySnapshot(false, snapshot -> {
            scanStarted.countDown();
            try {
                releaseScan.await(30, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            typesScanned.set(snapshot.stream().map(LogEntry::getType).collect(Collectors.toList()));
            scanFinished.countDown();
        });
        assertThat(scanStarted.await(30, SECONDS), is(true));
        Thread stopping = new Thread(eventLog::stop, "stopping");
        try {
            // when - stop runs while the scan holds the entries, and the scan resumes once stop waits or ends
            stopping.start();
            awaitParkedOrEnded(stopping);
            releaseScan.countDown();
            stopping.join(SECONDS.toMillis(30));
            assertThat(scanFinished.await(30, SECONDS), is(true));

            // then - every entry was still intact when the scan read it
            assertThat(stopping.isAlive(), is(false));
            assertThat(typesScanned.get(), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        } finally {
            releaseScan.countDown();
            stopping.join(SECONDS.toMillis(30));
            eventLog.stop();
        }
    }

    private static void awaitParkedOrEnded(Thread thread) {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING && thread.getState() != Thread.State.TERMINATED) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError(thread.getName() + " never parked or ended, it is " + thread.getState());
            }
            Thread.onSpinWait();
        }
    }
}
