package org.mockserver.matchers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mechanism proof (NOT a JMH benchmark) — a package-private verifier that
 * {@link MatchingTimeoutExecutor#callWithTimeout} really hands the match to the shared thread pool
 * on the default path and really bypasses it when the timeout is disabled. It lives in
 * {@code org.mockserver.matchers} (not {@code org.mockserver.benchmark}) precisely so it can read
 * the package-private {@link MatchingTimeoutExecutor#submittedTaskCount()} counter that the executor
 * documents as "exposed for tests"; the JMH benchmark reads that same counter through the
 * {@link #submittedTaskCount()} bridge below.
 *
 * <p>Two independent checks — a ratio between two arms that both take the same path would be
 * meaningless, so each arm is proven to take the path it claims:
 *
 * <ol>
 *   <li><b>Pool on/off the path.</b> A call with the default {@code timeoutMillis=5000} increments
 *       the submitted-task counter (the task went to the pool); a call with {@code timeoutMillis=0}
 *       does <em>not</em> (it ran inline on the calling thread via the {@code timeoutMillis <= 0}
 *       short-circuit at the top of {@code MatchingTimeoutExecutor.callWithTimeout}). This is the exact
 *       distinction the benchmark's POOL vs INLINE arms rely on.</li>
 *   <li><b>Saturation keeps the timeout.</b> The executor caps live evaluator threads at
 *       {@code max(64, availableProcessors*16)}. Launching {@code cap/2} simultaneous blocking
 *       submissions leaves the counter matching the submission count exactly (every one got a
 *       thread). With all {@code cap} threads blocked, further submissions wait for a free thread
 *       only until their own timeout, then return the timeout sentinel: none of them runs, none is
 *       counted, and none runs on the submitting thread.</li>
 * </ol>
 *
 * <p>Run it standalone (prints {@code PROOF: PASS} / {@code PROOF: FAIL} and exits non-zero on
 * failure):
 * <pre>java -cp "target/classes:$(cat target/classpath.txt)" org.mockserver.matchers.MatchingTimeoutHandoffProof</pre>
 */
public final class MatchingTimeoutHandoffProof {

    private MatchingTimeoutHandoffProof() {
    }

    /**
     * Bridge so the JMH benchmark (in {@code org.mockserver.benchmark}) can read the executor's
     * package-private submitted-task counter to report, per trial, whether the pool was actually
     * engaged (POOL arm) or bypassed (INLINE arm).
     */
    public static long submittedTaskCount() {
        return MatchingTimeoutExecutor.submittedTaskCount();
    }

    public static void main(String[] args) throws Exception {
        boolean ok = true;
        ok &= provePoolOnAndOffPath();
        ok &= proveSaturationKeepsTheTimeout();
        System.out.println(ok ? "PROOF: PASS" : "PROOF: FAIL");
        if (!ok) {
            System.exit(1);
        }
    }

    /**
     * Check 1: timeout=5000 submits to the pool; timeout=0 runs inline (no submission).
     */
    private static boolean provePoolOnAndOffPath() throws Exception {
        long before = MatchingTimeoutExecutor.submittedTaskCount();

        Boolean poolResult = MatchingTimeoutExecutor.callWithTimeout(() -> Boolean.TRUE, 5000L, Boolean.FALSE, null);
        long afterPool = MatchingTimeoutExecutor.submittedTaskCount();

        Boolean inlineResult = MatchingTimeoutExecutor.callWithTimeout(() -> Boolean.TRUE, 0L, Boolean.FALSE, null);
        long afterInline = MatchingTimeoutExecutor.submittedTaskCount();

        long poolDelta = afterPool - before;
        long inlineDelta = afterInline - afterPool;
        boolean pass = Boolean.TRUE.equals(poolResult)
            && Boolean.TRUE.equals(inlineResult)
            && poolDelta == 1
            && inlineDelta == 0;

        System.out.println("[g6:path] timeout=5000 submittedDelta=" + poolDelta + " (expected 1, pool engaged)"
            + " | timeout=0 submittedDelta=" + inlineDelta + " (expected 0, ran inline) -> "
            + (pass ? "PASS" : "FAIL"));
        return pass;
    }

    /**
     * Check 2: below the cap every submission gets a thread; above it the excess keeps its timeout
     * and never runs.
     */
    private static boolean proveSaturationKeepsTheTimeout() throws Exception {
        int cap = Math.max(64, Runtime.getRuntime().availableProcessors() * 16);

        // Below the cap: every submission must get a pool thread.
        CountDownLatch belowRelease = new CountDownLatch(1);
        long beforeBelow = MatchingTimeoutExecutor.submittedTaskCount();
        Thread[] belowThreads = occupy(cap / 2, belowRelease);
        long accepted = MatchingTimeoutExecutor.submittedTaskCount() - beforeBelow;
        belowRelease.countDown();
        join(belowThreads);
        boolean belowPass = accepted == cap / 2;
        System.out.println("[g6:sat] submitters=" + (cap / 2) + " cap=" + cap
            + " submittedToPool=" + accepted + " (expected all below cap) -> " + (belowPass ? "PASS" : "FAIL"));

        // At the cap: every thread blocked, so further submissions must time out without running.
        CountDownLatch release = new CountDownLatch(1);
        Thread[] blockers = occupy(cap, release);
        int extra = Math.max(16, cap / 4);
        AtomicInteger ran = new AtomicInteger();
        AtomicInteger timedOut = new AtomicInteger();
        long beforeExtra = MatchingTimeoutExecutor.submittedTaskCount();
        long start = System.nanoTime();
        Thread[] extras = new Thread[extra];
        for (int i = 0; i < extra; i++) {
            extras[i] = new Thread(() -> {
                try {
                    Boolean result = MatchingTimeoutExecutor.callWithTimeout(() -> {
                        ran.incrementAndGet();
                        return Boolean.TRUE;
                    }, 300L, Boolean.FALSE, null);
                    if (!result) {
                        timedOut.incrementAndGet();
                    }
                } catch (Exception e) {
                    // counted as neither ran nor timed out, so the check fails
                }
            }, "g6-sat-extra-" + i);
            extras[i].setDaemon(true);
            extras[i].start();
        }
        join(extras);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        long extraAccepted = MatchingTimeoutExecutor.submittedTaskCount() - beforeExtra;
        release.countDown();
        join(blockers);
        boolean abovePass = ran.get() == 0 && timedOut.get() == extra && extraAccepted == 0 && elapsedMs < 5_000L;
        System.out.println("[g6:sat] extra submitters=" + extra + " cap=" + cap + " ran=" + ran.get()
            + " timedOut=" + timedOut.get() + " submittedToPool=" + extraAccepted + " in " + elapsedMs + "ms"
            + " (expected all timed out, none ran) -> " + (abovePass ? "PASS" : "FAIL"));

        return belowPass && abovePass;
    }

    /**
     * Start {@code submitters} threads that each call {@code callWithTimeout} with a task that blocks
     * until {@code release}, and return once every task is running on a pool thread.
     */
    private static Thread[] occupy(int submitters, CountDownLatch release) throws InterruptedException {
        CountDownLatch allStarted = new CountDownLatch(submitters);
        Thread[] threads = new Thread[submitters];
        for (int i = 0; i < submitters; i++) {
            threads[i] = new Thread(() -> {
                try {
                    MatchingTimeoutExecutor.callWithTimeout(() -> {
                        allStarted.countDown();
                        release.await();
                        return Boolean.TRUE;
                    }, 60_000L, Boolean.FALSE, null);
                } catch (Exception ignored) {
                    // a blocker that cannot start leaves allStarted short, which fails the probe
                }
            }, "g6-sat-submitter-" + i);
            threads[i].setDaemon(true);
            threads[i].start();
        }
        if (!allStarted.await(30, TimeUnit.SECONDS)) {
            throw new IllegalStateException("g6 saturation probe: not all " + submitters + " tasks started");
        }
        return threads;
    }

    private static void join(Thread[] threads) throws InterruptedException {
        for (Thread t : threads) {
            t.join(TimeUnit.SECONDS.toMillis(30));
        }
    }
}
