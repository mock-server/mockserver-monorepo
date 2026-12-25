package org.mockserver.matchers;

/**
 * Text read by a regex through a {@link Guard}. {@code java.util.regex} ignores interrupts but reads
 * every character through {@link #charAt(int)}, so a guard that throws there is what stops a regex
 * that exceeds its matching timeout or read budget, and releases its thread.
 * <p>
 * Every regex that MockServer bounds this way reads through this one class. The regex engine's
 * inner loops are compiled for the {@link CharSequence} classes they have seen: a third class makes
 * them megamorphic, which slows every plain-{@link String} match in the JVM, including the inline
 * matches that never use a guard.
 * <p>
 * One instance belongs to one match on one thread; it is not thread-safe.
 */
public final class GuardedCharSequence implements CharSequence {

    /**
     * Called once every {@code checkInterval} character reads; throws a {@link RuntimeException} to
     * stop the regex.
     */
    @FunctionalInterface
    public interface Guard {
        void check();
    }

    static final int DEADLINE_CHECK_INTERVAL = 1024;

    private final CharSequence text;
    private final int checkInterval;
    private final Guard guard;
    private int readsUntilCheck;

    public GuardedCharSequence(CharSequence text, int checkInterval, Guard guard) {
        if (checkInterval < 1) {
            throw new IllegalArgumentException("checkInterval must be at least 1");
        }
        this.text = text;
        this.checkInterval = checkInterval;
        this.guard = guard;
        this.readsUntilCheck = checkInterval;
    }

    /**
     * {@code text} read through a guard that throws {@link DeadlineExceededException} once
     * {@link System#nanoTime()} passes {@code deadlineNanos}. The clock is read once per
     * {@link #DEADLINE_CHECK_INTERVAL} characters, so a short ordinary match never reads it.
     */
    static GuardedCharSequence withDeadline(CharSequence text, long deadlineNanos) {
        return new GuardedCharSequence(text, DEADLINE_CHECK_INTERVAL, () -> {
            if (System.nanoTime() - deadlineNanos >= 0) {
                throw DeadlineExceededException.INSTANCE;
            }
        });
    }

    @Override
    public int length() {
        return text.length();
    }

    @Override
    public char charAt(int index) {
        if (--readsUntilCheck == 0) {
            readsUntilCheck = checkInterval;
            guard.check();
        }
        return text.charAt(index);
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return new GuardedCharSequence(text.subSequence(start, end), checkInterval, guard);
    }

    @Override
    public String toString() {
        return text.toString();
    }

    /**
     * Thrown by the {@link #withDeadline} guard once the deadline has passed. It carries no stack
     * trace and is shared, because it is control flow that {@link MatchingTimeoutExecutor} always catches.
     */
    static final class DeadlineExceededException extends RuntimeException {
        static final DeadlineExceededException INSTANCE = new DeadlineExceededException();

        private DeadlineExceededException() {
            super("regex matching passed its deadline", null, false, false);
        }
    }
}
