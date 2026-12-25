package org.mockserver.matchers;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Records, per thread, that a match could not be decided because a guarded evaluation (a regex or
 * XPath) timed out, found the evaluator pool saturated, or overflowed the stack. Such a result is
 * undecided, not false: a matcher that negates or branches on it would turn it into a match. So
 * every matcher that negates or branches takes a {@link #mark()} before it evaluates, and returns a
 * non-match when {@link #since(long)} is {@code true}, whatever its negation.
 * <p>
 * {@link #mark()} is one volatile read, and {@link #since(long)} reads the thread-local only after
 * some thread has recorded an undecided result since the mark. Each thread allocates at most once:
 * a thread-local entry the first time it reads or records an undecided result.
 */
public final class MatchIndeterminacy {

    private static final AtomicLong EPOCH = new AtomicLong();
    // no initial value, so threads that never record one hold nothing
    private static final ThreadLocal<long[]> LAST_RECORDED = new ThreadLocal<>();

    private MatchIndeterminacy() {
    }

    /**
     * @return a mark to pass to {@link #since(long)} once the evaluation is complete
     */
    public static long mark() {
        return EPOCH.get();
    }

    /**
     * @return {@code true} when an evaluation on this thread was undecided after {@code mark} was taken
     */
    public static boolean since(long mark) {
        if (EPOCH.get() == mark) {
            return false;
        }
        long[] lastRecorded = LAST_RECORDED.get();
        return lastRecorded != null && lastRecorded[0] > mark;
    }

    /**
     * Record that an evaluation on this thread was undecided.
     */
    public static void record() {
        long[] lastRecorded = LAST_RECORDED.get();
        if (lastRecorded == null) {
            lastRecorded = new long[1];
            LAST_RECORDED.set(lastRecorded);
        }
        lastRecorded[0] = EPOCH.incrementAndGet();
    }
}
