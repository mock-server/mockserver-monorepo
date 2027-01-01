package org.mockserver.openapi;

import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * The CPU time loading one spec may use on the thread loading it, {@link OpenAPIExpansionLimits#loadCpuSeconds},
 * checked where resolution already counts its work. Reading the thread's CPU clock costs far more than a check, so it
 * is read only after {@link #CHECKS_PER_WALL_READ} checks and {@link #READ_INTERVAL_NANOS} of wall time since its last
 * read; wall time only decides when to look, so a busy machine or a GC pause never refuses a spec.
 *
 * <p>Where the JVM cannot measure a thread's CPU time the limit does not apply, and a WARN says so once.</p>
 */
final class OpenAPILoadCpuLimit {

    static final int CHECKS_PER_WALL_READ = 16;
    static final long READ_INTERVAL_NANOS = MILLISECONDS.toNanos(10);
    private static final AtomicBoolean REPORTED_UNMEASURABLE = new AtomicBoolean();

    interface Clock {
        /**
         * @return the CPU time the current thread has used, or a negative number when it cannot be measured
         */
        long cpuNanos();

        long wallNanos();
    }

    private static final Clock THREAD_CPU = new Clock() {
        private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();

        @Override
        public long cpuNanos() {
            try {
                return threads.isCurrentThreadCpuTimeSupported() ? threads.getCurrentThreadCpuTime() : -1;
            } catch (UnsupportedOperationException unsupported) {
                return -1;
            }
        }

        @Override
        public long wallNanos() {
            return System.nanoTime();
        }
    };
    // a test's clock, used in place of the thread's by loads on the thread that set it
    static final ThreadLocal<Clock> TEST_CLOCK = new ThreadLocal<>();

    private final Clock clock;
    private final long seconds;
    private final long limitNanos;
    private long start;
    private boolean off;
    private boolean passed;
    private int checksUntilWallRead = CHECKS_PER_WALL_READ;
    private long lastRead;

    private OpenAPILoadCpuLimit(long seconds) {
        Clock test = TEST_CLOCK.get();
        this.clock = test != null ? test : THREAD_CPU;
        this.seconds = seconds;
        this.limitNanos = seconds > 0 ? SECONDS.toNanos(seconds) : 0;
        this.off = limitNanos == 0;
        if (!off) {
            lastRead = clock.wallNanos();
            start = clock.cpuNanos();
            if (start < 0) {
                unmeasurable();
            }
        }
    }

    static OpenAPILoadCpuLimit start(long seconds) {
        return new OpenAPILoadCpuLimit(seconds);
    }

    /**
     * @return whether the load has used more CPU time than it may, as last read; the clock is read only now and then
     */
    boolean passed() {
        if (off || passed || --checksUntilWallRead > 0) {
            return passed;
        }
        checksUntilWallRead = CHECKS_PER_WALL_READ;
        long now = clock.wallNanos();
        return now - lastRead >= READ_INTERVAL_NANOS ? read(now) : passed;
    }

    /**
     * @return whether the load has used more CPU time than it may, reading the clock now, before a step that can take
     * long by itself
     */
    boolean passedNow() {
        if (off || passed) {
            return passed;
        }
        checksUntilWallRead = CHECKS_PER_WALL_READ;
        return read(clock.wallNanos());
    }

    private boolean read(long now) {
        lastRead = now;
        long used = clock.cpuNanos();
        if (used < 0) {
            unmeasurable();
            return false;
        }
        passed = used - start > limitNanos;
        return passed;
    }

    private void unmeasurable() {
        off = true;
        if (REPORTED_UNMEASURABLE.compareAndSet(false, true)) {
            LoggerFactory.getLogger(OpenAPILoadCpuLimit.class).warn("this JVM cannot measure the CPU time of a thread, so maxOpenAPILoadCpuSeconds does not limit how long an OpenAPI spec takes to load");
        }
    }

    OpenAPISpecTooLargeException refusal() {
        return new OutOfCpuTime(seconds);
    }

    /** The refusal of a load that used more CPU time than {@code seconds} allowed. */
    static final class OutOfCpuTime extends OpenAPISpecTooLargeException {
        private static final long serialVersionUID = 1L;
        final long seconds;

        OutOfCpuTime(long seconds) {
            super("loading it used more than maxOpenAPILoadCpuSeconds (" + seconds + ") seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it");
            this.seconds = seconds;
        }
    }
}
