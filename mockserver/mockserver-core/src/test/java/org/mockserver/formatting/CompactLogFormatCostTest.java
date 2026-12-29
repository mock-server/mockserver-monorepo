package org.mockserver.formatting;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * The compact log form of a value ({@code compactLogFormat}) copies nothing when the value holds no control character,
 * and for any value allocates in proportion to the characters it keeps, never to the value's length: a large body
 * logged as a compact argument costs no more than a short one. Checked in the {@code allocation-tests-without-c2}
 * execution.
 */
public class CompactLogFormatCostTest {

    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 3;
    private static volatile Object sink;

    @Test
    public void shouldNotAllocateForTheCompactFormOfAValueWithNoControlCharacter() {
        String value = "/some/path?q=café {\"json\": true}";

        long perCall = leastBytesPerCall(value, 200_000);

        assumeC1Only("the bytes of a compact log argument");
        assertThat("bytes per compact form of a clean value (" + perCall + ")", perCall, lessThan(8L));
    }

    @Test
    public void shouldAllocateForTheCompactFormOfALargeValueOnlyWhatTheCutKeeps() {
        String small = controlHeavy(1_000);
        String large = controlHeavy(1_000_000);

        long smallPerCall = leastBytesPerCall(small, 2_000);
        long largePerCall = leastBytesPerCall(large, 2_000);

        assumeC1Only("the bytes of a compact log argument");
        assertThat("bytes per compact form of a 1,000,000 character value (" + largePerCall + ")", largePerCall, lessThan(4_096L));
        assertThat("bytes per compact form grow with the value: " + smallPerCall + " for 1,000 characters, " + largePerCall + " for 1,000,000",
            largePerCall - smallPerCall, lessThan(64L));
    }

    // every other character a C1 control, so the escaped form is about four times the value, ending in a line break
    private static String controlHeavy(int length) {
        StringBuilder value = new StringBuilder(length + 1);
        for (int i = 0; i < length; i++) {
            value.append(i % 2 == 0 ? 'a' : '\u009b');
        }
        return value.append('\n').toString();
    }

    private static long leastBytesPerCall(String value, int operations) {
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            measure(value, operations);
        }
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            least = Math.min(least, measure(value, operations));
        }
        return least;
    }

    private static long measure(String value, int operations) {
        long start = allocatedBytes();
        for (int i = 0; i < operations; i++) {
            sink = StringFormatter.toCompactString(value);
        }
        return (allocatedBytes() - start) / operations;
    }
}
