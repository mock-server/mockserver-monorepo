package org.mockserver.codec;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Parameter;
import org.mockserver.model.ParameterStyle;
import org.mockserver.model.Parameters;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * Form parameters are split under the form parameter limit on every match of a form body against a parameter
 * matcher, so the limit must add no allocation: a matcher with no parameter style costs only reading its own
 * entries, and a styled matcher costs what the unbounded split does.
 */
public class FormParameterSplitCostTest {

    private static final int OPERATIONS = 200_000;
    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 3;
    private static volatile boolean sink;

    private enum Arm {
        MATCHER_ENTRIES_ONLY,
        UNBOUNDED,
        BOUNDED
    }

    private final ExpandedParameterDecoder decoder = new ExpandedParameterDecoder(configuration(), new MockServerLogger(FormParameterSplitCostTest.class));
    private final Parameters body = decoder.retrieveFormParameters("a=1&b=2&c=3&d=4&e=5", false);
    private final Parameters delimitedBody = decoder.retrieveFormParameters("ids=1,2,3&x=y", false);

    @Test
    public void shouldCostOnlyReadingTheMatcherForAMatcherWithNoParameterStyle() {
        // C2 inlines the arms differently, so escape analysis can remove an object in one and keep it in another
        assumeC1Only("a form split's cost against reading the matcher's entries");
        Parameters matcher = new Parameters(new Parameter("a", "1"), new Parameter("b", "2"));
        warmUp(matcher, body);
        long matcherEntries = perOperation(matcher, body, Arm.MATCHER_ENTRIES_ONLY);
        long unbounded = perOperation(matcher, body, Arm.UNBOUNDED);
        long bounded = perOperation(matcher, body, Arm.BOUNDED);
        assertThat("bytes per unbounded split with no parameter style (" + unbounded + ") beyond reading the matcher's entries (" + matcherEntries + ")", Math.max(0, unbounded - matcherEntries), lessThan(8L));
        assertThat("bytes per form split with no parameter style (" + bounded + ") beyond reading the matcher's entries (" + matcherEntries + ")", Math.max(0, bounded - matcherEntries), lessThan(8L));
        assertThat(decoder.splitFormParameters(matcher, body, null), is(true));
    }

    @Test
    public void shouldAddNoAllocationForAParameterStyleNamingNoBodyParameter() {
        assertBoundedCostsWhatUnboundedDoes("a style naming no body parameter", new Parameters(new Parameter("a", "1"), new Parameter("ids", "1", "2").withStyle(ParameterStyle.FORM)), body);
    }

    @Test
    public void shouldAddNoAllocationForAParameterStyleThatSplitsABodyParameter() {
        assertBoundedCostsWhatUnboundedDoes("a style that splits a body parameter", new Parameters(new Parameter("ids", "1", "2", "3").withStyle(ParameterStyle.FORM)), delimitedBody);
    }

    private void assertBoundedCostsWhatUnboundedDoes(String description, Parameters matcher, Parameters body) {
        assumeC1Only("a form split's cost against the unbounded split");
        warmUp(matcher, body);
        long unbounded = perOperation(matcher, body, Arm.UNBOUNDED);
        long bounded = perOperation(matcher, body, Arm.BOUNDED);
        assertThat("bytes per form split with " + description + " (" + bounded + ") beyond the unbounded split (" + unbounded + ")", Math.max(0, bounded - unbounded), lessThan(8L));
        assertThat(decoder.splitFormParameters(matcher, body, null), is(true));
    }

    private void warmUp(Parameters matcher, Parameters body) {
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            for (Arm arm : Arm.values()) {
                perOperation(matcher, body, arm);
            }
        }
    }

    private long perOperation(Parameters matcher, Parameters body, Arm arm) {
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            boolean result = true;
            for (int i = 0; i < OPERATIONS; i++) {
                switch (arm) {
                    case MATCHER_ENTRIES_ONLY:
                        for (Parameter entry : matcher.getEntries()) {
                            result &= entry.getName().getParameterStyle() == null;
                        }
                        break;
                    case UNBOUNDED:
                        decoder.splitParameters(matcher, body);
                        break;
                    default:
                        result &= decoder.splitFormParameters(matcher, body, null);
                }
            }
            sink = result;
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }
}
