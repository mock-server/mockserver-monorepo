package org.mockserver.test;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Measures the heap a structure really retains, so a test can check a byte-budget estimate (such as
 * {@code LogEntry.estimatedHeapSize()} or {@code Expectation.estimatedHeapSize()}) against it instead of
 * only asserting that the estimate grows.
 * <p>
 * The measurement is a used-heap delta after garbage collection, so it is only meaningful when nothing
 * else allocates in the JVM at the same time. Run tests that use it single-threaded: in
 * {@code mockserver-core} that means the {@code sequential-tests} surefire execution.
 * <p>
 * Under G1 an object of half a region or more is humongous and is counted in whole regions, and regions
 * are 1 to 32 MiB depending on the heap size, so keep each measured object well below 512 KiB.
 */
public final class RetainedHeap {

    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final int MAX_GC_ROUNDS = 10;

    private RetainedHeap() {
    }

    /**
     * Builds {@code copies} instances with {@code factory} (given the index of each copy, so it can make
     * each one distinct), keeps them all reachable, and returns the average heap each retains.
     * Use enough copies that the total is many megabytes, so collector noise is small beside it.
     */
    public static long measurePerInstance(IntFunction<?> factory, int copies) {
        if (copies < 1) {
            throw new IllegalArgumentException("copies must be at least 1 but was " + copies);
        }
        long before = settledUsedHeap();
        List<Object> retained = new ArrayList<>(copies);
        for (int i = 0; i < copies; i++) {
            retained.add(factory.apply(i));
        }
        long after = settledUsedHeap();
        Reference.reachabilityFence(retained);
        return Math.max(0, after - before) / copies;
    }

    /**
     * Runs {@code work} {@code runs} times (given the index of each run, so it can make each one distinct),
     * keeping nothing it returns, and returns the average heap each run leaves reachable afterwards, such
     * as entries it added to a static cache. Use enough runs that the total is many megabytes.
     */
    public static long measureLeftBehindPerRun(IntConsumer work, int runs) {
        if (runs < 1) {
            throw new IllegalArgumentException("runs must be at least 1 but was " + runs);
        }
        long before = settledUsedHeap();
        for (int i = 0; i < runs; i++) {
            work.accept(i);
        }
        long after = settledUsedHeap();
        return Math.max(0, after - before) / runs;
    }

    /**
     * Fails unless {@code estimatedBytes} is at least {@code minimumRatio} of {@code measuredBytes}, which
     * is the property a byte budget relies on: an estimate far below the real size lets the budget hold
     * many times its limit.
     */
    public static void assertEstimateCovers(String description, long estimatedBytes, long measuredBytes, double minimumRatio) {
        if (estimatedBytes < minimumRatio * measuredBytes) {
            throw new AssertionError(description + ": estimated " + estimatedBytes + " bytes but measured "
                + measuredBytes + " bytes retained, below the required " + minimumRatio + " of the measured size");
        }
    }

    private static long settledUsedHeap() {
        long previous = Long.MAX_VALUE;
        long used = usedAfterCollection();
        for (int round = 1; round < MAX_GC_ROUNDS && Math.abs(previous - used) > used / 200; round++) {
            previous = used;
            used = usedAfterCollection();
        }
        return used;
    }

    private static long usedAfterCollection() {
        WeakReference<Object> sentinel = new WeakReference<>(new Object());
        long deadline = System.nanoTime() + 2_000_000_000L;
        do {
            System.gc();
            if (sentinel.get() == null) {
                break;
            }
            Thread.onSpinWait();
        } while (System.nanoTime() < deadline);
        return MEMORY.getHeapMemoryUsage().getUsed();
    }
}
