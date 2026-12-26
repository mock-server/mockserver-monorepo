package org.mockserver.matchers;

import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonBody.json;

/**
 * Sends bodies nested far deeper than any real payload to each body matcher, on a thread with a small
 * stack, and checks that each returns a verdict quickly without throwing or swallowing an {@link Error}
 * such as {@link StackOverflowError}. Each case also has a shallow control body that must match, so a
 * non-match proves the depth was refused rather than the matcher being wrong.
 */
public class DeepNestingBodyMatcherTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(DeepNestingBodyMatcherTest.class);
    private static final int ADVERSARIAL_DEPTH = 20_000;
    private static final int CONTROL_DEPTH = 100;
    private static final long SMALL_STACK_BYTES = 512 * 1024;
    private static final long DEFAULT_SIZED_STACK_BYTES = 1024 * 1024;
    private static final long MAX_MILLIS = TimeUnit.SECONDS.toMillis(10);
    private static final String RECURSIVE_ARRAY_SCHEMA = "{" +
        "\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"," +
        "\"$defs\":{\"node\":{\"type\":\"array\",\"items\":{\"$ref\":\"#/$defs/node\"}}}," +
        "\"type\":\"object\"," +
        "\"properties\":{\"deep\":{\"$ref\":\"#/$defs/node\"}}," +
        "\"required\":[\"a\"]" +
        "}";
    private static final String LAX_ROOT_XML_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">" +
        "<xs:element name=\"root\"><xs:complexType><xs:sequence>" +
        "<xs:any processContents=\"lax\" minOccurs=\"0\" maxOccurs=\"unbounded\"/>" +
        "</xs:sequence></xs:complexType></xs:element>" +
        "</xs:schema>";

    @Test
    public void shouldRefuseDeeplyNestedJsonBodyForJsonMatcher() throws Exception {
        BiPredicate<MatchDifference, String> matcher = new JsonStringMatcher(LOGGER, "{\"a\":1}", MatchType.ONLY_MATCHING_FIELDS)::matches;

        assertThat(matchOnStack(matcher, nestedJsonArrays(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        Outcome deep = matchOnStack(matcher, nestedJsonArrays(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES);

        assertThat(deep.matched, is(false));
        assertThat(deep.captured, hasItem(instanceOf(StreamConstraintsException.class)));
    }

    @Test
    public void shouldRefuseDeeplyNestedJsonBodyForJsonPathMatcher() throws Exception {
        BiPredicate<MatchDifference, String> matcher = new JsonPathMatcher(LOGGER, "$.a")::matches;

        assertThat(matchOnStack(matcher, nestedJsonArrays(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        Outcome deep = matchOnStack(matcher, nestedJsonArrays(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES);

        assertThat(deep.matched, is(false));
        assertThat(deep.captured, hasItem(hasProperty("message", containsString("non natural depths"))));
    }

    @Test
    public void shouldRefuseDeeplyNestedJsonBodyForRecursiveJsonSchemaMatcher() throws Exception {
        BiPredicate<MatchDifference, String> matcher = new JsonSchemaMatcher(LOGGER, RECURSIVE_ARRAY_SCHEMA)::matches;

        assertThat(matchOnStack(matcher, nestedJsonArrays(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        assertThat(matchOnStack(matcher, nestedJsonArrays(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES).matched, is(false));
    }

    @Test
    public void shouldRefuseDeeplyNestedXmlBodyForXmlMatcher() throws Exception {
        String control = nestedXml(CONTROL_DEPTH);
        String deep = nestedXml(ADVERSARIAL_DEPTH);

        assertThat(matchOnStack(new XmlStringMatcher(LOGGER, control)::matches, control, SMALL_STACK_BYTES).matched, is(true));
        Outcome outcome = matchOnStack(new XmlStringMatcher(new CapturingMockServerLogger(), deep)::matches, deep, SMALL_STACK_BYTES);

        assertThat(outcome.matched, is(false));
        assertThat(outcome.captured, hasItem(hasProperty("message", containsString("maxElementDepth"))));
    }

    @Test
    public void shouldMatchXmlBodyUpToTheElementDepthLimitAndRefuseOneLevelDeeper() throws Exception {
        String atLimit = xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH);
        String overLimit = xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH + 1);

        assertThat(matchOnStack(new XmlStringMatcher(LOGGER, atLimit)::matches, atLimit, DEFAULT_SIZED_STACK_BYTES).matched, is(true));
        assertThat(matchOnStack(new XmlStringMatcher(new CapturingMockServerLogger(), overLimit)::matches, overLimit, DEFAULT_SIZED_STACK_BYTES).matched, is(false));
    }

    @Test
    public void shouldWarnWhenTheExpectationXmlIsNestedBeyondTheElementDepthLimit() {
        CapturingMockServerLogger logger = new CapturingMockServerLogger();

        new XmlStringMatcher(logger, xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH));
        assertThat(logger.warnings(), empty());
        new XmlStringMatcher(logger, xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH + 1));

        assertThat(logger.warnings(), contains(containsString("nested more than {} elements deep, so it can never match")));
    }

    @Test
    public void shouldRefuseDeeplyNestedXmlBodyConvertedToJsonForJsonMatcher() throws Exception {
        CapturingMockServerLogger logger = new CapturingMockServerLogger();
        HttpRequestPropertiesMatcher requestMatcher = new HttpRequestPropertiesMatcher(Configuration.configuration(), logger);
        requestMatcher.update(new Expectation(request().withBody(json("{\"a\":1}", MatchType.ONLY_MATCHING_FIELDS))));
        BiPredicate<MatchDifference, String> matcher = (context, body) -> requestMatcher.matches(context,
            request().withHeader("Content-Type", "application/xml").withBody(body));

        assertThat(matchOnStack(matcher, nestedXml(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        assertThat(matchOnStack(matcher, nestedXml(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES).matched, is(false));

        assertThat(logger.throwables(), not(hasItem(instanceOf(Error.class))));
        assertThat(logger.throwables(), hasItem(allOf(
            instanceOf(IllegalArgumentException.class),
            hasProperty("message", containsString("nested more than " + XmlStringMatcher.MAX_ELEMENT_DEPTH + " elements deep")),
            hasProperty("stackTrace", emptyArray())
        )));
    }

    @Test
    public void shouldConvertXmlBodyToJsonUpToTheElementDepthLimitAndRefuseOneLevelDeeper() throws Exception {
        for (String innermost : new String[]{"<d></d>", "<d>x</d>"}) {
            HttpRequestPropertiesMatcher requestMatcher = new HttpRequestPropertiesMatcher(Configuration.configuration(), new CapturingMockServerLogger());
            requestMatcher.update(new Expectation(request().withBody(json("{\"a\":1}", MatchType.ONLY_MATCHING_FIELDS))));
            BiPredicate<MatchDifference, String> matcher = (context, body) -> requestMatcher.matches(context,
                request().withHeader("Content-Type", "application/xml").withBody(body));

            assertThat(innermost, matchOnStack(matcher, xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH, innermost), DEFAULT_SIZED_STACK_BYTES).matched, is(true));
            assertThat(innermost, matchOnStack(matcher, xmlOfTotalDepth(XmlStringMatcher.MAX_ELEMENT_DEPTH + 1, innermost), DEFAULT_SIZED_STACK_BYTES).matched, is(false));
        }
    }

    @Test
    public void shouldValidateDeeplyNestedXmlBodyAgainstXmlSchemaWithoutRecursing() throws Exception {
        BiPredicate<MatchDifference, String> matcher = new XmlSchemaMatcher(LOGGER, LAX_ROOT_XML_SCHEMA)::matches;

        assertThat(matchOnStack(matcher, nestedXml(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        assertThat(matchOnStack(matcher, nestedXml(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
    }

    @Test
    public void shouldEvaluateXPathAgainstDeeplyNestedXmlBodyWithoutRecursing() throws Exception {
        BiPredicate<MatchDifference, String> matcher = new XPathMatcher(LOGGER, "/root/a")::matches;

        assertThat(matchOnStack(matcher, nestedXml(CONTROL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
        assertThat(matchOnStack(matcher, nestedXml(ADVERSARIAL_DEPTH), SMALL_STACK_BYTES).matched, is(true));
    }

    private static Outcome matchOnStack(BiPredicate<MatchDifference, String> matcher, String body, long stackBytes) throws InterruptedException {
        CapturingMatchDifference context = new CapturingMatchDifference();
        Outcome outcome = new Outcome(context.captured);
        Thread thread = new Thread(null, () -> {
            try {
                outcome.matched = matcher.test(context, body);
            } catch (Throwable throwable) {
                outcome.thrown = throwable;
            }
        }, "deep-nesting-match", stackBytes);
        long start = System.nanoTime();
        thread.start();
        thread.join(MAX_MILLIS);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat("match still running after " + elapsedMillis + "ms", thread.isAlive(), is(false));
        assertThat(outcome.thrown, nullValue());
        assertThat(outcome.captured, not(hasItem(instanceOf(Error.class))));
        return outcome;
    }

    private static String nestedJsonArrays(int depth) {
        return "{\"a\":1,\"deep\":" + "[".repeat(depth) + "]".repeat(depth) + "}";
    }

    private static String nestedXml(int depth) {
        return "<root><a>1</a><deep>" + "<d>".repeat(depth) + "</d>".repeat(depth) + "</deep></root>";
    }

    private static String xmlOfTotalDepth(int totalDepth) {
        return nestedXml(totalDepth - 2);
    }

    private static String xmlOfTotalDepth(int totalDepth, String innermost) {
        int wrappers = totalDepth - 3;
        return "<root><a>1</a><deep>" + "<d>".repeat(wrappers) + innermost + "</d>".repeat(wrappers) + "</deep></root>";
    }

    private static class Outcome {
        private final List<Throwable> captured;
        private volatile boolean matched;
        private volatile Throwable thrown;

        private Outcome(List<Throwable> captured) {
            this.captured = captured;
        }
    }

    private static class CapturingMockServerLogger extends MockServerLogger {
        private final List<LogEntry> entries = new CopyOnWriteArrayList<>();

        private CapturingMockServerLogger() {
            super(DeepNestingBodyMatcherTest.class);
        }

        @Override
        public boolean isEnabledForInstance(Level level) {
            return level.toInt() >= Level.INFO.toInt();
        }

        @Override
        public void logEvent(LogEntry logEntry) {
            entries.add(logEntry);
        }

        private List<String> warnings() {
            return entries.stream().filter(entry -> entry.getLogLevel() == Level.WARN).map(LogEntry::getMessageFormat).collect(java.util.stream.Collectors.toList());
        }

        private List<Throwable> throwables() {
            return entries.stream().map(LogEntry::getThrowable).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toList());
        }
    }

    private static class CapturingMatchDifference extends MatchDifference {
        private final List<Throwable> captured = new CopyOnWriteArrayList<>();

        private CapturingMatchDifference() {
            super(true, request());
        }

        @Override
        public MatchDifference addDifference(MockServerLogger mockServerLogger, Throwable throwable, String messageFormat, Object... arguments) {
            if (throwable != null) {
                captured.add(throwable);
            }
            return super.addDifference(mockServerLogger, throwable, messageFormat, arguments);
        }
    }
}
