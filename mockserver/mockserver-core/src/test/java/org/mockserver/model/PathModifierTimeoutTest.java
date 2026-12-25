package org.mockserver.model;

import org.junit.Test;
import org.mockserver.configuration.Configuration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * A forward path modifier's regex runs under the regex matching timeout: one that exceeds it is
 * stopped and the path is left unchanged.
 */
public class PathModifierTimeoutTest {

    // a plain linear search over this many characters takes well over a millisecond
    private static final String LONG_PATH = "/" + "a".repeat(1 << 24) + "z";

    @Test
    public void shouldLeaveThePathUnchangedWhenTheRegexExceedsTheMatchingTimeout() {
        PathModifier modifier = new PathModifier().withRegex("[z]").withSubstitution("y");

        assertThat("control: with no timeout the path is rewritten", modifier.update(LONG_PATH, 0L).endsWith("ay"), is(true));
        assertThat("a regex that exceeds the timeout leaves the path unchanged", modifier.update(LONG_PATH, 1L), sameInstance(LONG_PATH));
    }

    @Test
    public void shouldApplyTheGivenTimeoutWhenARequestIsUpdated() {
        HttpRequestModifier modifier = new HttpRequestModifier().withPath("[z]", "y");

        assertThat("control: with no timeout the path is rewritten", HttpRequest.request(LONG_PATH).update(null, modifier, 0L).getPath().getValue().endsWith("ay"), is(true));
        assertThat("a regex that exceeds the timeout leaves the path unchanged", HttpRequest.request(LONG_PATH).update(null, modifier, 1L).getPath().getValue(), is(LONG_PATH));
    }

    @Test
    public void shouldApplyTheTimeoutSetOnTheConfigurationInstance() {
        PathModifier pathModifier = new PathModifier().withRegex("[z]").withSubstitution("y");
        HttpRequestModifier requestModifier = new HttpRequestModifier().withPath("[z]", "y");

        assertThat("control: with no instance timeout the path is rewritten", pathModifier.update(LONG_PATH, timeout(0L)).endsWith("ay"), is(true));
        assertThat("an instance timeout the regex exceeds leaves the path unchanged", pathModifier.update(LONG_PATH, timeout(1L)), sameInstance(LONG_PATH));
        assertThat("control: with no instance timeout the request path is rewritten", HttpRequest.request(LONG_PATH).update(null, requestModifier, timeout(0L)).getPath().getValue().endsWith("ay"), is(true));
        assertThat("an instance timeout the regex exceeds leaves the request path unchanged", HttpRequest.request(LONG_PATH).update(null, requestModifier, timeout(1L)).getPath().getValue(), is(LONG_PATH));
    }

    private static Configuration timeout(long millis) {
        return configuration().regexMatchingTimeoutMillis(millis);
    }

    @Test
    public void shouldRewriteAnOrdinaryPathAsBefore() {
        assertThat(new PathModifier().withRegex("^/api").withSubstitution("/v2").update("/api/users"), is("/v2/users"));
        assertThat(new PathModifier().withRegex("/users").update("/api/users"), is("/api"));
    }
}
