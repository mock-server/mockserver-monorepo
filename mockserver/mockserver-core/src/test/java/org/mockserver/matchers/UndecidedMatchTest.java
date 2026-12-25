package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.Not.not;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.RegexBody.regex;

/**
 * A match that could not be decided, because its regex passed the matching timeout, is a non-match,
 * whatever the negation around it: an unknown result must never be inverted into a match.
 */
public class UndecidedMatchTest {

    // a plain linear regex over this many characters takes well over a millisecond, and does not match
    private static final String LONG_NON_MATCHING = "a".repeat(1 << 24) + "0";
    private static final String PATTERN = "([a-z]+)";
    private static final String LONG_LITERAL = "a".repeat(1 << 24);
    private static final String JSON_WITH_REGEX_PLACEHOLDER = "{\"name\":\"${json-unit.regex}" + PATTERN + "\"}";
    // the same placeholder with its braces written as JSON escapes, which decode before json-unit reads it
    private static final String JSON_WITH_ESCAPED_REGEX_PLACEHOLDER = "{\"name\":\"$" + jsonEscape('{') + "json-unit.regex" + jsonEscape('}') + PATTERN + "\"}";
    private static final String LONG_NON_MATCHING_JSON = "{\"name\":\"" + LONG_NON_MATCHING + "\"}";

    @Test
    public void negatedRegexThatPassesTheTimeoutIsNotAMatch() {
        assertThat("control: with no timeout the negated regex matches",
            regexMatcher(0L).matches(org.mockserver.model.NottableString.not(PATTERN), string(LONG_NON_MATCHING)), is(true));
        assertThat("a negated regex that passes the timeout is a non-match",
            regexMatcher(1L).matches(org.mockserver.model.NottableString.not(PATTERN), string(LONG_NON_MATCHING)), is(false));
        assertThat("a negated actual value that passes the timeout is a non-match",
            regexMatcher(1L).matches(string(PATTERN), org.mockserver.model.NottableString.not(LONG_NON_MATCHING)), is(false));
    }

    @Test
    public void negatedPathThatPassesTheTimeoutIsNotAMatch() {
        HttpRequest expected = request().withPath(org.mockserver.model.NottableString.not("/" + PATTERN));
        HttpRequest actual = request().withPath("/" + LONG_NON_MATCHING);

        assertThat("control: with no timeout the negated path matches", requestMatcher(expected, 0L).matches(null, actual), is(true));
        assertThat("a negated path that passes the timeout is a non-match", requestMatcher(expected, 1L).matches(null, actual), is(false));
    }

    @Test
    public void negatedRequestThatPassesTheTimeoutIsNotAMatch() {
        HttpRequest expected = not(request().withPath("/" + PATTERN));
        HttpRequest actual = request().withPath("/" + LONG_NON_MATCHING);

        assertThat("control: with no timeout the negated request matches", requestMatcher(expected, 0L).matches(null, actual), is(true));
        assertThat("a negated request that passes the timeout is a non-match", requestMatcher(expected, 1L).matches(null, actual), is(false));
    }

    @Test
    public void negatedRegexBodyThatPassesTheTimeoutIsNotAMatch() {
        HttpRequest expected = request().withBody(not(regex(PATTERN)));
        HttpRequest actual = request().withBody(LONG_NON_MATCHING);

        assertThat("control: with no timeout the negated body matches", requestMatcher(expected, 0L).matches(null, actual), is(true));
        assertThat("a negated body that passes the timeout is a non-match", requestMatcher(expected, 1L).matches(null, actual), is(false));
    }

    @Test
    public void explodedParameterWhoseNameRegexPassesTheTimeoutIsNotAMatch() {
        HttpRequest expected = request().withQueryStringParameter(org.mockserver.model.Parameter.param(string(PATTERN), string("a"), string("b")).withStyle(org.mockserver.model.ParameterStyle.FORM));
        // the split rewrites the request's parameters, so each match gets its own request
        assertThat("control: with no timeout the name regex matches and the values are split",
            requestMatcher(expected, 0L).matches(null, request().withQueryStringParameter(LONG_LITERAL, "a,b")), is(true));
        assertThat("a name regex that passes the timeout leaves the values unsplit and the request a non-match",
            requestMatcher(expected, 1L).matches(null, request().withQueryStringParameter(LONG_LITERAL, "a,b")), is(false));
    }

    @Test
    public void negatedPathExposesNoPathGroups() {
        HttpRequest expected = request().withPath(org.mockserver.model.NottableString.not("/users/([0-9]+)"));
        HttpRequest actual = request().withPath("/orders/abc");

        assertThat(requestMatcher(expected, 5_000L).matches(null, actual), is(true));
        assertThat("a negated path matched because its pattern did not, so it has no groups", actual.getPathGroups(), nullValue());
    }

    @Test
    public void pathGroupExtractionThatPassesTheTimeoutYieldsNoGroups() {
        assertThat("control: with no timeout the groups are extracted",
            PathGroupExtractor.extract(PATTERN, LONG_NON_MATCHING.substring(0, 1 << 24), false, 0L).hasGroups(), is(true));
        assertThat("extraction that passes the timeout is stopped and yields no groups",
            PathGroupExtractor.extract(PATTERN, LONG_NON_MATCHING.substring(0, 1 << 24), false, 1L).hasGroups(), is(false));
    }

    @Test
    public void pathGroupExtractionUsesTheTimeoutSetOnTheConfigurationInstance() {
        assertThat("control: with no instance timeout the groups are extracted",
            PathGroupExtractor.extract(PATTERN, LONG_NON_MATCHING.substring(0, 1 << 24), false, Configuration.configuration().regexMatchingTimeoutMillis(0L)).hasGroups(), is(true));
        assertThat("extraction that passes the instance timeout is stopped and yields no groups",
            PathGroupExtractor.extract(PATTERN, LONG_NON_MATCHING.substring(0, 1 << 24), false, Configuration.configuration().regexMatchingTimeoutMillis(1L)).hasGroups(), is(false));
    }

    @Test
    public void debugTraceThatPassesTheTimeoutDoesNotChangeANegatedMatch() {
        assertThat("control: at INFO the negated literal matches a different value",
            regexMatcher(1L, "INFO").matches(org.mockserver.model.NottableString.not(LONG_LITERAL), string(PATTERN)), is(true));
        assertThat("the DEBUG-only trace that passes the timeout leaves the match unchanged",
            regexMatcher(1L, "DEBUG").matches(org.mockserver.model.NottableString.not(LONG_LITERAL), string(PATTERN)), is(true));

        HttpRequest expected = request().withHeader(string("x-token"), org.mockserver.model.NottableString.not(LONG_LITERAL));
        HttpRequest actual = request().withHeader("x-token", PATTERN);
        assertThat("control: at INFO the negated header matches", requestMatcher(expected, 1L, "INFO").matches(null, actual), is(true));
        assertThat("at DEBUG the negated header still matches", requestMatcher(expected, 1L, "DEBUG").matches(null, actual), is(true));
    }

    @Test
    public void jsonRegexPlaceholderThatPassesTheTimeoutIsNotAMatch() {
        long mark = MatchIndeterminacy.mark();
        assertThat("control: with no timeout the placeholder decides a non-match",
            new JsonStringMatcher(logger(0L), JSON_WITH_REGEX_PLACEHOLDER, MatchType.ONLY_MATCHING_FIELDS).matches(null, LONG_NON_MATCHING_JSON), is(false));
        assertThat("control: a decided non-match is not undecided", MatchIndeterminacy.since(mark), is(false));
        assertThat("a placeholder that passes the timeout is a non-match",
            new JsonStringMatcher(logger(1L), JSON_WITH_REGEX_PLACEHOLDER, MatchType.ONLY_MATCHING_FIELDS).matches(null, LONG_NON_MATCHING_JSON), is(false));
        assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));

        HttpRequest expected = request().withBody(not(json(JSON_WITH_REGEX_PLACEHOLDER)));
        HttpRequest actual = request().withBody(LONG_NON_MATCHING_JSON);
        assertThat("control: with no timeout the negated JSON body matches", requestMatcher(expected, 0L).matches(null, actual), is(true));
        assertThat("a negated JSON body whose placeholder passes the timeout is a non-match", requestMatcher(expected, 1L).matches(null, actual), is(false));
    }

    @Test
    public void escapedJsonRegexPlaceholderThatPassesTheTimeoutIsNotAMatch() {
        assertThat("control: with no timeout the escaped placeholder is a regex that matches",
            new JsonStringMatcher(logger(0L), JSON_WITH_ESCAPED_REGEX_PLACEHOLDER, MatchType.ONLY_MATCHING_FIELDS).matches(null, "{\"name\":\"abc\"}"), is(true));

        long mark = MatchIndeterminacy.mark();
        assertThat("an escaped placeholder that passes the timeout is a non-match",
            new JsonStringMatcher(logger(1L), JSON_WITH_ESCAPED_REGEX_PLACEHOLDER, MatchType.ONLY_MATCHING_FIELDS).matches(null, LONG_NON_MATCHING_JSON), is(false));
        assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
    }

    @Test
    public void onlyAJsonUnitPlaceholderRunsUnderTheTimeout() {
        assertThat(JsonStringMatcher.containsJsonUnitPlaceholder(JSON_WITH_REGEX_PLACEHOLDER), is(true));
        assertThat(JsonStringMatcher.containsJsonUnitPlaceholder(JSON_WITH_ESCAPED_REGEX_PLACEHOLDER), is(true));
        assertThat("an escape elsewhere does not make a placeholder", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"caf" + jsonEscape('e') + "\"}"), is(false));
        assertThat(JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"plain\"}"), is(false));
    }

    private static String jsonEscape(char character) {
        return String.format("\\u%04x", (int) character);
    }

    @Test
    public void jsonRegexPlaceholderMatchesAsBeforeWithinTheTimeout() {
        JsonStringMatcher matcher = new JsonStringMatcher(logger(5_000L), JSON_WITH_REGEX_PLACEHOLDER, MatchType.ONLY_MATCHING_FIELDS);

        assertThat(matcher.matches(null, "{\"name\":\"abc\",\"other\":1}"), is(true));
        assertThat(matcher.matches(null, "{\"name\":\"abc1\"}"), is(false));
        assertThat(matcher.matches(null, "{\"name\":123}"), is(false));
    }

    @Test
    public void anUndecidedResultIsSeenOnlyByTheThreadThatRecordedIt() throws Exception {
        long mark = MatchIndeterminacy.mark();
        CompletableFuture.runAsync(MatchIndeterminacy::record).get(10, TimeUnit.SECONDS);
        assertThat("another thread's undecided result does not affect this thread", MatchIndeterminacy.since(mark), is(false));

        MatchIndeterminacy.record();
        assertThat("this thread's undecided result after the mark is seen", MatchIndeterminacy.since(mark), is(true));
        assertThat("an undecided result before the mark is not", MatchIndeterminacy.since(MatchIndeterminacy.mark()), is(false));
    }

    private static RegexStringMatcher regexMatcher(long regexMatchingTimeoutMillis) {
        return new RegexStringMatcher(logger(regexMatchingTimeoutMillis), false);
    }

    private static RegexStringMatcher regexMatcher(long regexMatchingTimeoutMillis, String logLevel) {
        Configuration configuration = Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis).logLevel(logLevel);
        return new RegexStringMatcher(new MockServerLogger(configuration, UndecidedMatchTest.class), false);
    }

    private static HttpRequestPropertiesMatcher requestMatcher(HttpRequest expected, long regexMatchingTimeoutMillis) {
        return requestMatcher(expected, Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis));
    }

    private static HttpRequestPropertiesMatcher requestMatcher(HttpRequest expected, long regexMatchingTimeoutMillis, String logLevel) {
        return requestMatcher(expected, Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis).logLevel(logLevel));
    }

    private static HttpRequestPropertiesMatcher requestMatcher(HttpRequest expected, Configuration configuration) {
        HttpRequestPropertiesMatcher matcher = new HttpRequestPropertiesMatcher(configuration, new MockServerLogger(configuration, UndecidedMatchTest.class));
        matcher.update(new Expectation(expected).thenRespond(response()));
        return matcher;
    }

    private static MockServerLogger logger(long regexMatchingTimeoutMillis) {
        return new MockServerLogger(Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis), UndecidedMatchTest.class);
    }
}
