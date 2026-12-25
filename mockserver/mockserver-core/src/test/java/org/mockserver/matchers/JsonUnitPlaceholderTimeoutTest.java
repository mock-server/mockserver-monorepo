package org.mockserver.matchers;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.HttpRequestSerializer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;

/**
 * A JSON body matcher whose decoded text mentions a json-unit placeholder runs under the regex
 * matching timeout, whatever the placeholder's spelling and however the matcher was supplied. Each
 * spelling first proves json-unit applies it as a regex, so a json-unit change to the syntax fails here.
 */
public class JsonUnitPlaceholderTimeoutTest {

    private static final String BACKSLASH = "\\";
    private static final String PATTERN = "([a-z]+)";
    // a plain linear regex over this many characters takes well over a millisecond, and does not match
    private static final String LONG_NON_MATCHING = "a".repeat(1 << 24) + "0";
    private static final String LONG_NON_MATCHING_JSON = "{\"name\":\"" + LONG_NON_MATCHING + "\"}";
    private static final Map<String, String> SPELLINGS = spellings();

    private static Map<String, String> spellings() {
        Map<String, String> spellings = new LinkedHashMap<>();
        spellings.put("documented", "${json-unit.regex}");
        spellings.put("escaped separator", "${json-unit" + BACKSLASH + ".regex}");
        spellings.put("escaped letter", "${" + BACKSLASH + "json-unit.regex}");
        spellings.put("other separator letter", "${json-unitXregex}");
        spellings.put("other separator slash", "${json-unit/regex}");
        spellings.put("escaped slash separator", "${json-unit" + BACKSLASH + "/regex}");
        spellings.put("escaped tab separator", "${json-unit" + BACKSLASH + "tregex}");
        spellings.put("surrogate pair separator", "${json-unit" + BACKSLASH + "ud83d" + BACKSLASH + "ude00regex}");
        return spellings;
    }

    private static String matcherJson(String spelling) {
        return "{\"name\":\"" + spelling + PATTERN + "\"}";
    }

    @Test
    public void javaApiMatcherRunsUnderTheTimeout() {
        assertEveryRoute(spelling -> request().withBody(json(matcherJson(spelling))));
    }

    @Test
    public void restStringBodyMatcherRunsUnderTheTimeout() {
        assertEveryRoute(spelling -> fromRest("{\"body\":{\"type\":\"JSON\",\"json\":" + jsonString(matcherJson(spelling)) + "}}"));
    }

    @Test
    public void restObjectBodyMatcherRunsUnderTheTimeout() {
        assertEveryRoute(spelling -> fromRest("{\"body\":{\"type\":\"JSON\",\"json\":" + matcherJson(spelling) + "}}"));
    }

    @Test
    public void rawTextMatcherRunsUnderTheTimeout() {
        // a top-level text that MockServer's parser and json-unit's own decoding read differently
        String matcher = "#{j" + BACKSLASH + String.format("u%04x", (int) 's') + "on-unit.regex}" + PATTERN;

        assertThat("control: json-unit applies it as a regex that matches", jsonMatcher(matcher, 0L).matches(null, "\"abc\"", false), is(true));
        assertThat("control: json-unit applies it as a regex that does not match", jsonMatcher(matcher, 0L).matches(null, "\"abc1\"", false), is(false));

        long mark = MatchIndeterminacy.mark();
        assertThat("past the timeout it is a non-match", jsonMatcher(matcher, 1L).matches(null, "\"" + LONG_NON_MATCHING + "\"", false), is(false));
        assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
    }

    @Test
    public void rawTextDetectionCountsAnyMentionOrBackslash() {
        assertThat(JsonStringMatcher.rawTextMayContainJsonUnitPlaceholder("{\"name\":\"${json-unit.any-string}\"}"), is(true));
        assertThat(JsonStringMatcher.rawTextMayContainJsonUnitPlaceholder("{\"name\":\"a" + BACKSLASH + "tb\"}"), is(true));
        assertThat("plain JSON does not", JsonStringMatcher.rawTextMayContainJsonUnitPlaceholder("{\"name\":\"plain\"}"), is(false));
    }

    private static JsonStringMatcher jsonMatcher(String matcher, long regexMatchingTimeoutMillis) {
        return new JsonStringMatcher(new MockServerLogger(Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis), JsonUnitPlaceholderTimeoutTest.class), matcher, MatchType.ONLY_MATCHING_FIELDS);
    }

    @Test
    public void detectionIsDecidedOnTheDecodedText() {
        for (Map.Entry<String, String> spelling : SPELLINGS.entrySet()) {
            assertThat(spelling.getKey(), JsonStringMatcher.containsJsonUnitPlaceholder(matcherJson(spelling.getValue())), is(true));
        }
        assertThat("any placeholder counts", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"${json-unit.any-string}\"}"), is(true));
        assertThat("a mention spelled with escapes counts", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"j" + BACKSLASH + "son-unit\"}"), is(true));
        assertThat("an unparseable matcher with a backslash counts", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":" + BACKSLASH), is(true));
        assertThat("plain JSON does not", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"plain\"}"), is(false));
        assertThat("plain JSON with escapes does not", JsonStringMatcher.containsJsonUnitPlaceholder("{\"name\":\"a" + BACKSLASH + "tb" + BACKSLASH + "u00e9\"}"), is(false));
    }

    private static void assertEveryRoute(Function<String, HttpRequest> expectationFor) {
        for (Map.Entry<String, String> spelling : SPELLINGS.entrySet()) {
            HttpRequest expected = expectationFor.apply(spelling.getValue());
            String name = spelling.getKey();

            assertThat(name + ": control, json-unit applies it as a regex that matches",
                requestMatcher(expected, 0L).matches(null, request().withBody("{\"name\":\"abc\"}")), is(true));
            assertThat(name + ": control, json-unit applies it as a regex that does not match",
                requestMatcher(expected, 0L).matches(null, request().withBody("{\"name\":\"abc1\"}")), is(false));

            long mark = MatchIndeterminacy.mark();
            assertThat(name + ": past the timeout it is a non-match",
                requestMatcher(expected, 1L).matches(null, request().withBody(LONG_NON_MATCHING_JSON)), is(false));
            assertThat(name + ": and is undecided", MatchIndeterminacy.since(mark), is(true));
        }
    }

    private static HttpRequest fromRest(String requestJson) {
        return new HttpRequestSerializer(new MockServerLogger(JsonUnitPlaceholderTimeoutTest.class)).deserialize(requestJson);
    }

    private static String jsonString(String text) {
        try {
            return new ObjectMapper().writeValueAsString(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpRequestPropertiesMatcher requestMatcher(HttpRequest expected, long regexMatchingTimeoutMillis) {
        Configuration configuration = Configuration.configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        HttpRequestPropertiesMatcher matcher = new HttpRequestPropertiesMatcher(configuration, new MockServerLogger(configuration, JsonUnitPlaceholderTimeoutTest.class));
        matcher.update(new Expectation(expected).thenRespond(response()));
        return matcher;
    }
}
