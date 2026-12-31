package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.SelectionSetMatchType;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.mockserver.xml.StringToXmlDocumentParser;
import org.mockserver.xml.XPathEvaluator;

import javax.xml.namespace.QName;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.MatchDifference.Field.BODY;
import static org.mockserver.matchers.NotMatcher.notMatcher;
import static org.mockserver.model.GraphQLBody.graphQL;
import static org.mockserver.model.HttpRequest.request;

/**
 * A body matcher whose evaluation fails, rather than deciding that the body matches or not, is undecided:
 * it never matches, even when negated. A body that is absent, or is not the XML or JSON the matcher reads,
 * is still a decided non-match, so a negated matcher still matches it.
 */
public class BodyMatcherFailsClosedTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(configuration().detailedMatchFailures(true), BodyMatcherFailsClosedTest.class);
    private static final String XML = "<element><key>some_key</key></element>";
    private static final String JSON = "{\"a\": 1}";

    private static MatchDifference context() {
        MatchDifference context = new MatchDifference(true, request());
        context.currentField(BODY);
        return context;
    }

    /**
     * Matches with a fresh context and checks the result, whether it was recorded as undecided, and that an
     * undecided result says so in its difference.
     */
    private static void assertMatch(String description, BodyMatcher<String> matcher, String body, boolean matches, boolean undecided) {
        MatchDifference context = context();
        long mark = MatchIndeterminacy.mark();
        assertThat(description + " matches", matcher.matches(context, body), is(matches));
        assertThat(description + " undecided", MatchIndeterminacy.since(mark), is(undecided));
        if (undecided) {
            assertThat(description + " difference", context.getDifferences(BODY), hasItem(containsString("match undecided")));
        }
    }

    private static void assertUndecidedPlainAndNegated(String description, Supplier<BodyMatcher<String>> matcher, String body) {
        assertMatch(description, matcher.get(), body, false, true);
        assertMatch("negated " + description, notMatcher(matcher.get()), body, false, true);
    }

    // xml

    private static XmlStringMatcher xmlMatcherWhoseComparisonThrows(Throwable throwable) {
        return new XmlStringMatcher(LOGGER, XML) {
            @Override
            org.xmlunit.diff.Diff diff(String matched) {
                throw sneaky(throwable);
            }
        };
    }

    @Test
    public void xmlBodyWhoseComparisonFailsIsUndecided() {
        assertUndecidedPlainAndNegated("xml comparison that throws", () -> xmlMatcherWhoseComparisonThrows(new IllegalStateException("comparison failed")), XML);
        assertUndecidedPlainAndNegated("xml comparison that overflows", () -> xmlMatcherWhoseComparisonThrows(new StackOverflowError()), XML);
    }

    @Test
    public void xmlBodyThatIsNotXmlOrIsAbsentIsStillADecidedNonMatch() {
        assertMatch("not xml", new XmlStringMatcher(LOGGER, XML), "not xml", false, false);
        assertMatch("negated not xml", notMatcher(new XmlStringMatcher(LOGGER, XML)), "not xml", true, false);
        assertMatch("negated doctype", notMatcher(new XmlStringMatcher(LOGGER, XML)), "<!DOCTYPE element [<!ENTITY e \"x\">]><element>&e;</element>", true, false);
        assertMatch("negated absent", notMatcher(new XmlStringMatcher(LOGGER, XML)), null, true, false);
        assertMatch("negated different", notMatcher(new XmlStringMatcher(LOGGER, XML)), "<other/>", true, false);
    }

    // xpath

    private static XPathMatcher xpathMatcher(XPathEvaluator evaluator) {
        return new XPathMatcher(LOGGER, "/element/key").withXPathEvaluator(evaluator);
    }

    private static XPathEvaluator evaluatorThatThrows() {
        return new XPathEvaluator("/element/key", null) {
            @Override
            public Object evaluateXPathExpression(String xmlAsString, StringToXmlDocumentParser.ErrorLogger errorLogger, QName returnType) {
                throw new IllegalStateException("evaluation failed");
            }
        };
    }

    @Test
    public void xpathWhoseEvaluationFailsIsUndecided() {
        assertUndecidedPlainAndNegated("xpath that throws", () -> xpathMatcher(evaluatorThatThrows()), XML);
    }

    @Test
    public void negatedXpathThatPassesTheTimeoutDoesNotMatch() {
        CountDownLatch release = new CountDownLatch(1);
        try {
            // the evaluation cannot finish before the release, so the 1 ms timeout always fires first
            XPathEvaluator heldPastTheTimeout = new XPathEvaluator("/element/key", null) {
                @Override
                public Object evaluateXPathExpression(String xmlAsString, StringToXmlDocumentParser.ErrorLogger errorLogger, QName returnType) {
                    try {
                        return MatchingTimeoutExecutor.callWithTimeout(() -> {
                            release.await(5, TimeUnit.SECONDS);
                            return Boolean.FALSE;
                        }, 1L, Boolean.FALSE, null);
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                }
            };
            long mark = MatchIndeterminacy.mark();
            assertThat(notMatcher(xpathMatcher(heldPastTheTimeout)).matches(context(), XML), is(false));
            assertThat(MatchIndeterminacy.since(mark), is(true));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void xpathAgainstABodyThatIsNotXmlIsStillADecidedNonMatch() {
        assertMatch("not xml", new XPathMatcher(LOGGER, "/element/key"), "not xml", false, false);
        assertMatch("negated not xml", notMatcher(new XPathMatcher(LOGGER, "/element/key")), "not xml", true, false);
        assertMatch("negated absent", notMatcher(new XPathMatcher(LOGGER, "/element/key")), null, true, false);
        assertMatch("negated not selected", notMatcher(new XPathMatcher(LOGGER, "/element/value")), XML, true, false);
    }

    // json path

    private static JsonPathMatcher jsonPathMatcherWhoseReadThrows(Throwable throwable) {
        return new JsonPathMatcher(LOGGER, "$.a") {
            @Override
            Object evaluate(String matched, ParsedBodyCache parsedBodyCache) {
                throw sneaky(throwable);
            }
        };
    }

    @Test
    public void jsonPathWhoseReadFailsIsUndecided() {
        assertUndecidedPlainAndNegated("json path read that throws", () -> jsonPathMatcherWhoseReadThrows(new IllegalStateException("read failed")), JSON);
        assertUndecidedPlainAndNegated("json path read that overflows", () -> jsonPathMatcherWhoseReadThrows(new StackOverflowError()), JSON);
    }

    @Test
    public void jsonPathAgainstABodyThatIsNotJsonOrLacksThePathIsStillADecidedNonMatch() {
        for (String body : new String[]{"not json", "", "null", "{\"b\": 1}"}) {
            assertMatch("[" + body + "]", new JsonPathMatcher(LOGGER, "$.a"), body, false, false);
            assertMatch("negated [" + body + "]", notMatcher(new JsonPathMatcher(LOGGER, "$.a")), body, true, false);
        }
        assertMatch("negated absent", notMatcher(new JsonPathMatcher(LOGGER, "$.a")), null, true, false);
    }

    // json

    @Test
    public void jsonBodyThatIsNotJsonOrIsAbsentIsStillADecidedNonMatch() {
        for (boolean useJacksonNodes : new boolean[]{true, false}) {
            for (String body : new String[]{"{\"a\": ", null, "{\"a\": NaN}", "{\"a\": Infinity}", "{\"a\": -Infinity}", "{\"a\": 1e400}", "{\"a\": 1e99999}"}) {
                long mark = MatchIndeterminacy.mark();
                assertThat("jackson nodes " + useJacksonNodes + " [" + body + "]", new JsonStringMatcher(LOGGER, JSON, MatchType.STRICT).matches(context(), body, useJacksonNodes), is(false));
                assertThat("jackson nodes " + useJacksonNodes + " [" + body + "]", notMatcher(new JsonStringMatcher(LOGGER, JSON, MatchType.STRICT)).matches(context(), body, useJacksonNodes), is(true));
                assertThat("jackson nodes " + useJacksonNodes + " [" + body + "]", MatchIndeterminacy.since(mark), is(false));
            }
        }
    }

    @Test
    public void onlyAFailureOnStrictJsonIsUndecided() {
        // a json-unit provider such as org.json reports a parse error as a RuntimeException with no IOException cause
        RuntimeException providerParseError = new IllegalArgumentException("Can not parse actual value", new RuntimeException("A JSONObject text must end with '}'"));
        for (String notStrictJson : new String[]{"{\"a\": ", "/* c */ {\"a\": 1}", "{ user { name email } }", "{a: 1}", "{\"a\": 1} trailing", "{\"a\": NaN}", "{\"a\": 1, \"a\": 2}", "", "  "}) {
            assertThat(notStrictJson, JsonStringMatcher.isUndecided(notStrictJson, providerParseError), is(false));
        }
        assertThat(JsonStringMatcher.isUndecided(null, new IllegalStateException("failed")), is(false));
        assertThat(JsonStringMatcher.isUndecided(JSON, new IllegalArgumentException(new java.io.IOException("parse"))), is(false));
        assertThat(JsonStringMatcher.isUndecided(JSON, new NumberFormatException("Character N is neither a decimal digit number")), is(false));
        assertThat(JsonStringMatcher.isUndecided(JSON, new ArithmeticException("Overflow")), is(false));
        assertThat(JsonStringMatcher.isUndecided(JSON, new IllegalStateException("custom matcher failed")), is(true));
        assertThat(JsonStringMatcher.isUndecided(JSON, new StackOverflowError()), is(true));
    }

    @Test
    public void jsonBodyTooDeeplyNestedToPrintIsStillDecided() throws Exception {
        // on a 1 MB stack, the JVM default on Linux and so on the event loop, printing this value overflows; an
        // array element of the wrong type is reported without json-unit itself recursing into the value
        int depth = 900;
        String body = "[" + "{\"a\": ".repeat(depth) + "1" + "}".repeat(depth) + "]";
        boolean[] results = new boolean[4];
        Throwable[] failure = new Throwable[1];
        String[] differences = new String[1];
        Thread thread = new Thread(null, () -> {
            try {
                long mark = MatchIndeterminacy.mark();
                MatchDifference context = context();
                results[0] = new JsonStringMatcher(LOGGER, "[1]", MatchType.STRICT).matches(context, body);
                results[1] = MatchIndeterminacy.since(mark);
                differences[0] = String.valueOf(context.getDifferences(BODY));
                mark = MatchIndeterminacy.mark();
                results[2] = notMatcher(new JsonStringMatcher(LOGGER, "[1]", MatchType.STRICT)).matches(context(), body);
                results[3] = MatchIndeterminacy.since(mark);
            } catch (Throwable throwable) {
                failure[0] = throwable;
            }
        }, "deep-json-1mb-stack", 1024 * 1024);
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(60));
        assertThat(String.valueOf(failure[0]), failure[0] == null, is(true));
        assertThat("matches", results[0], is(false));
        assertThat("undecided: " + differences[0], results[1], is(false));
        assertThat("negated matches", results[2], is(true));
        assertThat("negated undecided", results[3], is(false));
    }

    // graphql

    private static final String VARIABLES_SCHEMA = "{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\"}}, \"required\": [\"id\"]}";

    private static GraphQLMatcher astSubsetMatcher(String variablesSchema) {
        return new GraphQLMatcher(LOGGER, graphQL("query { user { name } }", null, variablesSchema).withSelectionSetMatchType(SelectionSetMatchType.AST_SUBSET));
    }

    private static String graphQLRequest(String variables) {
        return "{\"query\": \"query { user { name email } }\"" + (variables != null ? ", \"variables\": " + variables : "") + "}";
    }

    @Test
    public void graphQLAstModesCheckTheVariablesSchema() {
        for (SelectionSetMatchType mode : new SelectionSetMatchType[]{SelectionSetMatchType.AST_SUBSET, SelectionSetMatchType.AST_EXACT}) {
            GraphQLMatcher matcher = new GraphQLMatcher(LOGGER, graphQL("query { user }", null, VARIABLES_SCHEMA).withSelectionSetMatchType(mode));
            String body = "{\"query\": \"query { user }\", \"variables\": ";
            assertMatch(mode + " valid variables", matcher, body + "{\"id\": 1}}", true, false);
            assertMatch(mode + " invalid variables", matcher, body + "{\"id\": \"abc\"}}", false, false);
        }
        assertMatch("invalid variables", astSubsetMatcher(VARIABLES_SCHEMA), graphQLRequest("{\"id\": \"abc\"}"), false, false);
        assertMatch("negated invalid variables", notMatcher(astSubsetMatcher(VARIABLES_SCHEMA)), graphQLRequest("{\"id\": \"abc\"}"), true, false);
        assertMatch("no variables", astSubsetMatcher(VARIABLES_SCHEMA), graphQLRequest(null), false, false);
        assertMatch("raw graphql body, which has no variables", astSubsetMatcher(VARIABLES_SCHEMA), "query { user { name } }", false, false);
        assertMatch("no variables schema", astSubsetMatcher(null), graphQLRequest(null), true, false);
        assertMatch("no variables schema, raw graphql body", astSubsetMatcher(null), "query { user { name } }", true, false);
    }

    @Test
    public void graphQLAstMatchThatFailsIsUndecided() {
        for (Throwable throwable : new Throwable[]{new IllegalStateException("ast match failed"), new StackOverflowError()}) {
            assertUndecidedPlainAndNegated("graphql AST match that throws " + throwable, () -> astSubsetMatcher(null).withAstMatcher(
                new GraphQLAstMatcher(graphQL("query { user { name } }").withSelectionSetMatchType(SelectionSetMatchType.AST_SUBSET)) {
                    @Override
                    public boolean matches(String actualBody) {
                        throw sneaky(throwable);
                    }
                }), graphQLRequest(null));
        }
    }

    @Test
    public void graphQLAstMatchOfAVeryLongQueryIsDecided() {
        // over 2 MB of JSON escapes (\" and \n), read out of the body without overflowing the stack
        String body = "{\"query\": \"query { user(filter: \\\"abc\\\") {" + "\\n name".repeat(300_000) + " } }\"}";
        assertThat(body.length() > 2_000_000, is(true));
        assertMatch("2 MB query", astSubsetMatcher(null), body, true, false);
        assertMatch("negated 2 MB query", notMatcher(astSubsetMatcher(null)), body, false, false);
        assertMatch("2 MB query without the expected field", notMatcher(new GraphQLMatcher(LOGGER, graphQL("query { order }").withSelectionSetMatchType(SelectionSetMatchType.AST_SUBSET))), body, true, false);
    }

    // all of

    @Test
    public void negatedAllOfBodyWithAnUndecidedComponentDoesNotMatch() {
        String schema = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"value\" type=\"xs:string\"/></xs:schema>";
        XmlSchemaMatcher undecidedComponent = new XmlSchemaMatcher(LOGGER, schema, new XmlSchemaValidator(LOGGER, schema) {
            @Override
            public SchemaProblemReport firstError(String xml) {
                throw new IllegalStateException("validation failed");
            }
        });
        List<BodyMatcher> components = List.of(undecidedComponent);
        long mark = MatchIndeterminacy.mark();
        assertThat(BodyMatching.bodyMatches(notMatcher(new AllOfBodyMatcher(components)), null, BodyMatching.of(request().withBody("<value>a</value>")), context(), null, LOGGER), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(true));

        // a decided component is still inverted
        List<BodyMatcher> decidedComponents = List.of(new XmlStringMatcher(LOGGER, XML));
        mark = MatchIndeterminacy.mark();
        assertThat(BodyMatching.bodyMatches(notMatcher(new AllOfBodyMatcher(decidedComponents)), null, BodyMatching.of(request().withBody("<other/>")), context(), null, LOGGER), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable throwable) throws T {
        throw (T) throwable;
    }
}
