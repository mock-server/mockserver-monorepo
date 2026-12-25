package org.mockserver.load;

import org.junit.Test;
import org.mockserver.model.HttpResponse;

import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.model.HttpResponse.response;

/**
 * Unit tests for the precompiled-pattern regex primitive of {@link LoadResponseExtractor}: it reuses a
 * pattern compiled in advance and is bounded by the given regex matching timeout. Pure (no global state).
 */
public class LoadResponseExtractorTest {

    @Test
    public void regexGroup1UsesTheCompiledPattern() {
        Pattern pattern = Pattern.compile("id=(\\d+)");

        assertThat(LoadResponseExtractor.regexGroup1(response().withBody("x id=42 y"), pattern, 1_000L), is("42"));
        assertThat(LoadResponseExtractor.regexGroup1(response().withBody("no match"), pattern, 1_000L), is(nullValue()));
        assertThat(LoadResponseExtractor.regexGroup1(response().withBody("id=7"), (Pattern) null, 1_000L), is(nullValue()));
        assertThat(LoadResponseExtractor.regexGroup1(null, pattern, 1_000L), is(nullValue()));
    }

    @Test
    public void aCompiledBodyRegexThatPassesTheTimeoutExtractsNothing() {
        // a plain linear scan over this many characters takes well over a millisecond
        String value = "a".repeat(1 << 22) + "z";
        HttpResponse res = response().withBody(value);
        Pattern pattern = Pattern.compile("(a*z)");

        assertThat("control: with no timeout the body regex extracts group 1", LoadResponseExtractor.regexGroup1(res, pattern, 0L), is(value));
        assertThat("a body regex that passes the timeout extracts nothing", LoadResponseExtractor.regexGroup1(res, pattern, 1L), is(nullValue()));
    }
}
