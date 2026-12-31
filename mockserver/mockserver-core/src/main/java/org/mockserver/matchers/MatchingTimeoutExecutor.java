package org.mockserver.matchers;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.metrics.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.slf4j.event.Level.WARN;

/**
 * Shared daemon-thread executor used by request matchers (regex, XPath) to
 * bound the runtime of pathological user-supplied expressions. Wrapping each
 * match in a Future-with-timeout protects MockServer from ReDoS / XPath DoS
 * attacks where a single malicious expectation or input would otherwise pin a
 * Netty worker thread.
 * <p>
 * The pool is multi-threaded (not single-thread) so concurrent matches do not serialize,
 * and daemon-flagged so it never blocks JVM shutdown.
 * <p>
 * The pool is <em>bounded</em> rather than unbounded-cached: an unbounded cached pool would spawn
 * one thread per concurrent match, so a burst of slow (ReDoS) patterns under load could create
 * thousands of threads and exhaust memory — turning the DoS protection into a DoS amplifier. The
 * bounded pool caps live evaluator threads at {@code max(64, availableProcessors * 16)}, with a
 * {@link SynchronousQueue} so there is no work backlog.
 * <p>
 * <strong>A timed-out regex stops.</strong> Regex callers go through
 * {@link #matchesWithRegexTimeout}, {@link #applyRegexWithTimeout} or {@link #callRegexWithTimeout},
 * which give the regex engine the request data through a {@link GuardedCharSequence}: once the
 * timeout passes, the engine's next character reads throw and the evaluator thread is released. A
 * generic {@link #callWithTimeout} task, such as XPath, cannot be stopped this way and keeps its
 * thread until it finishes.
 * <p>
 * <strong>A saturated pool never removes the timeout.</strong> When every evaluator thread is busy,
 * the call waits for a free one until its own timeout passes, and is then a non-match with a WARN.
 * It never runs the evaluation on the calling thread, so the caller is always released within the
 * timeout. A legitimate burst still gets its real result, because ordinary evaluations free a thread
 * within microseconds.
 * <p>
 * <strong>An undecided match is a non-match whatever its negation.</strong> A match that times out,
 * finds the pool saturated, or overflows the stack is recorded with {@link MatchIndeterminacy}, so a
 * negated or branching matcher above it does not turn it into a match.
 */
public final class MatchingTimeoutExecutor {

    private static final Logger LOGGER = LoggerFactory.getLogger(MatchingTimeoutExecutor.class);

    // Core is 0 with a 60s keep-alive so idle evaluator threads reap.
    private static final int MAX_POOL_SIZE = Math.max(64, Runtime.getRuntime().availableProcessors() * 16);

    // While a saturated call waits for a free thread it retries execute() at this interval, so it can
    // also start a new thread if an idle one was reaped in the meantime.
    private static final long SATURATED_RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    private static final ThreadPoolExecutor EXECUTOR = newEvaluatorPool(MAX_POOL_SIZE, "mockserver-match-eval-%d");

    // separate from EXECUTOR, so explaining a decided match never takes a thread that matching needs
    static final int DIAGNOSTIC_POOL_SIZE = 4;
    private static final ThreadPoolExecutor DIAGNOSTIC_EXECUTOR = newEvaluatorPool(DIAGNOSTIC_POOL_SIZE, "mockserver-match-diagnostic-%d");

    static final long WARNING_INTERVAL_SECONDS = 10;
    static final WarningLimiter WARNINGS = new WarningLimiter(TimeUnit.SECONDS.toNanos(WARNING_INTERVAL_SECONDS), 256);

    private static final String REGEX_TIMED_OUT = " regex evaluation timed out after {}ms for pattern:{}— treating as non-match (raise mockserver.regexMatchingTimeoutMillis or simplify the pattern to suppress this)";
    private static final String REGEX_TIMED_OUT_WITH_SUPPRESSED = REGEX_TIMED_OUT + "; {} more timeouts for this pattern in the last " + WARNING_INTERVAL_SECONDS + "s were counted but not logged";

    /**
     * Why a guarded evaluation was undecided; the label of {@code mock_server_matching_evaluations_undecided}.
     */
    public enum Undecided {
        TIMEOUT("timeout"),
        POOL_SATURATED("pool_saturated"),
        STACK_OVERFLOW("stack_overflow"),
        INTERRUPTED("interrupted");

        private final String metricLabel;

        Undecided(String metricLabel) {
            this.metricLabel = metricLabel;
        }

        public String metricLabel() {
            return metricLabel;
        }
    }

    /**
     * Count of tasks actually handed to an evaluator thread of the shared pool (i.e. not skipped via
     * a literal short-circuit and not refused because the pool stayed saturated). Exposed for tests
     * to assert that the fast literal path does not touch the pool, without depending on
     * {@link ThreadPoolExecutor}'s documented-as-approximate internal counters.
     */
    private static final AtomicLong SUBMITTED_TASK_COUNT = new AtomicLong();
    // as SUBMITTED_TASK_COUNT, for the diagnostic pool
    private static final AtomicLong DIAGNOSTIC_SUBMITTED_TASK_COUNT = new AtomicLong();

    private MatchingTimeoutExecutor() {
    }

    /**
     * A bounded evaluator pool. {@link SynchronousQueue} means there is no backlog, because queueing
     * time would count against the caller's timeout; {@link ThreadPoolExecutor.AbortPolicy} rejects a
     * task when every thread is busy, so the caller can wait for one within its own timeout.
     */
    static ThreadPoolExecutor newEvaluatorPool(int maxThreads, String nameFormat) {
        return new ThreadPoolExecutor(
            0,
            maxThreads,
            60L,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            new ThreadFactoryBuilder()
                .setNameFormat(nameFormat)
                .setDaemon(true)
                .build(),
            new ThreadPoolExecutor.AbortPolicy()
        );
    }

    /**
     * @return the number of tasks handed to the shared executor pool. Visible for testing the
     * literal short-circuit; not part of the public timeout contract.
     */
    static long submittedTaskCount() {
        return SUBMITTED_TASK_COUNT.get();
    }

    /**
     * @return the number of tasks handed to the diagnostic pool, for tests
     */
    static long diagnosticSubmittedTaskCount() {
        return DIAGNOSTIC_SUBMITTED_TASK_COUNT.get();
    }

    /**
     * Run a matching task with a millisecond timeout. A non-positive timeout
     * disables the timeout and runs the task on the calling thread (preserving
     * pre-timeout behaviour for users who opt out).
     *
     * @return the task's result, or {@code onTimeout} when the timeout fires
     * @throws Exception any checked exception thrown by the task (other than TimeoutException)
     */
    public static <T> T callWithTimeout(Callable<T> task, long timeoutMillis, T onTimeout, OnTimeout onTimeoutCallback) throws Exception {
        return callWithTimeout(task, timeoutMillis, onTimeout, onTimeoutCallback, false);
    }

    /**
     * As {@link #callWithTimeout(Callable, long, Object, OnTimeout)}, but with an {@code inlineSafe}
     * fast path. When {@code inlineSafe} is {@code true} the task is run directly on the calling
     * thread with no pool hand-off — the caller has <em>proven</em> (via
     * {@link RegexComplexityClassifier}) that the work cannot backtrack super-linearly, so the pool's
     * DoS isolation is unnecessary and its per-call microsecond tax is avoided. This is only ever
     * passed {@code true} for a pattern the classifier has proven linear under an anchored full
     * match; any pattern that could pin a thread keeps {@code inlineSafe == false} and the pool. A
     * non-positive timeout still disables the timeout for every task, safe or not.
     * <p>
     * This method cannot stop the task once the timeout passes, so it keeps its evaluator thread
     * until it finishes. A regex should use {@link #matchesWithRegexTimeout} instead, which can.
     *
     * @return the task's result, or {@code onTimeout} when the timeout fires
     * @throws Exception any checked exception thrown by the task (other than TimeoutException)
     */
    public static <T> T callWithTimeout(Callable<T> task, long timeoutMillis, T onTimeout, OnTimeout onTimeoutCallback, boolean inlineSafe) throws Exception {
        if (inlineSafe || timeoutMillis <= 0) {
            return task.call();
        }
        return callWithTimeout(EXECUTOR, task, timeoutMillis, onTimeout, onTimeoutCallback);
    }

    static <T> T callWithTimeout(ThreadPoolExecutor executor, Callable<T> task, long timeoutMillis, T onTimeout, OnTimeout onTimeoutCallback) throws Exception {
        return callOnPool(executor, task, deadlineAfter(timeoutMillis), timeoutMillis, onTimeout, onTimeoutCallback, false, true);
    }

    /**
     * Run {@code match} against {@code input} under {@code timeoutMillis}. Off the inline path,
     * {@code match} receives {@code input} wrapped in a {@link GuardedCharSequence}, so a regex that
     * passes the timeout stops and frees its thread. {@code match} must read the request data only
     * through the {@link CharSequence} it is given.
     *
     * @return the match result, or {@code false}, recorded as undecided, when the timeout fires, the
     * pool stays saturated or the regex overflows the stack
     */
    static boolean callRegexWithTimeout(Predicate<CharSequence> match, CharSequence input, long timeoutMillis, OnTimeout onTimeoutCallback, boolean inlineSafe) throws Exception {
        return callRegexWithTimeout(EXECUTOR, match, input, timeoutMillis, onTimeoutCallback, inlineSafe);
    }

    static boolean callRegexWithTimeout(ThreadPoolExecutor executor, Predicate<CharSequence> match, CharSequence input, long timeoutMillis, OnTimeout onTimeoutCallback, boolean inlineSafe) throws Exception {
        return callRegexWithTimeout(executor, match, input, timeoutMillis, onTimeoutCallback, inlineSafe, true);
    }

    /**
     * @param recordUndecided {@code false} for a diagnostic evaluation that must never change a match decision
     */
    static boolean callRegexWithTimeout(ThreadPoolExecutor executor, Predicate<CharSequence> match, CharSequence input, long timeoutMillis, OnTimeout onTimeoutCallback, boolean inlineSafe, boolean recordUndecided) throws Exception {
        if (inlineSafe || timeoutMillis <= 0) {
            try {
                return match.test(input);
            } catch (StackOverflowError stackOverflow) {
                return stackOverflowed(Boolean.FALSE, recordUndecided);
            }
        }
        long deadlineNanos = deadlineAfter(timeoutMillis);
        return callOnPool(executor, () -> match.test(GuardedCharSequence.withDeadline(input, deadlineNanos)), deadlineNanos, timeoutMillis, Boolean.FALSE, onTimeoutCallback, true, recordUndecided);
    }

    static boolean callRegexWithTimeout(Predicate<CharSequence> match, CharSequence input, long timeoutMillis, OnTimeout onTimeoutCallback, boolean inlineSafe, boolean recordUndecided) throws Exception {
        return callRegexWithTimeout(EXECUTOR, match, input, timeoutMillis, onTimeoutCallback, inlineSafe, recordUndecided);
    }

    /**
     * Apply {@code function}, which runs {@code pattern}, to {@code input} under {@code timeoutMillis},
     * for regex work outside request matching such as templates, forward path rewriting and
     * breakpoint conditions. As for a match, a regex that passes the timeout stops and frees its
     * thread, and a saturated pool is waited on for at most the timeout. A pattern with no regex
     * metacharacters, or a non-positive timeout, runs inline.
     *
     * @return the function's result, or {@code onTimeout} when the timeout fires, the pool stays
     * saturated or the regex overflows the stack; a {@link RuntimeException} the function throws is rethrown
     */
    public static <T> T applyRegexWithTimeout(long timeoutMillis, String description, Pattern pattern, CharSequence input, Function<CharSequence, T> function, T onTimeout) {
        return applyRegexWithTimeout(EXECUTOR, timeoutMillis, description, pattern, input, function, onTimeout);
    }

    static <T> T applyRegexWithTimeout(ThreadPoolExecutor executor, long timeoutMillis, String description, Pattern pattern, CharSequence input, Function<CharSequence, T> function, T onTimeout) {
        try {
            if (timeoutMillis <= 0 || isLiteral(pattern)) {
                try {
                    return function.apply(input);
                } catch (StackOverflowError stackOverflow) {
                    return stackOverflowed(onTimeout, false);
                }
            }
            long deadlineNanos = deadlineAfter(timeoutMillis);
            return callOnPool(executor, () -> function.apply(GuardedCharSequence.withDeadline(input, deadlineNanos)), deadlineNanos, timeoutMillis, onTimeout,
                fired -> logRegexTimeout(null, description, fired, pattern.pattern(), "(" + pattern.pattern().length() + " chars)"), true, false);
        } catch (RuntimeException runtimeException) {
            throw runtimeException;
        } catch (Exception checked) {
            return onTimeout;
        }
    }

    /**
     * Run {@code task}, which evaluates user-supplied regexes inside a library that cannot be stopped
     * part-way (a JSONPath {@code =~} filter outside request matching), under {@code timeoutMillis}.
     * As for XPath, the caller is released at the timeout but the evaluator thread runs on to the end.
     * A non-positive timeout runs the task inline. Nothing is recorded with {@link MatchIndeterminacy}.
     *
     * @return the task's result, or {@code onTimeout} when the timeout fires or the pool stays
     * saturated; a {@link RuntimeException} or {@link Error} the task throws is rethrown
     */
    public static <T> T callOutsideMatchingWithTimeout(long timeoutMillis, String description, String expression, Callable<T> task, T onTimeout) {
        try {
            if (timeoutMillis <= 0) {
                return task.call();
            }
            return callOnPool(EXECUTOR, task, deadlineAfter(timeoutMillis), timeoutMillis, onTimeout,
                fired -> logRegexTimeout(null, description, fired, expression, abbreviatePattern(expression)), false, false);
        } catch (RuntimeException runtimeException) {
            throw runtimeException;
        } catch (Exception checked) {
            return onTimeout;
        }
    }

    /**
     * Run a task that only explains a match already decided, such as listing every error of a document already
     * found invalid, within {@code timeoutMillis} on a small pool of its own, waiting for a free thread within that
     * time. When the time passes it returns {@code onTimeout} and logs a rate-limited WARN, but records nothing,
     * because the match is unaffected. A non-positive timeout runs the task inline.
     *
     * @throws Exception what the task throws
     */
    public static <T> T callDiagnosticWithTimeout(Callable<T> task, long timeoutMillis, T onTimeout) throws Exception {
        if (timeoutMillis <= 0) {
            return task.call();
        }
        FutureTask<T> future = new FutureTask<>(() -> {
            Thread.interrupted();
            return task.call();
        });
        long deadlineNanos = deadlineAfter(timeoutMillis);
        try {
            if (!handOff(DIAGNOSTIC_EXECUTOR, future, deadlineNanos)) {
                warnDiagnosticNotFinished("all " + DIAGNOSTIC_POOL_SIZE + " match diagnostic threads stayed busy", timeoutMillis);
                return onTimeout;
            }
            DIAGNOSTIC_SUBMITTED_TASK_COUNT.incrementAndGet();
            return future.get(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timedOut) {
            future.cancel(true);
            warnDiagnosticNotFinished("it did not finish", timeoutMillis);
            return onTimeout;
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return onTimeout;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw failed;
        }
    }

    private static void warnDiagnosticNotFinished(String reason, long timeoutMillis) {
        long suppressed = WARNINGS.admit("match diagnostic not finished");
        if (suppressed >= 0) {
            LOGGER.warn("a match diagnostic, such as listing every schema error, shows less detail because {} within the {}ms regexMatchingTimeoutMillis; the match result is unaffected ({} more in the last {}s were counted but not logged)", reason, timeoutMillis, suppressed, WARNING_INTERVAL_SECONDS);
        }
    }

    private static long deadlineAfter(long timeoutMillis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }

    /**
     * @param guardedRegex     the task reads its input through a deadline guard, so its
     *                         {@link GuardedCharSequence.DeadlineExceededException} and {@link StackOverflowError}
     *                         are an undecided result rather than a failure
     * @param recordUndecided  record an undecided result with {@link MatchIndeterminacy}: true for request matching
     */
    private static <T> T callOnPool(ThreadPoolExecutor executor, Callable<T> task, long deadlineNanos, long timeoutMillis, T onTimeout, OnTimeout onTimeoutCallback, boolean guardedRegex, boolean recordUndecided) throws Exception {
        // a worker recycled from a timed-out task can still carry the interrupt from future.cancel(true)
        FutureTask<T> future = new FutureTask<>(() -> {
            Thread.interrupted();
            return task.call();
        });
        try {
            if (!handOff(executor, future, deadlineNanos)) {
                long suppressed = WARNINGS.admit("match evaluation pool saturated");
                if (suppressed >= 0) {
                    LOGGER.warn("match evaluation pool saturated ({} threads busy) for the whole {}ms timeout; treating as non-match — reduce concurrent matching load or simplify slow patterns if this recurs ({} more in the last {}s were counted but not logged)", executor.getMaximumPoolSize(), timeoutMillis, suppressed, WARNING_INTERVAL_SECONDS);
                }
                return undecided(Undecided.POOL_SATURATED, timeoutMillis, onTimeout, onTimeoutCallback, recordUndecided);
            }
            if (executor == EXECUTOR) {
                SUBMITTED_TASK_COUNT.incrementAndGet();
            }
            return future.get(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            return undecided(Undecided.TIMEOUT, timeoutMillis, onTimeout, onTimeoutCallback, recordUndecided);
        } catch (InterruptedException ie) {
            // restore the caller-thread interrupt flag so cooperative shutdown is not lost,
            // and return the safe sentinel rather than propagating an unrelated exception type.
            future.cancel(true);
            Thread.currentThread().interrupt();
            Metrics.incrementMatchingEvaluationsUndecided(Undecided.INTERRUPTED.metricLabel());
            if (recordUndecided) {
                MatchIndeterminacy.record();
            }
            return onTimeout;
        } catch (ExecutionException ee) {
            // unwrap and rethrow the actual user-thrown exception (e.g. PatternSyntaxException)
            // so callers can catch it precisely.
            Throwable cause = ee.getCause();
            if (guardedRegex && cause instanceof GuardedCharSequence.DeadlineExceededException) {
                return undecided(Undecided.TIMEOUT, timeoutMillis, onTimeout, onTimeoutCallback, recordUndecided);
            }
            if (guardedRegex && cause instanceof StackOverflowError) {
                return stackOverflowed(onTimeout, recordUndecided);
            }
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw ee;
        }
    }

    /**
     * Hand {@code task} to an evaluator thread. When every thread is busy, wait for one to become
     * free until {@code deadlineNanos}; the task never runs on the calling thread.
     *
     * @return {@code false} when no thread became free before the deadline
     */
    private static boolean handOff(ThreadPoolExecutor executor, FutureTask<?> task, long deadlineNanos) throws InterruptedException {
        while (true) {
            try {
                executor.execute(task);
                return true;
            } catch (RejectedExecutionException saturated) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    return false;
                }
                // an idle worker polls the SynchronousQueue, so a successful offer means a thread took the task
                if (executor.getQueue().offer(task, Math.min(remainingNanos, SATURATED_RETRY_NANOS), TimeUnit.NANOSECONDS)) {
                    return true;
                }
            }
        }
    }

    private static <T> T undecided(Undecided reason, long timeoutMillis, T onTimeout, OnTimeout onTimeoutCallback, boolean recordUndecided) {
        Metrics.incrementMatchingEvaluationsUndecided(reason.metricLabel());
        if (recordUndecided) {
            MatchIndeterminacy.record();
        }
        if (onTimeoutCallback != null && reason == Undecided.TIMEOUT) {
            onTimeoutCallback.fired(timeoutMillis);
        }
        return onTimeout;
    }

    private static <T> T stackOverflowed(T onStackOverflow, boolean recordUndecided) {
        Metrics.incrementMatchingEvaluationsUndecided(Undecided.STACK_OVERFLOW.metricLabel());
        if (recordUndecided) {
            MatchIndeterminacy.record();
        }
        long suppressed = WARNINGS.admit("regex stack overflow");
        if (suppressed >= 0) {
            LOGGER.warn("regex evaluation overflowed the thread stack; treating as non-match — simplify the pattern or shorten the input it repeats over ({} more in the last {}s were counted but not logged)", suppressed, WARNING_INTERVAL_SECONDS);
        }
        return onStackOverflow;
    }

    static final int MAX_LOGGED_PATTERN_LENGTH = 64;

    /**
     * The start and length of {@code pattern}, to bound a rate-limiter key or a logged expectation pattern.
     */
    static String abbreviatePattern(String pattern) {
        if (pattern.length() <= MAX_LOGGED_PATTERN_LENGTH) {
            return pattern;
        }
        return pattern.substring(0, MAX_LOGGED_PATTERN_LENGTH) + "...(" + pattern.length() + " chars)";
    }

    /**
     * WARN that a regex timed out, at most once per pattern every {@link #WARNING_INTERVAL_SECONDS}
     * seconds, so that a flood of timeouts cannot fill the event log; every timeout is still counted
     * in {@code mock_server_matching_evaluations_undecided}.
     *
     * @param patternLogValue the pattern as it should appear in the log entry, for example wrapped as a sensitive value
     */
    static void logRegexTimeout(MockServerLogger mockServerLogger, String description, long fired, String patternText, Object patternLogValue) {
        if (mockServerLogger != null && !mockServerLogger.isEnabledForInstance(WARN)) {
            return;
        }
        // keyed on the abbreviated pattern so a pattern built from request data cannot grow the limiter
        long suppressed = WARNINGS.admit(description + '\n' + abbreviatePattern(patternText));
        if (suppressed < 0) {
            return;
        }
        if (mockServerLogger != null) {
            if (suppressed > 0) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(WARN)
                        .setMessageFormat(description + REGEX_TIMED_OUT_WITH_SUPPRESSED)
                        .setArguments(fired, patternLogValue, suppressed)
                );
            } else {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(WARN)
                        .setMessageFormat(description + REGEX_TIMED_OUT)
                        .setArguments(fired, patternLogValue)
                );
            }
        } else {
            // callers without a MockServerLogger still get an observable trace of the timeout; the pattern is
            // user-supplied, so its control characters are escaped to keep it on one log line
            LOGGER.warn("{} regex evaluation timed out after {}ms for pattern:{} — treating as non-match (raise mockserver.regexMatchingTimeoutMillis or simplify the pattern to suppress this; {} more in the last {}s were counted but not logged)", description, fired, escapeControlCharactersForLog(String.valueOf(patternLogValue)), suppressed, WARNING_INTERVAL_SECONDS);
        }
    }

    private static boolean isLiteral(Pattern pattern) {
        if ((pattern.flags() & Pattern.LITERAL) != 0) {
            return true;
        }
        String value = pattern.pattern();
        for (int i = 0; i < value.length(); i++) {
            if ("\\.[]{}()*+?^$|".indexOf(value.charAt(i)) >= 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The regex matching timeout from {@code configuration}, or from the static store when it is
     * {@code null}, so a timeout set over PUT /mockserver/configuration takes effect.
     */
    public static long regexMatchingTimeoutMillis(Configuration configuration) {
        return configuration != null
            ? configuration.regexMatchingTimeoutMillis()
            : ConfigurationProperties.regexMatchingTimeoutMillis();
    }

    /**
     * Evaluate a user-supplied regular expression against request data under the shared
     * {@code mockserver.regexMatchingTimeoutMillis} timeout, so a pathological (ReDoS) pattern cannot
     * pin a worker thread. A timeout, a stack overflow or any other error is a non-match (returns
     * {@code false}) recorded as undecided with {@link MatchIndeterminacy}, and a timeout logs a WARN
     * naming the pattern.
     * <p>
     * Callers that evaluate the pattern as an <em>anchored full match</em> pass
     * {@code anchoredFullMatch == true}, and the match is {@link java.util.regex.Matcher#matches()};
     * that lets a pattern proven linear by {@link RegexComplexityClassifier} skip the pool hand-off
     * and run inline. Otherwise the match is {@link java.util.regex.Matcher#find()}, which always
     * keeps the pool: find()'s outer position scan can make an otherwise-linear pattern quadratic, so
     * the classifier's anchored-match proof does not cover it.
     *
     * @param mockServerLogger  logger for the timeout warning, and the carrier of the live
     *                          configuration (may be null)
     * @param description       short label for the log (e.g. "graphql operationName")
     * @param pattern           the compiled user regex
     * @param input             the request data to match
     * @param anchoredFullMatch {@code true} for matches(), {@code false} for find()
     * @return the match result, or {@code false} on timeout/error
     */
    public static boolean matchesWithRegexTimeout(MockServerLogger mockServerLogger, String description, Pattern pattern, CharSequence input, boolean anchoredFullMatch) {
        return matchesWithRegexTimeout(
            regexMatchingTimeoutMillis(mockServerLogger != null ? mockServerLogger.getConfiguration() : null),
            mockServerLogger, description, pattern, input, anchoredFullMatch);
    }

    /**
     * As {@link #matchesWithRegexTimeout(MockServerLogger, String, Pattern, CharSequence, boolean)},
     * with the timeout given by the caller, for callers that hold a {@link Configuration} but no
     * {@link MockServerLogger}.
     */
    public static boolean matchesWithRegexTimeout(long timeoutMillis, MockServerLogger mockServerLogger, String description, Pattern pattern, CharSequence input, boolean anchoredFullMatch) {
        // Only an anchored full match against a pattern proven linear may skip the pool: an
        // unproven or find()-based pattern keeps its DoS isolation.
        boolean inlineSafe = anchoredFullMatch
            && RegexComplexityClassifier.isAnchoredInlineSafe(pattern.pattern(), (pattern.flags() & Pattern.CASE_INSENSITIVE) != 0);
        Predicate<CharSequence> match = anchoredFullMatch
            ? text -> pattern.matcher(text).matches()
            : text -> pattern.matcher(text).find();
        try {
            return callRegexWithTimeout(
                match,
                input,
                timeoutMillis,
                fired -> logRegexTimeout(mockServerLogger, description, fired, pattern.pattern(), pattern.pattern()),
                inlineSafe);
        } catch (Exception e) {
            MatchIndeterminacy.record();
            return false;
        }
    }

    @FunctionalInterface
    public interface OnTimeout {
        void fired(long timeoutMillis);
    }

    /**
     * Admits one warning per key per interval, and counts the warnings it holds back in between.
     * Keys are bounded: past {@code maxKeys} the map is cleared, which at worst logs a key again early.
     */
    static final class WarningLimiter {
        private final long intervalNanos;
        private final int maxKeys;
        private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

        WarningLimiter(long intervalNanos, int maxKeys) {
            this.intervalNanos = intervalNanos;
            this.maxKeys = maxKeys;
        }

        /**
         * @return {@code -1} to hold the warning back, otherwise how many were held back since the last one admitted
         */
        long admit(String key) {
            long now = System.nanoTime();
            Window window = windows.get(key);
            if (window == null) {
                if (windows.size() >= maxKeys) {
                    windows.clear();
                }
                window = windows.computeIfAbsent(key, k -> new Window(now));
            }
            long next = window.nextAdmitNanos.get();
            if (now - next >= 0 && window.nextAdmitNanos.compareAndSet(next, now + intervalNanos)) {
                return window.heldBack.getAndSet(0);
            }
            window.heldBack.incrementAndGet();
            return -1;
        }

        private static final class Window {
            private final AtomicLong nextAdmitNanos;
            private final AtomicLong heldBack = new AtomicLong();

            private Window(long now) {
                this.nextAdmitNanos = new AtomicLong(now);
            }
        }
    }
}
