package org.mockserver.matchers;

import org.junit.After;
import org.junit.Test;
import org.mockserver.model.NottableString;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.fail;

/**
 * The timeout rules of {@link MatchingTimeoutExecutor}, each against a small pool of its own, so these
 * tests share no state with the process-wide pool and can run in parallel:
 * <ul>
 *   <li>a regex that exceeds the matching timeout is stopped and its thread released;</li>
 *   <li>a saturated pool still enforces the timeout, and never runs the match on the calling thread;</li>
 *   <li>ordinary matches are unchanged.</li>
 * </ul>
 * A task that reads its input in an endless loop stands in for a regex that runs past its timeout:
 * {@code java.util.regex} reads every character through {@link CharSequence#charAt(int)}, and
 * {@link #regexEngineReadsRequestDataThroughTheDeadline} shows the real engine is stopped the same way.
 */
public class MatchingTimeoutExecutorReleaseTest {

    private final List<ThreadPoolExecutor> pools = new ArrayList<>();

    @After
    public void shutdownPools() {
        pools.forEach(ThreadPoolExecutor::shutdownNow);
    }

    private ThreadPoolExecutor pool(int threads) {
        ThreadPoolExecutor pool = MatchingTimeoutExecutor.newEvaluatorPool(threads, "release-test-eval-%d");
        pools.add(pool);
        return pool;
    }

    private static boolean readForever(CharSequence text) {
        int sum = 0;
        while (true) {
            for (int i = 0; i < text.length(); i++) {
                sum += text.charAt(i);
            }
            if (sum == Integer.MIN_VALUE) {
                return false;
            }
        }
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    // ----- a regex that exceeds the matching timeout is stopped and its thread released --------------

    @Test
    public void timedOutRegexStopsAndReleasesItsThread() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicBoolean timeoutReported = new AtomicBoolean();

        long start = System.nanoTime();
        boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> {
            try {
                return readForever(text);
            } finally {
                stopped.countDown();
            }
        }, "request data", 100L, fired -> timeoutReported.set(true), false);
        long callerMillis = millisSince(start);

        assertThat("a timed-out match is a non-match", result, is(false));
        assertThat("the timeout is reported", timeoutReported.get(), is(true));
        assertThat("the caller is released near the timeout", callerMillis, lessThan(2_000L));
        assertThat("the timed-out work stops instead of running on", stopped.await(2, TimeUnit.SECONDS), is(true));
        assertThat("its evaluator thread is free again", awaitIdle(pool), is(true));
    }

    @Test
    public void releasedThreadServesTheNextMatchWithItsRealResult() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        MatchingTimeoutExecutor.callRegexWithTimeout(pool, MatchingTimeoutExecutorReleaseTest::readForever, "request data", 50L, null, false);

        Pattern pattern = Pattern.compile("(request) data");
        boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> pattern.matcher(text).matches(), "request data", 2_000L, null, false);

        assertThat("a single-thread pool that a timed-out match held must serve the next match", result, is(true));
    }

    @Test
    public void regexEngineReadsRequestDataThroughTheDeadline() {
        char[] chars = new char[4 * GuardedCharSequence.DEADLINE_CHECK_INTERVAL];
        Arrays.fill(chars, 'a');
        String input = new String(chars);
        Pattern pattern = Pattern.compile("([a-z]+)");

        assertThat("control: the same match succeeds before its deadline",
            pattern.matcher(GuardedCharSequence.withDeadline(input, System.nanoTime() + TimeUnit.SECONDS.toNanos(60))).matches(), is(true));
        try {
            pattern.matcher(GuardedCharSequence.withDeadline(input, System.nanoTime() - 1)).matches();
            fail("a regex reading past its deadline must be stopped");
        } catch (GuardedCharSequence.DeadlineExceededException expected) {
            // the engine's character reads hit the deadline
        }
    }

    // ----- a saturated pool still enforces the timeout --------------------------------------------------

    @Test
    public void saturatedPoolStillEnforcesTheTimeoutForARegex() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        CountDownLatch release = occupyEveryThread(pool, 1);
        try {
            AtomicBoolean ran = new AtomicBoolean();
            AtomicBoolean timeoutReported = new AtomicBoolean();

            long start = System.nanoTime();
            boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> {
                ran.set(true);
                return readForever(text);
            }, "request data", 200L, fired -> timeoutReported.set(true), false);
            long callerMillis = millisSince(start);

            assertThat("no thread became free, so the match is a non-match", result, is(false));
            assertThat("a saturated pool is reported by its own warning, not as a regex timeout", timeoutReported.get(), is(false));
            assertThat("the caller is released near the timeout", callerMillis, lessThan(2_000L));
            assertThat("the match never ran, so it never ran on the calling thread", ran.get(), is(false));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void saturatedPoolStillEnforcesTheTimeoutForAGenericTask() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        CountDownLatch release = occupyEveryThread(pool, 1);
        try {
            AtomicBoolean ran = new AtomicBoolean();

            long start = System.nanoTime();
            String result = MatchingTimeoutExecutor.callWithTimeout(pool, () -> {
                ran.set(true);
                Thread.sleep(10_000L);
                return "REAL";
            }, 200L, "TIMED_OUT", null);

            assertThat(result, is("TIMED_OUT"));
            assertThat("the caller is released near the timeout", millisSince(start), lessThan(2_000L));
            assertThat("the task never ran on the calling thread", ran.get(), is(false));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void ordinaryMatchDuringABriefSaturationWaitsForAThreadAndKeepsItsRealResult() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        CountDownLatch release = occupyEveryThread(pool, 1);
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        releaser.start();
        AtomicReference<String> matchThread = new AtomicReference<>();
        Pattern pattern = Pattern.compile("(some_[a-z]{5})");

        boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> {
            matchThread.set(Thread.currentThread().getName());
            return pattern.matcher(text).matches();
        }, "some_value", 5_000L, null, false);
        releaser.join();

        assertThat("a match that waited for a thread returns its real result", result, is(true));
        assertThat("it ran on an evaluator thread", matchThread.get(), startsWith("release-test-eval-"));
        assertThat(matchThread.get(), not(Thread.currentThread().getName()));
    }

    private static CountDownLatch occupyEveryThread(ThreadPoolExecutor pool, int threads) throws InterruptedException {
        CountDownLatch occupied = new CountDownLatch(threads);
        CountDownLatch release = new CountDownLatch(1);
        for (int i = 0; i < threads; i++) {
            pool.execute(() -> {
                occupied.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertThat("every evaluator thread is busy", occupied.await(10, TimeUnit.SECONDS), is(true));
        return release;
    }

    private static boolean awaitIdle(ThreadPoolExecutor pool) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (pool.getActiveCount() == 0) {
                return true;
            }
            Thread.sleep(5L);
        }
        return false;
    }

    // ----- ordinary matches are unchanged ---------------------------------------------------------------

    private static final String LONG_INPUT = "x".repeat(3 * GuardedCharSequence.DEADLINE_CHECK_INTERVAL) + "-tail";

    private static final String[][] CORPUS = {
        // pattern, input
        {"/api/v[0-9]+/users/.*", "/api/v2/users/42"},
        {"/api/v[0-9]+/users/.*", "/api/vx/users/42"},
        {"(?<id>[a-z]+)-(\\d+)", "order-1234"},
        {"(a|b)+c", "ababab"},
        {"(\\w)\\1", "aa"},
        {"(?=.*token).*", "a token here"},
        {"(?<!x)y", "zy"},
        {"\\bword\\b", "a word b"},
        {"[\\p{L}]+", "café"},
        {"été", "ÉTÉ"},
        {"😀+", "😀😀"},
        {".", "😀"},
        {"x+-tail", LONG_INPUT},
        {"(x+)-t(ai)l", LONG_INPUT},
        {"-t(ai)l", LONG_INPUT},
        {"^$", ""},
        {".*", "line one\nline two"},
    };

    @Test
    public void ordinaryMatchesAreUnchangedThroughTheDeadlineSequence() {
        long farDeadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        for (String[] entry : CORPUS) {
            for (int flags : new int[]{0, Pattern.DOTALL | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE}) {
                Pattern pattern = Pattern.compile(entry[0], flags);
                String input = entry[1];
                String label = "pattern " + entry[0] + " flags " + flags;

                assertThat(label + " matches()", pattern.matcher(GuardedCharSequence.withDeadline(input, farDeadline)).matches(), is(pattern.matcher(input).matches()));
                assertThat(label + " find()", findAll(pattern.matcher(GuardedCharSequence.withDeadline(input, farDeadline))), is(findAll(pattern.matcher(input))));
            }
            NottableString value = NottableString.string(entry[0]);
            for (boolean caseSensitive : new boolean[]{false, true}) {
                assertThat("NottableString " + entry[0] + " caseSensitive " + caseSensitive,
                    value.matches(GuardedCharSequence.withDeadline(entry[1], farDeadline), caseSensitive), is(value.matches(entry[1], caseSensitive)));
            }
        }
    }

    @Test
    public void ordinaryMatchesAreUnchangedThroughThePool() throws Exception {
        ThreadPoolExecutor pool = pool(4);
        AtomicInteger compared = new AtomicInteger();
        for (String[] entry : CORPUS) {
            Pattern pattern = Pattern.compile(entry[0], Pattern.DOTALL);
            boolean inline = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> pattern.matcher(text).matches(), entry[1], 0L, null, false);
            boolean pooled = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> pattern.matcher(text).matches(), entry[1], 10_000L, null, false);
            assertThat("pattern " + entry[0], pooled, is(inline));
            assertThat("control: the inline result is the plain engine's", inline, is(pattern.matcher(entry[1]).matches()));
            compared.incrementAndGet();
        }
        assertThat(compared.get(), is(CORPUS.length));
    }

    // ----- an undecided match is recorded, so a negation cannot invert it -----------------------------

    @Test
    public void timedOutRegexIsRecordedAsUndecided() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        long mark = MatchIndeterminacy.mark();
        boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, MatchingTimeoutExecutorReleaseTest::readForever, "request data", 50L, null, false);

        assertThat(result, is(false));
        assertThat("a timed-out regex is recorded as undecided", MatchIndeterminacy.since(mark), is(true));
    }

    @Test
    public void decidedMatchIsNotRecordedAsUndecided() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        long mark = MatchIndeterminacy.mark();
        Pattern pattern = Pattern.compile("[a-z]+");

        assertThat(MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> pattern.matcher(text).matches(), "request", 5_000L, null, false), is(true));
        assertThat(MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> pattern.matcher(text).matches(), "0", 5_000L, null, false), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void stackOverflowInARegexIsAnUndecidedNonMatchOnEveryPath() throws Exception {
        ThreadPoolExecutor pool = pool(1);
        for (long timeoutMillis : new long[]{0L, 5_000L}) {
            for (boolean inlineSafe : new boolean[]{false, true}) {
                long mark = MatchIndeterminacy.mark();
                boolean result = MatchingTimeoutExecutor.callRegexWithTimeout(pool, text -> {
                    throw new StackOverflowError();
                }, "request data", timeoutMillis, null, inlineSafe);

                assertThat("timeout " + timeoutMillis + " inlineSafe " + inlineSafe, result, is(false));
                assertThat("timeout " + timeoutMillis + " inlineSafe " + inlineSafe, MatchIndeterminacy.since(mark), is(true));
            }
        }
    }

    @Test
    public void regexOutsideMatchingIsStoppedAtTheTimeoutWithoutRecordingAnUndecidedMatch() {
        ThreadPoolExecutor pool = pool(1);
        long mark = MatchIndeterminacy.mark();
        long start = System.nanoTime();
        String result = MatchingTimeoutExecutor.applyRegexWithTimeout(pool, 50L, "template", Pattern.compile("[a-z]+"), "request data",
            text -> readForever(text) ? "match" : "no match", "timed out");

        assertThat(result, is("timed out"));
        assertThat(millisSince(start), lessThan(2_000L));
        assertThat("work outside request matching does not make a match undecided", MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void regexOutsideMatchingKeepsItsResultAndItsExceptions() {
        ThreadPoolExecutor pool = pool(1);
        Pattern pattern = Pattern.compile("[0-9]+");
        assertThat(MatchingTimeoutExecutor.applyRegexWithTimeout(pool, 5_000L, "template", pattern, "a1b22",
            text -> pattern.matcher(text).replaceAll("#"), "timed out"), is("a#b#"));
        try {
            MatchingTimeoutExecutor.applyRegexWithTimeout(pool, 5_000L, "template", pattern, "a1",
                text -> pattern.matcher(text).replaceAll("$9"), "timed out");
            fail("an invalid group reference in the replacement should still be reported");
        } catch (IndexOutOfBoundsException expected) {
            // the function's own failure reaches the caller, as it did before the timeout
        }
    }

    // ----- timeout warnings are coalesced per pattern ------------------------------------------------

    @Test
    public void aLoggedPatternShowsOnlyItsStartAndLength() {
        String longPattern = "x".repeat(10_000);

        assertThat(MatchingTimeoutExecutor.abbreviatePattern("([a-z]+)"), is("([a-z]+)"));
        assertThat(MatchingTimeoutExecutor.abbreviatePattern(longPattern),
            is("x".repeat(MatchingTimeoutExecutor.MAX_LOGGED_PATTERN_LENGTH) + "...(10000 chars)"));
    }

    @Test
    public void warningLimiterAdmitsOneWarningPerKeyPerIntervalAndCountsTheRest() throws Exception {
        MatchingTimeoutExecutor.WarningLimiter limiter = new MatchingTimeoutExecutor.WarningLimiter(TimeUnit.MILLISECONDS.toNanos(200), 2);

        assertThat("the first warning for a key is logged", limiter.admit("one"), is(0L));
        assertThat("a repeat within the interval is held back", limiter.admit("one"), is(-1L));
        assertThat(limiter.admit("one"), is(-1L));
        assertThat("another key has its own interval", limiter.admit("two"), is(0L));

        Thread.sleep(250);
        assertThat("after the interval the next warning is logged with the count held back", limiter.admit("one"), is(2L));
        assertThat(limiter.admit("one"), is(-1L));

        assertThat("past the key bound the limiter starts again rather than grow", limiter.admit("three"), is(0L));
    }

    private static List<String> findAll(Matcher matcher) {
        List<String> found = new ArrayList<>();
        while (matcher.find()) {
            StringBuilder groups = new StringBuilder(matcher.start() + ":" + matcher.group());
            for (int g = 1; g <= matcher.groupCount(); g++) {
                groups.append('|').append(matcher.group(g));
            }
            found.add(groups.toString());
        }
        return found;
    }
}
