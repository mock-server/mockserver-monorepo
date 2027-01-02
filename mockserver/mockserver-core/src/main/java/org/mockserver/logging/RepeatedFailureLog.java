package org.mockserver.logging;

import org.mockserver.log.model.LogEntry;
import org.mockserver.time.TimeService;
import org.slf4j.event.Level;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Limits how often the same failure is logged: the first time it is always logged, then at most once a minute. When
 * repeats were left out, an entry says how many, under the failure's correlation id: after the next line for that
 * failure, or once the minute has ended, when any failure is next logged, or when the server is reset or its log is
 * cleared; a stop does not log it, as nothing on a stop may wait for the console. Only a failure asks, so a request that does not fail does no work here, and no thread or timer is used.
 * Each instance keeps its own counts, so one server's failures never hide another's.
 */
public final class RepeatedFailureLog {

    static final long WINDOW_MILLIS = 60_000;
    static final int MAX_FAILURES_TRACKED = 1_000;
    private static final int MAX_KEY_CHARACTERS = 500;
    static final String REPEATS_FORMAT = "a failure that repeats is logged at most once a minute, and the failure above happened this many more times since it was last logged:{}";

    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    // when the first left-out count is due, Long.MAX_VALUE while none is pending, so a failure then costs one read
    private final AtomicLong nextCountDue = new AtomicLong(Long.MAX_VALUE);
    private final long windowMillis;
    private final LongSupplier clock;

    public RepeatedFailureLog() {
        this(WINDOW_MILLIS, TimeService::currentTimeMillis);
    }

    RepeatedFailureLog(long windowMillis, LongSupplier clock) {
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    /**
     * Logs {@code failure}, identified by {@code key}, unless the same failure was logged less than a minute ago; when
     * earlier repeats were left out, it is followed by an entry with their count, under the same correlation id.
     */
    public void log(MockServerLogger mockServerLogger, String key, LogEntry failure) {
        long now = clock.getAsLong();
        long leftOut = admit(key, now, mockServerLogger, failure);
        if (leftOut >= 0) {
            mockServerLogger.logEvent(failure);
            if (leftOut > 0) {
                logCount(mockServerLogger, failure.getType(), failure.getLogLevel(), failure.getCorrelationId(), leftOut);
            }
        }
        logCountsDue(now);
    }

    /**
     * Logs the count of every failure left out since it was last logged, then forgets every failure, so the next one
     * is logged as the first time; for a reset and a log clear.
     */
    public void logAllCountsAndForget() {
        nextCountDue.set(Long.MAX_VALUE);
        for (Map.Entry<String, Window> entry : windows.entrySet()) {
            entry.getValue().logCount(Long.MAX_VALUE, windowMillis, true);
            windows.remove(entry.getKey(), entry.getValue());
        }
    }

    /**
     * For a failure that has just happened: -1 when its line should be left out, because the same failure was logged
     * less than a minute ago; otherwise how many times it was left out since it was last logged, 0 the first time.
     */
    long admit(String key) {
        return admit(key, clock.getAsLong(), null, new LogEntry());
    }

    private long admit(String key, long now, MockServerLogger mockServerLogger, LogEntry failure) {
        String bounded = key == null ? "" : key.length() > MAX_KEY_CHARACTERS ? key.substring(0, MAX_KEY_CHARACTERS) : key;
        Window window = windows.get(bounded);
        if (window == null) {
            // past the bound every failure is new again, rather than one that was never logged being left out
            if (windows.size() >= MAX_FAILURES_TRACKED) {
                logAllCountsAndForget();
            }
            window = windows.putIfAbsent(bounded, new Window(now, mockServerLogger, failure));
            if (window == null) {
                if (mockServerLogger != null) {
                    mockServerLogger.trackRepeatedFailures(this);
                }
                return 0;
            }
        }
        return window.admit(now, this, mockServerLogger, failure);
    }

    private void logCountsDue(long now) {
        long due = nextCountDue.get();
        if (now < due || !nextCountDue.compareAndSet(due, Long.MAX_VALUE)) {
            return;
        }
        for (Map.Entry<String, Window> entry : windows.entrySet()) {
            Window window = entry.getValue();
            if (window.logCount(now, windowMillis, false)) {
                // its minute has ended, so the next failure with this key is logged as the first time
                windows.remove(entry.getKey(), window);
            } else {
                window.noteCountDue(this);
            }
        }
    }

    private void countDueAt(long time) {
        nextCountDue.accumulateAndGet(time, Math::min);
    }

    private static void logCount(MockServerLogger mockServerLogger, LogEntry.LogMessageType type, Level level, String correlationId, long leftOut) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setType(type)
                .setLogLevel(level)
                .setCorrelationId(correlationId)
                .setMessageFormat(REPEATS_FORMAT)
                .setArguments(leftOut)
        );
    }

    private static final class Window {
        private long lastLogged;
        private long leftOut;
        // set once its count is logged and it leaves the table, so a failure that still holds it is logged, not lost
        private boolean retired;
        // what the count entry needs from the failure last logged, so it can be logged after the failures stop
        private MockServerLogger mockServerLogger;
        private LogEntry.LogMessageType type;
        private Level level;
        private String correlationId;

        private Window(long lastLogged, MockServerLogger mockServerLogger, LogEntry failure) {
            this.lastLogged = lastLogged;
            logged(mockServerLogger, failure);
        }

        private void logged(MockServerLogger mockServerLogger, LogEntry failure) {
            this.mockServerLogger = mockServerLogger;
            this.type = failure.getType();
            this.level = failure.getLogLevel();
            this.correlationId = failure.getCorrelationId();
        }

        private boolean ended(long now, long windowMillis) {
            return now - lastLogged >= windowMillis || now < lastLogged;
        }

        private synchronized long admit(long now, RepeatedFailureLog owner, MockServerLogger mockServerLogger, LogEntry failure) {
            if (retired || ended(now, owner.windowMillis)) {
                long repeats = leftOut;
                leftOut = 0;
                lastLogged = now;
                logged(mockServerLogger, failure);
                return repeats;
            }
            if (leftOut++ == 0) {
                owner.countDueAt(lastLogged + owner.windowMillis);
            }
            return -1;
        }

        /**
         * Logs how many failures were left out, if any, when the minute has ended or {@code force} is set; the window
         * then leaves the table.
         *
         * @return whether the window leaves the table
         */
        private boolean logCount(long now, long windowMillis, boolean force) {
            long repeats;
            MockServerLogger logger;
            LogEntry.LogMessageType countType;
            Level countLevel;
            String countCorrelationId;
            synchronized (this) {
                if (!force && !ended(now, windowMillis)) {
                    return false;
                }
                retired = true;
                repeats = leftOut;
                leftOut = 0;
                logger = mockServerLogger;
                countType = type;
                countLevel = level;
                countCorrelationId = correlationId;
            }
            if (repeats > 0 && logger != null) {
                RepeatedFailureLog.logCount(logger, countType, countLevel, countCorrelationId, repeats);
            }
            return true;
        }

        private synchronized void noteCountDue(RepeatedFailureLog owner) {
            if (leftOut > 0) {
                owner.countDueAt(lastLogged + owner.windowMillis);
            }
        }
    }
}
