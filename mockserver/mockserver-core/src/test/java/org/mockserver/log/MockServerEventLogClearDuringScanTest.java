package org.mockserver.log;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static java.util.Collections.nCopies;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;

/**
 * A reset or clear that runs while a query (such as the recorded-expectations write) is still scanning its snapshot
 * must not empty the entries that scan holds; they are emptied once it finishes.
 */
public class MockServerEventLogClearDuringScanTest {

    private static final int ENTRIES = 20;

    private MockServerEventLog eventLog;

    @Before
    public void createEventLog() {
        // below INFO, so clear() removes entries rather than marking them deleted
        Configuration configuration = configuration().logLevel(Level.WARN);
        eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerEventLogClearDuringScanTest.class), mock(Scheduler.class), true);
        for (int i = 0; i < ENTRIES; i++) {
            eventLog.add(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request("/exchange-" + i)));
        }
    }

    @After
    public void stopEventLog() {
        eventLog.stop();
    }

    @Test
    public void shouldNotEmptyEntriesAResetRemovesWhileAQueryIsStillScanningThem() throws Exception {
        shouldNotEmptyEntriesRemovedWhileAQueryIsStillScanningThem(MockServerEventLog::reset);
    }

    @Test
    public void shouldNotEmptyEntriesAClearRemovesWhileAQueryIsStillScanningThem() throws Exception {
        shouldNotEmptyEntriesRemovedWhileAQueryIsStillScanningThem(log -> log.clear(null));
    }

    @Test
    public void shouldNotEmptyEntriesAResetRemovesAfterAClearWhileAQueryIsStillScanningThem() throws Exception {
        shouldNotEmptyEntriesRemovedWhileAQueryIsStillScanningThem(log -> {
            log.clear(request("/exchange-0"));
            log.reset();
        });
    }

    @Test
    public void shouldNotEmptyEntriesASecondClearRemovesWhileAQueryIsStillScanningThem() throws Exception {
        shouldNotEmptyEntriesRemovedWhileAQueryIsStillScanningThem(log -> {
            log.clear(request("/exchange-0"));
            log.clear(request("/exchange-1"));
            log.clear(null);
        });
    }

    @Test
    public void shouldStillEmptyEntriesAResetRemoves() throws Exception {
        List<LogEntry> retained = retainedEntries();

        eventLog.reset();

        awaitEmptied(retained);
    }

    private void shouldNotEmptyEntriesRemovedWhileAQueryIsStillScanningThem(Consumer<MockServerEventLog> removeEntries) throws Exception {
        // given - a scan holds its snapshot of every entry
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        CountDownLatch scanRead = new CountDownLatch(1);
        AtomicReference<List<LogEntry>> scanned = new AtomicReference<>();
        AtomicReference<List<LogEntry.LogMessageType>> typesScanned = new AtomicReference<>();
        eventLog.querySnapshot(false, snapshot -> {
            scanned.set(snapshot);
            scanStarted.countDown();
            try {
                releaseScan.await(30, SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            typesScanned.set(types(snapshot));
            scanRead.countDown();
        });
        try {
            assertThat(scanStarted.await(30, SECONDS), is(true));

            // when - the entries are removed while the scan still holds them, and the scan then reads them
            removeEntries.accept(eventLog);
            releaseScan.countDown();
            assertThat(scanRead.await(30, SECONDS), is(true));

            // then - every entry was intact when the scan read it, and is emptied once the scan has finished
            assertThat(typesScanned.get(), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
            awaitEmptied(scanned.get());
        } finally {
            releaseScan.countDown();
        }
    }

    private List<LogEntry> retainedEntries() throws InterruptedException {
        CountDownLatch scanned = new CountDownLatch(1);
        List<LogEntry> retained = new ArrayList<>();
        eventLog.querySnapshot(false, snapshot -> {
            retained.addAll(snapshot);
            scanned.countDown();
        });
        assertThat(scanned.await(30, SECONDS), is(true));
        assertThat(types(retained), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        return retained;
    }

    private static List<LogEntry.LogMessageType> types(List<LogEntry> entries) {
        return entries.stream().map(LogEntry::getType).collect(Collectors.toList());
    }

    private static void awaitEmptied(List<LogEntry> entries) {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        while (!types(entries).equals(nCopies(ENTRIES, null))) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("entries the scan held were never emptied: " + types(entries));
            }
            Thread.onSpinWait();
        }
    }
}
