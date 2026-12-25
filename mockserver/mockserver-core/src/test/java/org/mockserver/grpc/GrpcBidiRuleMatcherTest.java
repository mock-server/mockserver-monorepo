package org.mockserver.grpc;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.model.NottableString;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.GrpcBidiRule.grpcBidiRule;

public class GrpcBidiRuleMatcherTest {

    // a plain linear match over this many characters takes well over a millisecond
    private static final String LONG_MESSAGE = "{\"text\":\"" + "a".repeat(1 << 24) + "\"}";

    @Test
    public void shouldMatchExactlyThenByRegexWithNegation() {
        assertThat(GrpcBidiRuleMatcher.matches(grpcBidiRule("{\"a\":1}"), "{\"a\":1}"), is(true));
        assertThat(GrpcBidiRuleMatcher.matches(grpcBidiRule(".*\"name\"\\s*:\\s*\"(alice|bob)\".*"), "{\n  \"name\": \"bob\"\n}"), is(true));
        assertThat(GrpcBidiRuleMatcher.matches(grpcBidiRule(".*\"name\".*"), "{\"other\": 1}"), is(false));
        assertThat(GrpcBidiRuleMatcher.matches(grpcBidiRule().withMatchJson(NottableString.not(".*\"name\".*")), "{\"other\": 1}"), is(true));
        assertThat(GrpcBidiRuleMatcher.matches(grpcBidiRule("[unclosed"), "{}"), is(false));
    }

    @Test
    public void shouldStopARegexThatExceedsTheMatchingTimeoutFromTheConfiguration() {
        String pattern = "\\{\"text\":\"(a+)\"\\}";

        assertThat("control: with no timeout the regex matches",
            GrpcBidiRuleMatcher.matches(grpcBidiRule(pattern), LONG_MESSAGE, Configuration.configuration().regexMatchingTimeoutMillis(0L)), is(true));
        assertThat("a regex that exceeds the configured timeout is stopped and does not match",
            GrpcBidiRuleMatcher.matches(grpcBidiRule(pattern), LONG_MESSAGE, Configuration.configuration().regexMatchingTimeoutMillis(1L)), is(false));
    }

    @Test
    public void shouldNotMatchANegatedRegexThatExceedsTheMatchingTimeout() {
        // the regex does not match this message, so its negation matches when the regex is decided
        String pattern = "\\{\"text\":\"(a+)\"\\}";
        String nonMatching = LONG_MESSAGE + " ";

        assertThat("control: with no timeout the negated regex matches",
            GrpcBidiRuleMatcher.matches(grpcBidiRule().withMatchJson(NottableString.not(pattern)), nonMatching, Configuration.configuration().regexMatchingTimeoutMillis(0L)), is(true));
        assertThat("a negated regex that exceeds the timeout is a non-match, not inverted into a match",
            GrpcBidiRuleMatcher.matches(grpcBidiRule().withMatchJson(NottableString.not(pattern)), nonMatching, Configuration.configuration().regexMatchingTimeoutMillis(1L)), is(false));
    }
}
