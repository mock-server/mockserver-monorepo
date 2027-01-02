package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * With {@code redactSecretsInLog} on, the did-not-match entry's differences are shown through a mask made only once a
 * field has a difference to show, so a match logged at INFO allocates what it does with the setting off.
 */
public class MaskedBecauseCostTest {

    private static final int OPERATIONS = 20_000;
    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 3;
    private static volatile boolean sink;

    @Test
    public void shouldAllocateNothingMoreForAMatchWithRedactSecretsInLogOn() {
        assumeC1Only("a logged match with redactSecretsInLog on against off");
        long off = perMatch(false);
        long on = perMatch(true);
        assertThat("bytes per logged match with redactSecretsInLog on (" + on + ") beyond off (" + off + ")", Math.max(0, on - off), lessThan(8L));
    }

    private long perMatch(boolean redact) {
        Configuration configuration = configuration().logLevel(Level.INFO).disableSystemOut(true).redactSecretsInLog(redact).fixtureBodyRedactFields("password");
        MockServerLogger stateLogger = new MockServerLogger(configuration, MaskedBecauseCostTest.class);
        Scheduler scheduler = new Scheduler(configuration, stateLogger, true);
        HttpState httpState = new HttpState(configuration, stateLogger, scheduler);
        try {
            HttpRequestPropertiesMatcher matcher = new HttpRequestPropertiesMatcher(configuration, new MockServerLogger(configuration, httpState));
            matcher.update(new Expectation(request("/login").withMethod("POST")).thenRespond(response()));
            HttpRequest matching = request("/login").withMethod("POST");
            assertThat(matcher.matches(null, matching), is(true));
            matches(matcher, matching);
            long least = Long.MAX_VALUE;
            for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
                long before = allocatedBytes();
                matches(matcher, matching);
                least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
            }
            return least;
        } finally {
            httpState.stop();
            scheduler.shutdown();
        }
    }

    private static void matches(HttpRequestPropertiesMatcher matcher, HttpRequest request) {
        boolean result = true;
        for (int i = 0; i < OPERATIONS; i++) {
            result &= matcher.matches(null, request);
        }
        sink = result;
    }
}
