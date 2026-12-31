package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.NotMatcher.notMatcher;

/**
 * JSONPath {@code =~} filters and XML Schema validation run under the regex matching timeout. A match
 * that passes it is undecided, so it is a non-match even when negated, and a JSONPath that cannot run a
 * regex is evaluated inline, so a 1ms timeout does not affect it.
 */
public class BodyRegexTimeoutTest {

    // a plain linear scan over this many characters takes well over a millisecond
    private static final String LONG_VALUE = "a".repeat(1 << 24) + "z";
    private static final String JSON = "{\"items\": [{\"name\": \"" + LONG_VALUE + "\"}]}";
    // the timed XML schema tests hold validation on a latch, so these sizes are no longer needed for timing
    private static final String XML_VALUE = "a".repeat(8_000) + "z";
    private static final String XML = "<value>" + XML_VALUE + "</value>";
    private static final String LONG_XML = "<value>" + LONG_VALUE + "</value>";

    private static final String JSON_PATH_WITH_REGEX = "$.items[?(@.name =~ /a*z/)]";
    private static final String JSON_PATH_WITHOUT_REGEX = "$.items[?(@.name)]";

    private static final String SCHEMA_WITH_PATTERN = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"value\"><xs:simpleType><xs:restriction base=\"xs:string\">"
        + "<xs:pattern value=\"a*z\"/>"
        + "</xs:restriction></xs:simpleType></xs:element></xs:schema>";
    private static final String SCHEMA_WITHOUT_PATTERN = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"value\" type=\"xs:string\"/></xs:schema>";

    private static MockServerLogger logger(long regexMatchingTimeoutMillis) {
        Configuration configuration = configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        return new MockServerLogger(configuration, BodyRegexTimeoutTest.class);
    }

    @Test
    public void jsonPathRegexFilterThatPassesTheTimeoutIsUndecided() {
        assertThat("control: with no timeout the filter matches", new JsonPathMatcher(logger(0L), JSON_PATH_WITH_REGEX).matches(null, JSON), is(true));

        long mark = MatchIndeterminacy.mark();
        assertThat("a filter that passes the timeout does not match", new JsonPathMatcher(logger(1L), JSON_PATH_WITH_REGEX).matches(null, JSON), is(false));
        assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
    }

    @Test
    public void jsonPathRegexFilterThatPassesTheTimeoutAgainstAParsedBodyIsUndecided() {
        assertThat("control: with no timeout the filter matches",
            new JsonPathMatcher(logger(0L), JSON_PATH_WITH_REGEX).matches(null, JSON, ParsedBodyCache.forCurrentThread()), is(true));

        long mark = MatchIndeterminacy.mark();
        assertThat("a filter that passes the timeout does not match",
            new JsonPathMatcher(logger(1L), JSON_PATH_WITH_REGEX).matches(null, JSON, ParsedBodyCache.forCurrentThread()), is(false));
        assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
    }

    @Test
    public void negatedJsonPathRegexFilterThatPassesTheTimeoutDoesNotMatch() {
        String noMatchPath = "$.items[?(@.name =~ /a*y/)]";
        assertThat("control: with no timeout the negated filter matches", notMatcher(new JsonPathMatcher(logger(0L), noMatchPath)).matches(null, JSON), is(true));
        assertThat("a negated filter that passes the timeout does not match", notMatcher(new JsonPathMatcher(logger(1L), noMatchPath)).matches(null, JSON), is(false));
    }

    @Test
    public void jsonPathWithoutARegexFilterIsNotTimed() {
        long mark = MatchIndeterminacy.mark();
        assertThat(new JsonPathMatcher(logger(1L), JSON_PATH_WITHOUT_REGEX).matches(null, JSON), is(true));
        assertThat(new JsonPathMatcher(logger(1L), JSON_PATH_WITHOUT_REGEX).matches(null, JSON, ParsedBodyCache.forCurrentThread()), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void xmlSchemaPatternFacetThatPassesTheTimeoutIsUndecided() {
        assertThat("control: with no timeout the document is valid", new XmlSchemaMatcher(logger(0L), SCHEMA_WITH_PATTERN).matches(null, XML), is(true));

        CountDownLatch release = new CountDownLatch(1);
        try {
            long mark = MatchIndeterminacy.mark();
            assertThat("a pattern facet that passes the timeout does not match", validationHeldPastTheTimeout(SCHEMA_WITH_PATTERN, release).matches(null, XML), is(false));
            assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void negatedXmlSchemaPatternFacetThatPassesTheTimeoutDoesNotMatch() {
        String invalidXml = "<value>" + XML_VALUE + "y</value>";
        assertThat("control: with no timeout the negated schema matches an invalid document",
            notMatcher(new XmlSchemaMatcher(logger(0L), SCHEMA_WITH_PATTERN)).matches(null, invalidXml), is(true));
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertThat("a negated schema whose pattern facet passes the timeout does not match",
                notMatcher(validationHeldPastTheTimeout(SCHEMA_WITH_PATTERN, release)).matches(null, invalidXml), is(false));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void xmlSchemaWithoutAPatternFacetIsAlsoTimed() {
        assertThat("control: with no timeout the document is valid", new XmlSchemaMatcher(logger(0L), SCHEMA_WITHOUT_PATTERN).matches(null, LONG_XML), is(true));

        CountDownLatch release = new CountDownLatch(1);
        try {
            long mark = MatchIndeterminacy.mark();
            assertThat("a validation that passes the timeout does not match", validationHeldPastTheTimeout(SCHEMA_WITHOUT_PATTERN, release).matches(null, LONG_XML), is(false));
            assertThat("and is undecided", MatchIndeterminacy.since(mark), is(true));
        } finally {
            release.countDown();
        }
    }

    /**
     * A 1ms matcher whose validation cannot finish until {@code release}, so the timeout always fires
     * first, however the calling thread is scheduled.
     */
    private static XmlSchemaMatcher validationHeldPastTheTimeout(String schema, CountDownLatch release) {
        MockServerLogger logger = logger(1L);
        return new XmlSchemaMatcher(logger, schema, new XmlSchemaValidator(logger, schema) {
            @Override
            public SchemaProblemReport firstError(String xml) throws Exception {
                awaitQuietly(release);
                return super.firstError(xml);
            }
        });
    }

    @Test
    public void xmlSchemaWithoutAPatternFacetWithinTheTimeoutIsDecided() {
        long mark = MatchIndeterminacy.mark();
        assertThat(new XmlSchemaMatcher(logger(5_000L), SCHEMA_WITHOUT_PATTERN).matches(null, "<value>abc</value>"), is(true));
        assertThat(notMatcher(new XmlSchemaMatcher(logger(5_000L), SCHEMA_WITHOUT_PATTERN)).matches(null, "<other/>"), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void jsonPathReadOutsideMatchingReturnsNothingOnceItPassesTheTimeout() {
        assertThat("control: with no timeout the read returns its result",
            JsonPathRegexTimeout.read(JSON_PATH_WITH_REGEX, 0L, "test", () -> "selected"), is("selected"));

        CountDownLatch release = new CountDownLatch(1);
        try {
            long mark = MatchIndeterminacy.mark();
            assertThat("a read that passes the timeout selects nothing",
                JsonPathRegexTimeout.read(JSON_PATH_WITH_REGEX, 1L, "test", () -> {
                    awaitQuietly(release);
                    return "selected";
                }), is(nullValue()));
            assertThat("and leaves request matching undecided state alone", MatchIndeterminacy.since(mark), is(false));
        } finally {
            release.countDown();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    public void regexFilterDetection() {
        assertThat(JsonPathRegexTimeout.mayRunRegex("$.a[?(@.b =~ /x/)]"), is(true));
        assertThat(JsonPathRegexTimeout.mayRunRegex("$.a[?(@.b=~/x/i)]"), is(true));
        assertThat(JsonPathRegexTimeout.mayRunRegex("$.a[?(@.b == 'x')]"), is(false));
        assertThat(JsonPathRegexTimeout.mayRunRegex(null), is(false));
    }
}
