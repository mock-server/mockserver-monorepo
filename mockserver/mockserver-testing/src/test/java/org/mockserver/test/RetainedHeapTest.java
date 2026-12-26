package org.mockserver.test;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

public class RetainedHeapTest {

    private static final int SIXTEEN_KILOBYTES = 16 * 1024;
    private static final int COPIES = 1024;

    @Test
    public void shouldMeasureTheHeapEachCopyRetains() {
        long perInstance = RetainedHeap.measurePerInstance(index -> new byte[SIXTEEN_KILOBYTES], COPIES);

        assertThat(perInstance, allOf(
            greaterThanOrEqualTo((long) (SIXTEEN_KILOBYTES * 0.9)),
            lessThanOrEqualTo((long) (SIXTEEN_KILOBYTES * 1.1))
        ));
    }

    @Test
    public void shouldMeasureLittleForASharedInstance() {
        byte[] shared = new byte[SIXTEEN_KILOBYTES];

        long perInstance = RetainedHeap.measurePerInstance(index -> shared, COPIES);

        assertThat(perInstance, lessThan((long) SIXTEEN_KILOBYTES / 10));
    }

    @Test
    public void shouldPassWhenTheEstimateCoversTheMeasuredSize() {
        RetainedHeap.assertEstimateCovers("exact", 1000, 1000, 0.8);
        RetainedHeap.assertEstimateCovers("within tolerance", 800, 1000, 0.8);
    }

    @Test
    public void shouldFailWhenTheEstimateIsFarBelowTheMeasuredSize() {
        AssertionError error = assertThrows(AssertionError.class,
            () -> RetainedHeap.assertEstimateCovers("query parameters", 512, 1_417_837, 0.8));

        assertThat(error.getMessage(), allOf(
            containsString("query parameters"),
            containsString("estimated 512 bytes"),
            containsString("measured 1417837 bytes")
        ));
    }

    @Test
    public void shouldMeasureWhatEachRunLeavesReachable() {
        List<byte[]> kept = new ArrayList<>();

        long perRun = RetainedHeap.measureLeftBehindPerRun(index -> kept.add(new byte[SIXTEEN_KILOBYTES]), COPIES);

        assertThat(perRun, allOf(
            greaterThanOrEqualTo((long) (SIXTEEN_KILOBYTES * 0.9)),
            lessThanOrEqualTo((long) (SIXTEEN_KILOBYTES * 1.1))
        ));
        assertThat(kept.size(), is(COPIES));
    }

    @Test
    public void shouldMeasureLittleForARunThatKeepsNothing() {
        long perRun = RetainedHeap.measureLeftBehindPerRun(index -> {
            byte[] dropped = new byte[SIXTEEN_KILOBYTES];
            dropped[index % SIXTEEN_KILOBYTES] = 1;
        }, COPIES);

        assertThat(perRun, lessThan((long) SIXTEEN_KILOBYTES / 10));
    }

    @Test
    public void shouldRejectFewerThanOneRun() {
        assertThrows(IllegalArgumentException.class, () -> RetainedHeap.measureLeftBehindPerRun(index -> {
        }, 0));
    }

    @Test
    public void shouldRejectFewerThanOneCopy() {
        assertThrows(IllegalArgumentException.class, () -> RetainedHeap.measurePerInstance(index -> new Object(), 0));
    }
}
