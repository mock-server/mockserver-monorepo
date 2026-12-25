package org.mockserver.metrics;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounds the distinct values one metric label can take, so a label fed by request or user data
 * cannot grow the number of series without limit. The first {@code maxValues} distinct values keep
 * their own label; after that, a value not already admitted is reported as {@link #OTHER}. A value
 * longer than {@link #MAX_VALUE_LENGTH} characters is always reported as {@link #OTHER}. Values passed
 * to the constructor are always admitted and do not count towards {@code maxValues}.
 * <p>
 * An admitted value is returned as the same instance and looked up without allocating.
 */
public final class BoundedLabelValues {

    public static final String OTHER = "_other";
    public static final int MAX_VALUE_LENGTH = 256;

    private final int maxValues;
    private final String[] alwaysAdmitted;
    private final Set<String> admitted = ConcurrentHashMap.newKeySet();
    private final AtomicInteger admittedCount = new AtomicInteger();

    public BoundedLabelValues(int maxValues, String... alwaysAdmitted) {
        this.maxValues = maxValues;
        this.alwaysAdmitted = alwaysAdmitted.clone();
        admitted.addAll(Set.of(this.alwaysAdmitted));
    }

    /**
     * @param value a non-null label value
     * @return {@code value} if it is admitted (or can still be), otherwise {@link #OTHER}
     */
    public String label(String value) {
        if (value.length() > MAX_VALUE_LENGTH) {
            return OTHER;
        }
        if (admitted.contains(value)) {
            return value;
        }
        // reserve a slot by CAS so concurrent first sightings cannot overshoot the cap
        int count;
        do {
            count = admittedCount.get();
            if (count >= maxValues) {
                return admitted.contains(value) ? value : OTHER;
            }
        } while (!admittedCount.compareAndSet(count, count + 1));
        if (!admitted.add(value)) {
            // another thread admitted the same value concurrently; give the slot back
            admittedCount.decrementAndGet();
        }
        return value;
    }

    /**
     * The number of values admitted beyond those always admitted.
     */
    public int admittedCount() {
        return admittedCount.get();
    }

    void clear() {
        admitted.clear();
        admitted.addAll(Set.of(alwaysAdmitted));
        admittedCount.set(0);
    }
}
