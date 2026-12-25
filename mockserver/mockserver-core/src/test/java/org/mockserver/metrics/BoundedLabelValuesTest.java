package org.mockserver.metrics;

import org.junit.Test;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.core.Is.is;

public class BoundedLabelValuesTest {

    @Test
    public void admitsValuesUpToTheCapThenReportsOther() {
        BoundedLabelValues labels = new BoundedLabelValues(2);

        assertThat(labels.label("a"), is("a"));
        assertThat(labels.label("b"), is("b"));
        assertThat(labels.label("c"), is(BoundedLabelValues.OTHER));
        // values admitted before the cap keep their label
        assertThat(labels.label("a"), is("a"));
        assertThat(labels.admittedCount(), is(2));
    }

    @Test
    public void alwaysAdmittedValuesDoNotCountTowardsTheCap() {
        BoundedLabelValues labels = new BoundedLabelValues(1, "GET", "POST");

        assertThat(labels.label("PURGE"), is("PURGE"));
        assertThat(labels.label("BREW"), is(BoundedLabelValues.OTHER));
        assertThat(labels.label("GET"), is("GET"));
        assertThat(labels.label("POST"), is("POST"));
        assertThat(labels.admittedCount(), is(1));
    }

    @Test
    public void overlongValueIsReportedAsOtherWithoutUsingASlot() {
        BoundedLabelValues labels = new BoundedLabelValues(5);

        assertThat(labels.label("x".repeat(BoundedLabelValues.MAX_VALUE_LENGTH + 1)), is(BoundedLabelValues.OTHER));
        assertThat(labels.label("x".repeat(BoundedLabelValues.MAX_VALUE_LENGTH)), is("x".repeat(BoundedLabelValues.MAX_VALUE_LENGTH)));
        assertThat(labels.admittedCount(), is(1));
    }

    @Test
    public void returnsTheSameInstanceForAnAdmittedValue() {
        BoundedLabelValues labels = new BoundedLabelValues(5);
        String value = "model";

        assertThat(labels.label(value), sameInstance(value));
    }

    @Test
    public void clearForgetsAdmittedValuesButKeepsAlwaysAdmittedOnes() {
        BoundedLabelValues labels = new BoundedLabelValues(1, "GET");
        labels.label("a");

        labels.clear();

        assertThat(labels.admittedCount(), is(0));
        assertThat(labels.label("b"), is("b"));
        assertThat(labels.label("GET"), is("GET"));
    }

    @Test
    public void concurrentFirstSightingsNeverExceedTheCap() throws Exception {
        int cap = 50;
        BoundedLabelValues labels = new BoundedLabelValues(cap);
        Set<String> seen = ConcurrentHashMap.newKeySet();
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int t = 0; t < threads; t++) {
                executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 1000; i++) {
                        // every thread races on the same values, so duplicates must give their slot back
                        seen.add(labels.label("v" + i));
                    }
                    return null;
                });
            }
            start.countDown();
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(30, TimeUnit.SECONDS), is(true));
        }

        assertThat(labels.admittedCount(), lessThanOrEqualTo(cap));
        assertThat(seen.size(), is(labels.admittedCount() + 1));
    }
}
