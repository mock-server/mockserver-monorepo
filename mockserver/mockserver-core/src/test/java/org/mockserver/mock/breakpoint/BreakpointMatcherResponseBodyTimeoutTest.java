package org.mockserver.mock.breakpoint;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpResponse;

import java.util.EnumSet;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A breakpoint's {@code responseBodyContains} regex runs under the regex matching timeout: one that
 * exceeds it is stopped and the condition does not match, so the exchange is not paused.
 */
public class BreakpointMatcherResponseBodyTimeoutTest {

    // a plain linear search over this many characters takes well over a millisecond
    private static final HttpResponse LONG_BODY_RESPONSE = response().withBody("a".repeat(1 << 24) + "z");

    @Test
    public void shouldNotMatchWhenTheBodyRegexExceedsTheMatchingTimeout() {
        BreakpointMatcher breakpoint = new BreakpointMatcher("id", request("/x"), EnumSet.of(BreakpointPhase.RESPONSE), null,
            null, null, null, null, "[z]");

        assertThat("control: with no timeout the body condition matches", breakpoint.responseConditionMatches(LONG_BODY_RESPONSE, 0L), is(true));
        assertThat("a body regex that exceeds the timeout does not match", breakpoint.responseConditionMatches(LONG_BODY_RESPONSE, 1L), is(false));
    }

    @Test
    public void shouldUseTheTimeoutOfTheConfigurationItWasRegisteredUnder() {
        assertThat("control: registered with no timeout the breakpoint pauses", registeredWithRegexTimeout(0L), is(true));
        assertThat("registered with a timeout the body regex that exceeds it does not pause", registeredWithRegexTimeout(1L), is(false));
    }

    private static boolean registeredWithRegexTimeout(long regexMatchingTimeoutMillis) {
        Configuration configuration = Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        BreakpointMatcherRegistry registry = new BreakpointMatcherRegistry();
        registry.register(request("/x"), EnumSet.of(BreakpointPhase.RESPONSE), "client", null, null, null, "[z]",
            configuration, new MockServerLogger(configuration, BreakpointMatcherResponseBodyTimeoutTest.class));
        return registry.findResponseMatch(request("/x"), LONG_BODY_RESPONSE, BreakpointPhase.RESPONSE) != null;
    }

    @Test
    public void shouldMatchAnOrdinaryBodyAsBefore() {
        BreakpointMatcher breakpoint = new BreakpointMatcher("id", request("/x"), EnumSet.of(BreakpointPhase.RESPONSE), null,
            null, null, null, null, "quota.*exceeded");

        assertThat(breakpoint.responseConditionMatches(response().withBody("{\"error\":\"quota was exceeded\"}")), is(true));
        assertThat(breakpoint.responseConditionMatches(response().withBody("{\"ok\":true}")), is(false));
    }
}
