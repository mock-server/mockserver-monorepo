package org.mockserver.load;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.model.HttpResponse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpResponse.response;

/**
 * Unit tests for {@link LoadCheck} extraction (STATUS / HEADER / BODY_JSONPATH) and the comparator
 * semantics (string + numeric), independent of the orchestrator.
 */
public class LoadCheckTest {

    @Test
    public void regexChecksAndExtractorsUseTheGivenTimeout() {
        // a plain linear scan over this many characters takes well over a millisecond
        String value = "a".repeat(1 << 22) + "z";
        HttpResponse res = response().withStatusCode(200).withBody("{\"items\": [{\"name\": \"" + value + "\"}]}");
        LoadCheck matches = LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.items[0].name")
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("a*z");
        LoadCheck jsonPathRegex = LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.items[?(@.name =~ /a*z/)].name")
            .withComparator(LoadCheck.Comparator.EQUALS).withValue(value);

        assertThat("control: with no timeout the MATCHES check passes", matches.evaluate(res, 0L), is(true));
        assertThat("a MATCHES check that exceeds the timeout fails", matches.evaluate(res, 1L), is(false));
        assertThat("control: with no timeout the JSONPath regex filter selects the value", jsonPathRegex.evaluate(res, 0L), is(true));
        assertThat("a JSONPath regex filter that exceeds the timeout selects nothing", jsonPathRegex.evaluate(res, 1L), is(false));
        assertThat("control: with no timeout the body regex extracts group 1", LoadResponseExtractor.regexGroup1(res, "(a*z)", 0L), is(value));
        assertThat("a body regex that exceeds the timeout extracts nothing", LoadResponseExtractor.regexGroup1(res, "(a*z)", 1L), is((String) null));
    }

    @Test
    public void regexChecksAndExtractorsUseTheTimeoutSetOnTheConfigurationInstance() {
        String value = "a".repeat(1 << 22) + "z";
        HttpResponse res = response().withStatusCode(200).withBody("{\"items\": [{\"name\": \"" + value + "\"}]}");
        LoadCheck matches = LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.items[0].name")
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("a*z");
        LoadCheck jsonPathRegex = LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.items[?(@.name =~ /a*z/)].name");
        Configuration noTimeout = configuration().regexMatchingTimeoutMillis(0L);
        Configuration tinyTimeout = configuration().regexMatchingTimeoutMillis(1L);

        assertThat("control: with no instance timeout the MATCHES check passes", matches.evaluate(res, noTimeout), is(true));
        assertThat("a MATCHES check that exceeds the instance timeout fails", matches.evaluate(res, tinyTimeout), is(false));
        assertThat("control: with no instance timeout the comparator matches", LoadCheck.Comparator.MATCHES.matches(value, "a*z", noTimeout), is(true));
        assertThat("a comparator regex that exceeds the instance timeout does not match", LoadCheck.Comparator.MATCHES.matches(value, "a*z", tinyTimeout), is(false));
        assertThat("control: with no instance timeout the JSONPath regex filter selects the value", jsonPathRegex.extract(res, noTimeout), is(value));
        assertThat("a JSONPath regex filter that exceeds the instance timeout extracts nothing", jsonPathRegex.extract(res, tinyTimeout), is((String) null));
        assertThat("control: with no instance timeout the body regex extracts group 1", LoadResponseExtractor.regexGroup1(res, "(a*z)", noTimeout), is(value));
        assertThat("a body regex that exceeds the instance timeout extracts nothing", LoadResponseExtractor.regexGroup1(res, "(a*z)", tinyTimeout), is((String) null));
        assertThat("control: with no instance timeout the JSONPath read selects the value", LoadResponseExtractor.jsonPath(res, "$.items[?(@.name =~ /a*z/)].name", noTimeout), is(value));
        assertThat("a JSONPath read that exceeds the instance timeout extracts nothing", LoadResponseExtractor.jsonPath(res, "$.items[?(@.name =~ /a*z/)].name", tinyTimeout), is((String) null));
    }

    @Test
    public void undecidedJsonPathRegexFilterFailsANotEqualsCheck() {
        String value = "a".repeat(1 << 24) + "z";
        HttpResponse res = response().withStatusCode(200).withBody("{\"items\": [{\"name\": \"" + value + "\"}]}");
        LoadCheck notEquals = LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.items[?(@.name =~ /a*z/)].name")
            .withComparator(LoadCheck.Comparator.NOT_EQUALS).withValue("other");

        assertThat("control: with no timeout the selected value is not equal, so the check passes", notEquals.evaluate(res, 0L), is(true));
        assertThat("a JSONPath regex filter that exceeds the timeout fails the check", notEquals.evaluate(res, 1L), is(false));
    }

    @Test
    public void statusEqualsPassesAndFails() {
        HttpResponse ok = response().withStatusCode(200);
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.EQUALS).withValue("200").evaluate(ok), is(true));
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.EQUALS).withValue("201").evaluate(ok), is(false));
    }

    @Test
    public void headerContainsAndMatches() {
        HttpResponse res = response().withStatusCode(200).withHeader("Content-Type", "application/json; charset=utf-8");
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.HEADER).withHeaderName("Content-Type")
            .withComparator(LoadCheck.Comparator.CONTAINS).withValue("application/json").evaluate(res), is(true));
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.HEADER).withHeaderName("Content-Type")
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("application/json.*").evaluate(res), is(true));
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.HEADER).withHeaderName("Content-Type")
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("text/plain").evaluate(res), is(false));
    }

    @Test
    public void matchesCompilesItsRegexOnceAndRecompilesWhenTheValueChanges() {
        LoadCheck check = LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("2[0-9]{2}");
        java.util.regex.Pattern compiled = check.compiledRegex();

        assertThat(check.evaluate(response().withStatusCode(204), 1_000L), is(true));
        assertThat(check.compiledRegex(), org.hamcrest.Matchers.sameInstance(compiled));

        check.withValue("5[0-9]{2}");
        assertThat(check.evaluate(response().withStatusCode(204), 1_000L), is(false));
        assertThat(check.evaluate(response().withStatusCode(503), 1_000L), is(true));
    }

    @Test
    public void aMalformedMatchesRegexFailsTheCheckRatherThanThrowing() {
        LoadCheck check = LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("2[0-9");

        assertThat(check.evaluate(response().withStatusCode(204), 1_000L), is(false));
        assertThat(check.evaluate(response().withStatusCode(204)), is(false));
    }

    @Test
    public void compiledRegexIsLeftOutOfJsonAndEquality() {
        LoadCheck compiled = LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("2..");
        compiled.compiledRegex();
        LoadCheck uncompiled = LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS)
            .withComparator(LoadCheck.Comparator.MATCHES).withValue("2..");

        assertThat(compiled, is(uncompiled));
        assertThat(compiled.hashCode(), is(uncompiled.hashCode()));
        assertThat(compiled.toString(), is(uncompiled.toString()));
    }

    @Test
    public void onlyMatchesHasACompiledRegex() {
        assertThat(LoadCheck.loadCheck().withComparator(LoadCheck.Comparator.CONTAINS).withValue("(").compiledRegex(),
            is(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    public void bodyJsonPathEqualsAndNumericComparators() {
        HttpResponse res = response().withStatusCode(200).withBody("{\"status\":\"ok\",\"count\":42}");
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.status")
            .withComparator(LoadCheck.Comparator.EQUALS).withValue("ok").evaluate(res), is(true));
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.count")
            .withComparator(LoadCheck.Comparator.GTE).withValue("42").evaluate(res), is(true));
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.count")
            .withComparator(LoadCheck.Comparator.LT).withValue("42").evaluate(res), is(false));
    }

    @Test
    public void numericComparatorOnNonNumberFails() {
        HttpResponse res = response().withStatusCode(200).withBody("{\"status\":\"ok\"}");
        assertThat("a GT comparison against a non-numeric observed value fails",
            LoadCheck.loadCheck().withSource(LoadCheck.Source.BODY_JSONPATH).withJsonPath("$.status")
                .withComparator(LoadCheck.Comparator.GT).withValue("10").evaluate(res), is(false));
    }

    @Test
    public void notEqualsSemanticsWithMissingValue() {
        HttpResponse res = response().withStatusCode(200);
        // JSONPath with no match extracts null; NOT_EQUALS to a non-null expected is true (they differ).
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.HEADER).withHeaderName("X-Missing")
            .withComparator(LoadCheck.Comparator.NOT_EQUALS).withValue("x").evaluate(res), is(true));
        // EQUALS on a missing value is false (nothing equals the expected).
        assertThat(LoadCheck.loadCheck().withSource(LoadCheck.Source.HEADER).withHeaderName("X-Missing")
            .withComparator(LoadCheck.Comparator.EQUALS).withValue("x").evaluate(res), is(false));
    }

    @Test
    public void nullComparatorPasses() {
        assertThat("a check with no comparator asserts nothing and passes",
            LoadCheck.loadCheck().withSource(LoadCheck.Source.STATUS).evaluate(response().withStatusCode(500)),
            is(true));
    }
}
