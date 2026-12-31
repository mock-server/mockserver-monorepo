package org.mockserver.cache;

import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.slf4j.event.Level;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MINUTES;

/**
 * The budgets of the caches of parsed OpenAPI specs and compiled JSON Schemas, as a share of the maximum heap set by
 * {@code openAPICacheHeapPercentage}, and the WARN each logs when a key is added while what it keeps is over its
 * budget: at most once for each key, and at most once every five minutes for each cache.
 */
public final class HeapShare {

    private static final MockServerLogger LOGGER = new MockServerLogger(HeapShare.class);
    private static final long MB = 1024 * 1024;
    private static final long WARNING_INTERVAL_MILLIS = MINUTES.toMillis(5);

    // the value of openAPICacheHeapPercentage the last server applied, or NaN to read the static store
    private static volatile double appliedPercentage = Double.NaN;

    private HeapShare() {
    }

    /**
     * Sets the share of the heap the caches should fit in, as each server does when it is built or reconfigured; the
     * caches are shared by every server in the JVM, so the last value applied wins.
     */
    public static void apply(double percentage) {
        appliedPercentage = percentage;
    }

    private static double percentage() {
        double percentage = appliedPercentage;
        return Double.isNaN(percentage) ? ConfigurationProperties.openAPICacheHeapPercentage() : percentage;
    }

    /**
     * @return the bytes the cached spec parses should fit in
     */
    public static long specCacheBytes() {
        return bytes(percentage());
    }

    /**
     * @return the bytes each cache of compiled JSON Schemas should fit in, a quarter of the spec cache's
     */
    public static long compiledSchemaCacheBytes() {
        return bytes(percentage() / 4);
    }

    /**
     * @return {@code percentage} of the maximum heap, in bytes, and at least 1
     */
    static long bytes(double percentage) {
        return Math.max(1, (long) (Runtime.getRuntime().maxMemory() * percentage / 100));
    }

    /**
     * @param cached   what the cache keeps, such as "cached OpenAPI spec parses"
     * @param describe what a key names, for the WARN
     */
    public static <K> WeightedLRUCache.OverBudget<K> warning(String cached, Function<? super K, String> describe) {
        AtomicLong nextWarningAt = new AtomicLong(Long.MIN_VALUE);
        return (key, totalWeight, maxWeight) -> {
            long now = System.currentTimeMillis();
            long next = nextWarningAt.get();
            if (now >= next && nextWarningAt.compareAndSet(next, now + WARNING_INTERVAL_MILLIS) && LOGGER.isEnabledForInstance(Level.WARN)) {
                LOGGER.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.WARN)
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("the {} hold about {} MB after adding {}, more than the {} MB openAPICacheHeapPercentage allows of the {} MB maximum heap;"
                            + " those used in the last 30 minutes are kept so they are not built again for each request, but the heap may run short:"
                            + " raise the maximum heap (a spec the size of GitHub's REST API needs about 1 GB) or openAPICacheHeapPercentage")
                        .setArguments(cached, totalWeight / MB, describe.apply(key), maxWeight / MB, Runtime.getRuntime().maxMemory() / MB)
                );
            }
        };
    }
}
