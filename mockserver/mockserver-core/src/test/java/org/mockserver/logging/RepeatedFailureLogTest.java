package org.mockserver.logging;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.log.model.LogEntry;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.core.Is.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockserver.character.Character.NEW_LINE;

public class RepeatedFailureLogTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final RepeatedFailureLog log = new RepeatedFailureLog(60_000, now::get);

    @Test
    public void shouldAlwaysLogTheFirstFailureThenLeaveOutRepeatsForAMinuteAndCountThem() {
        assertThat(log.admit("class x not found"), is(0L));
        assertThat(log.admit("class x not found"), is(-1L));
        now.addAndGet(59_999);
        assertThat(log.admit("class x not found"), is(-1L));
        now.addAndGet(1);
        assertThat("the next line logged says how many were left out", log.admit("class x not found"), is(2L));
        assertThat(log.admit("class x not found"), is(-1L));
    }

    @Test
    public void shouldCountEachFailureOnItsOwn() {
        assertThat(log.admit("one"), is(0L));
        assertThat(log.admit("two"), is(0L));
        assertThat(log.admit("one"), is(-1L));
        assertThat(log.admit(null), is(0L));
    }

    @Test
    public void shouldLogAgainWhenTheClockGoesBack() {
        assertThat(log.admit("one"), is(0L));
        assertThat(log.admit("one"), is(-1L));
        now.addAndGet(-10);
        assertThat(log.admit("one"), is(1L));
    }

    @Test
    public void shouldNeverLeaveOutAFailureNotSeenBeforeOnceManyAreTracked() {
        for (int i = 0; i < RepeatedFailureLog.MAX_FAILURES_TRACKED + 5; i++) {
            assertThat(log.admit("failure " + i), is(0L));
        }
    }

    @Test
    public void shouldLogTheFirstFailureThenFollowTheNextOneLoggedWithHowManyWereLeftOut() {
        MockServerLogger mockServerLogger = mock(MockServerLogger.class);

        log.log(mockServerLogger, "key", failure("first"));
        log.log(mockServerLogger, "key", failure("left out"));
        log.log(mockServerLogger, "key", failure("left out"));
        now.addAndGet(60_000);
        log.log(mockServerLogger, "key", failure("after a minute"));

        ArgumentCaptor<LogEntry> logged = ArgumentCaptor.forClass(LogEntry.class);
        verify(mockServerLogger, times(3)).logEvent(logged.capture());
        List<LogEntry> entries = logged.getAllValues();
        assertThat(entries.get(0).getMessageFormat(), is("first"));
        assertThat(entries.get(1).getMessageFormat(), is("after a minute"));
        assertThat(entries.get(2).getMessageFormat(), is("a failure that repeats is logged at most once a minute, and the failure above happened this many more times since it was last logged:{}"));
        assertThat(entries.get(2).getMessage(), containsString("since it was last logged:" + NEW_LINE + NEW_LINE + "  2"));
        assertThat(entries.get(2).getCorrelationId(), is("correlation"));
        assertThat(entries.get(2).getLogLevel(), is(Level.WARN));
    }

    @Test
    public void shouldLogTheCountOnceTheMinuteEndsWhenAnotherFailureIsLogged() {
        RecordingLogger logger = new RecordingLogger();

        log.log(logger, "key", failure("first", "first-id"));
        log.log(logger, "key", failure("left out", "left-out-id"));
        log.log(logger, "key", failure("left out", "left-out-id"));
        now.addAndGet(59_999);
        log.log(logger, "other", failure("other within the minute", "other-id"));
        assertThat("no count is due before the minute ends", logger.formats(), is(List.of("first", "other within the minute")));
        now.addAndGet(1);
        log.log(logger, "another", failure("another after the minute", "another-id"));

        assertThat(logger.formats(), is(List.of("first", "other within the minute", "another after the minute", RepeatedFailureLog.REPEATS_FORMAT)));
        LogEntry count = logger.entries.get(3);
        assertThat(count.getArguments()[0], is(2L));
        assertThat("the count is under the correlation id of the failure it counts", count.getCorrelationId(), is("first-id"));
        assertThat(count.getLogLevel(), is(Level.WARN));

        log.log(logger, "key", failure("key again", "again-id"));
        assertThat("once counted, the next failure is logged as the first time, with no second count", logger.formats().subList(4, logger.entries.size()), is(List.of("key again")));
    }

    @Test
    public void shouldLogNoCountWhenNothingWasLeftOut() {
        RecordingLogger logger = new RecordingLogger();

        log.log(logger, "key", failure("first", "first-id"));
        now.addAndGet(120_000);
        log.log(logger, "other", failure("other", "other-id"));
        log.logAllCountsAndForget();

        assertThat(logger.formats(), is(List.of("first", "other")));
    }

    @Test
    public void shouldLogEveryCountAndForgetEveryFailureWhenAskedToForget() {
        RecordingLogger logger = new RecordingLogger();

        log.log(logger, "one", failure("one", "one-id"));
        log.log(logger, "one", failure("one", "one-id"));
        log.log(logger, "two", failure("two", "two-id"));
        log.log(logger, "two", failure("two", "two-id"));
        log.log(logger, "two", failure("two", "two-id"));
        log.logAllCountsAndForget();

        assertThat(logger.entries.size(), is(4));
        assertThat(countsByCorrelationId(logger), is(java.util.Map.of("one-id", 1L, "two-id", 2L)));

        log.log(logger, "one", failure("one after forgetting", "one-id"));
        assertThat("the same failure within the minute is logged again after a reset", logger.entries.get(4).getMessageFormat(), is("one after forgetting"));
        log.logAllCountsAndForget();
        assertThat("a count is logged once", logger.entries.size(), is(5));
    }

    @Test
    public void shouldLogThePendingCountsWhenTheTableIsFull() {
        RecordingLogger logger = new RecordingLogger();

        log.log(logger, "repeating", failure("repeating", "repeating-id"));
        log.log(logger, "repeating", failure("repeating", "repeating-id"));
        for (int i = 1; i < RepeatedFailureLog.MAX_FAILURES_TRACKED; i++) {
            log.log(logger, "failure " + i, failure("failure", "id-" + i));
        }
        assertThat(countsByCorrelationId(logger).isEmpty(), is(true));

        log.log(logger, "one too many", failure("one too many", "last-id"));

        assertThat(countsByCorrelationId(logger), is(java.util.Map.of("repeating-id", 1L)));
        assertThat(logger.entries.get(logger.entries.size() - 1).getMessageFormat(), is("one too many"));
    }

    @Test
    public void shouldForgetThroughTheLoggerEveryLimiterThatLoggedThroughIt() {
        RecordingLogger logger = new RecordingLogger();
        RepeatedFailureLog other = new RepeatedFailureLog(60_000, now::get);

        log.log(logger, "key", failure("first", "first-id"));
        log.log(logger, "key", failure("first", "first-id"));
        other.log(logger, "key", failure("other", "other-id"));
        logger.logRepeatedFailureCountsAndForget();
        log.log(logger, "key", failure("after reset", "after-id"));
        other.log(logger, "key", failure("other after reset", "other-after-id"));

        assertThat(logger.formats(), is(List.of("first", "other", RepeatedFailureLog.REPEATS_FORMAT, "after reset", "other after reset")));
        assertThat(logger.entries.get(2).getCorrelationId(), is("first-id"));
    }

    private static java.util.Map<String, Long> countsByCorrelationId(RecordingLogger logger) {
        java.util.Map<String, Long> counts = new java.util.HashMap<>();
        for (LogEntry entry : logger.entries) {
            if (RepeatedFailureLog.REPEATS_FORMAT.equals(entry.getMessageFormat())) {
                counts.put(entry.getCorrelationId(), (Long) entry.getArguments()[0]);
            }
        }
        return counts;
    }

    private static final class RecordingLogger extends MockServerLogger {
        private final List<LogEntry> entries = new java.util.ArrayList<>();

        @Override
        public void logEvent(LogEntry logEntry) {
            entries.add(logEntry);
        }

        private List<String> formats() {
            List<String> formats = new java.util.ArrayList<>();
            for (LogEntry entry : entries) {
                formats.add(entry.getMessageFormat());
            }
            return formats;
        }
    }

    private static LogEntry failure(String format, String correlationId) {
        return new LogEntry().setLogLevel(Level.WARN).setCorrelationId(correlationId).setMessageFormat(format);
    }

    private static LogEntry failure(String format) {
        return failure(format, "correlation");
    }
}
