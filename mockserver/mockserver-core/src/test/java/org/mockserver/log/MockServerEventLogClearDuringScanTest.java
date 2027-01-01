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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static java.util.Collections.nCopies;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;

/**
 * A reset or clear that runs while a query (such as the recorded-expectations write) is still scanning its snapshot,
 * or while a reader that opened a read still formats what a query gave it, must not empty the entries that scan or
 * reader holds; they are emptied once it finishes, or at the deadline if it never does.
 */
public class MockServerEventLogClearDuringScanTest {

    private static final int ENTRIES = 20;

    private MockServerEventLog eventLog;
    private Configuration configuration;
    private ScheduledExecutorService executor;
    // each deadline the log schedules, run by the test rather than by a clock
    private final List<Runnable> deadlines = new CopyOnWriteArrayList<>();
    private final List<ScheduledFuture<?>> scheduledDeadlines = new CopyOnWriteArrayList<>();

    @Before
    public void createEventLog() {
        // below INFO, so clear() removes entries rather than marking them deleted
        configuration = configuration().logLevel(Level.WARN);
        executor = mock(ScheduledExecutorService.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            deadlines.add(invocation.getArgument(0));
            ScheduledFuture<?> scheduled = mock(ScheduledFuture.class);
            scheduledDeadlines.add(scheduled);
            return scheduled;
        });
        Scheduler scheduler = mock(Scheduler.class);
        when(scheduler.getExecutorService()).thenReturn(executor);
        eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerEventLogClearDuringScanTest.class), scheduler, true);
        addEntries();
    }

    private void addEntries() {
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

    @Test
    public void shouldNotEmptyEntriesAReaderStillFormatsUntilItClosesItsRead() throws Exception {
        // given - a reader opened a read, and a query has handed it the entries and finished
        MockServerEventLog.LogRead read = eventLog.openRead();
        CompletableFuture<List<LogEntry>> retrieved = new CompletableFuture<>();
        eventLog.retrieveMessageLogEntries(null, retrieved::complete);
        List<LogEntry> entries = retrieved.get(30, SECONDS);
        awaitQueryScansIdle();

        // when - the log is reset while the reader still formats them
        eventLog.reset();

        // then - they stay intact, and a read opened after the reset does not keep them
        assertThat(types(entries), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        try (MockServerEventLog.LogRead later = eventLog.openRead()) {
            read.close();
            awaitEmptied(entries);
        }
        verify(scheduledDeadlines.get(0)).cancel(false);
    }

    @Test
    public void shouldNotEmptyAnEntryTheDashboardWalkIsMappingWhenTheLogIsReset() throws Exception {
        // given
        awaitRetainedEntriesIdle();
        AtomicReference<LogEntry.LogMessageType> typeAfterReset = new AtomicReference<>();
        CountDownLatch walked = new CountDownLatch(1);

        // when - the log is reset while the walk maps its first entry
        eventLog.retrieveLogEntriesInReverseForUI(null, entry -> true, entry -> {
            if (typeAfterReset.get() == null) {
                eventLog.reset();
                typeAfterReset.set(entry.getType());
            }
            return entry;
        }, stream -> {
            stream.forEach(entry -> {
            });
            walked.countDown();
        });

        // then
        assertThat(walked.await(30, SECONDS), is(true));
        assertThat(typeAfterReset.get(), is(RECEIVED_REQUEST));
    }

    @Test
    public void shouldNotEmptyTheEntryFoundByIdWhenTheLogIsResetBeforeItIsHandedOver() throws Exception {
        // given
        String id = awaitRetainedEntriesIdle().get(0).id();
        CompletableFuture<LogEntry.LogMessageType> typeAfterReset = new CompletableFuture<>();

        // when - the log is reset after the entry is found
        eventLog.retrieveLogEntryById(id, found -> {
            eventLog.reset();
            typeAfterReset.complete(found.getType());
        });

        // then
        assertThat(typeAfterReset.get(30, SECONDS), is(RECEIVED_REQUEST));
    }

    @Test
    public void shouldEmptyEntriesAStuckReaderHoldsAtTheDeadline() throws Exception {
        // given - a read that is never closed, then a reset, more entries and a second reset
        List<LogEntry> first = awaitRetainedEntriesIdle();
        MockServerEventLog.LogRead stuck = eventLog.openRead();
        eventLog.reset();
        addEntries();
        List<LogEntry> second = awaitRetainedEntriesIdle();
        eventLog.reset();
        assertThat(types(first), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        assertThat(types(second), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        assertThat(deadlines.size(), is(2));

        // when - the first removal's deadline passes
        deadlines.get(0).run();

        // then - both removals are emptied, though the read is still open, and closing it later does nothing
        assertThat(types(first), is(nCopies(ENTRIES, null)));
        assertThat(types(second), is(nCopies(ENTRIES, null)));
        verify(scheduledDeadlines.get(1)).cancel(false);
        stuck.close();
        stuck.close();
    }

    @Test
    public void shouldLeaveEntriesANewerReadStillHoldsWhenAnOlderRemovalsDeadlinePasses() throws Exception {
        // given - a stuck read, a reset, a newer read, more entries and a second reset
        List<LogEntry> first = awaitRetainedEntriesIdle();
        MockServerEventLog.LogRead stuck = eventLog.openRead();
        eventLog.reset();
        MockServerEventLog.LogRead newer = eventLog.openRead();
        addEntries();
        List<LogEntry> second = awaitRetainedEntriesIdle();
        eventLog.reset();

        // when - the first removal's deadline passes
        deadlines.get(0).run();

        // then - only what the stuck read held is emptied; the newer read keeps its entries until it closes
        assertThat(types(first), is(nCopies(ENTRIES, null)));
        assertThat(types(second), is(nCopies(ENTRIES, RECEIVED_REQUEST)));
        newer.close();
        assertThat(types(second), is(nCopies(ENTRIES, null)));
        stuck.close();
    }

    @Test
    public void shouldScheduleTheDeadlineMaxFutureTimeoutAfterTheRemoval() throws Exception {
        // given
        awaitRetainedEntriesIdle();

        // when
        try (MockServerEventLog.LogRead ignored = eventLog.openRead()) {
            eventLog.reset();

            // then
            verify(executor).schedule(any(Runnable.class), eq(configuration.maxFutureTimeoutInMillis()), eq(TimeUnit.MILLISECONDS));
            verify(scheduledDeadlines.get(0), never()).cancel(false);
        }
        assertThat(deadlines.size(), is(1));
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

    // the entries retained now, once the scan that read them has released its own count
    private List<LogEntry> awaitRetainedEntriesIdle() throws InterruptedException {
        List<LogEntry> retained = retainedEntries();
        awaitQueryScansIdle();
        return retained;
    }

    private void awaitQueryScansIdle() {
        long deadline = System.nanoTime() + SECONDS.toNanos(30);
        while (!eventLog.queryScansIdle()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("query scans never finished");
            }
            Thread.onSpinWait();
        }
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
