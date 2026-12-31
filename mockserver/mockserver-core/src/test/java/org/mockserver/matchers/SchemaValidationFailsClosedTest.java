package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.MatchDifference.Field.BODY;
import static org.mockserver.matchers.MatchDifference.Field.HEADERS;
import static org.mockserver.matchers.NotMatcher.notMatcher;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.Not.not;
import static org.mockserver.model.NottableSchemaString.notSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;

/**
 * A schema validation that fails, rather than deciding the document is valid or invalid, is undecided:
 * it never matches, even when the matcher or the request around it is negated.
 */
public class SchemaValidationFailsClosedTest {

    // a $ref that cannot be resolved throws while validating, not while the schema is loaded
    private static final String BROKEN_REF_SCHEMA = "{\"$ref\": \"#/definitions/missing\"}";
    private static final String BROKEN_REF_ON_PROPERTY_SCHEMA = "{\"type\": \"object\", \"properties\": {\"a\": {\"$ref\": \"#/definitions/missing\"}}}";
    private static final String XML_SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"value\" type=\"xs:string\"/></xs:schema>";

    private static MockServerLogger logger(long regexMatchingTimeoutMillis) {
        return new MockServerLogger(configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis), SchemaValidationFailsClosedTest.class);
    }

    private static MatchDifference context(MatchDifference.Field field) {
        MatchDifference context = new MatchDifference(true, request());
        context.currentField(field);
        return context;
    }

    private static XmlSchemaMatcher xmlSchemaMatcherWhoseValidationThrows(MockServerLogger logger, Throwable throwable) {
        return new XmlSchemaMatcher(logger, XML_SCHEMA, new XmlSchemaValidator(logger, XML_SCHEMA) {
            @Override
            public SchemaProblemReport firstError(String xml) throws Exception {
                if (throwable instanceof Exception) {
                    throw (Exception) throwable;
                }
                throw (Error) throwable;
            }
        });
    }

    // xml schema

    @Test
    public void xmlSchemaWhoseValidationThrowsIsUndecided() {
        for (long timeoutMillis : new long[]{0L, 5_000L}) {
            MatchDifference context = context(BODY);
            long mark = MatchIndeterminacy.mark();
            assertThat("timeout " + timeoutMillis, xmlSchemaMatcherWhoseValidationThrows(logger(timeoutMillis), new IllegalStateException("parser failed")).matches(context, "<value>a</value>"), is(false));
            assertThat("timeout " + timeoutMillis, MatchIndeterminacy.since(mark), is(true));
            assertThat(context.getDifferences(BODY), hasItem(containsString("xml schema match undecided")));
            assertThat(context.getDifferences(BODY), hasItem(containsString("the schema cannot be checked, because the check stopped: parser failed")));
            assertThat(context.getDifferences(BODY), org.hamcrest.Matchers.not(hasItem(containsString("Exception"))));
            assertThat(context.getSchemaProblems(BODY).get(0).getKind(), is(SchemaProblem.Kind.UNDECIDED));
            assertThat(context.getSchemaProblems(BODY).get(0).getSchemaType(), is(SchemaProblem.SchemaType.XML_SCHEMA));
        }
    }

    @Test
    public void negatedXmlSchemaWhoseValidationThrowsDoesNotMatch() {
        for (long timeoutMillis : new long[]{0L, 5_000L}) {
            for (Throwable throwable : new Throwable[]{new IllegalStateException("parser failed"), new StackOverflowError("parser overflowed")}) {
                MatchDifference context = context(BODY);
                assertThat("timeout " + timeoutMillis + " " + throwable,
                    notMatcher(xmlSchemaMatcherWhoseValidationThrows(logger(timeoutMillis), throwable)).matches(context, "<value>a</value>"), is(false));
                assertThat(context.getDifferences(BODY), hasItem(containsString("never matches, even when negated")));
            }
        }
    }

    @Test
    public void xmlSchemaValidationThatPassesTheTimeoutIsReportedAsUndecided() {
        CountDownLatch release = new CountDownLatch(1);
        try {
            MockServerLogger logger = logger(1L);
            XmlSchemaMatcher held = new XmlSchemaMatcher(logger, XML_SCHEMA, new XmlSchemaValidator(logger, XML_SCHEMA) {
                @Override
                public SchemaProblemReport firstError(String xml) throws Exception {
                    release.await(30, TimeUnit.SECONDS);
                    return super.firstError(xml);
                }
            });
            MatchDifference context = context(BODY);
            assertThat(held.matches(context, "<value>a</value>"), is(false));
            assertThat(context.getDifferences(BODY), hasItem(containsString("xml schema match undecided because:")));
            assertThat(context.getDifferences(BODY), hasItem(containsString("    the schema cannot be checked, because the check did not finish within regexMatchingTimeoutMillis (1 ms), so it never matches, even when negated; simplify the schema's patterns, or raise mockserver.regexMatchingTimeoutMillis")));
            assertThat(context.getDifferences(BODY), org.hamcrest.Matchers.not(hasItem(containsString("failed"))));
            assertThat(context.getSchemaProblems(BODY).get(0).getKind(), is(SchemaProblem.Kind.UNDECIDED));
            assertThat(MismatchRemediation.hint(BODY, context.getDifferences(BODY), context.getSchemaProblems(BODY)),
                is("the expectation's body schema cannot be checked, so the expectation never matches: correct the schema"));
        } finally {
            release.countDown();
        }
    }

    @Test
    public void xmlSchemaThatDecidesIsUnchanged() {
        long mark = MatchIndeterminacy.mark();
        assertThat(new XmlSchemaMatcher(logger(5_000L), XML_SCHEMA).matches(null, "<value>a</value>"), is(true));
        assertThat(notMatcher(new XmlSchemaMatcher(logger(5_000L), XML_SCHEMA)).matches(null, "<other/>"), is(true));
        assertThat("a document that is not xml is invalid", notMatcher(new XmlSchemaMatcher(logger(5_000L), XML_SCHEMA)).matches(null, "not xml"), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void xmlWithAnUnsupportedEncodingIsInvalidNotUndecided() {
        String xml = "<?xml version=\"1.0\" encoding=\"x-unknown\"?><value>a</value>";
        for (long timeoutMillis : new long[]{0L, 5_000L}) {
            long mark = MatchIndeterminacy.mark();
            assertThat("timeout " + timeoutMillis, new XmlSchemaMatcher(logger(timeoutMillis), XML_SCHEMA).matches(null, xml), is(false));
            assertThat("timeout " + timeoutMillis, notMatcher(new XmlSchemaMatcher(logger(timeoutMillis), XML_SCHEMA)).matches(null, xml), is(true));
            assertThat("timeout " + timeoutMillis, MatchIndeterminacy.since(mark), is(false));
        }
    }

    // json schema body

    @Test
    public void jsonSchemaWhoseValidationThrowsIsUndecided() {
        MatchDifference context = context(BODY);
        long mark = MatchIndeterminacy.mark();
        assertThat(new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_SCHEMA).matches(context, "{\"a\": 1}"), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(true));
        assertThat(context.getDifferences(BODY), hasItem(containsString("json schema match undecided")));
        assertThat(context.getDifferences(BODY), hasItem(containsString("its $ref \"#/definitions/missing\" does not resolve to anything in the schema")));
        assertThat(context.getDifferences(BODY), org.hamcrest.Matchers.not(hasItem(containsString("Exception"))));
        assertThat(context.getSchemaProblems(BODY).get(0).getKind(), is(SchemaProblem.Kind.UNDECIDED));
    }

    @Test
    public void negatedJsonSchemaWhoseValidationThrowsDoesNotMatch() {
        MatchDifference context = context(BODY);
        assertThat(notMatcher(new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_SCHEMA)).matches(context, "{\"a\": 1}"), is(false));
        assertThat(notMatcher(new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_ON_PROPERTY_SCHEMA)).matches(null, "{\"a\": 1}"), is(false));
        assertThat(context.getDifferences(BODY), hasItem(containsString("never matches, even when negated")));
    }

    @Test
    public void jsonSchemaThatDecidesIsUnchanged() {
        long mark = MatchIndeterminacy.mark();
        assertThat("the broken $ref is never reached", new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_ON_PROPERTY_SCHEMA).matches(null, "{\"b\": 1}"), is(true));
        assertThat("an array is not an object", notMatcher(new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_ON_PROPERTY_SCHEMA)).matches(null, "[1]"), is(true));
        assertThat("a document that is not json is invalid", notMatcher(new JsonSchemaMatcher(logger(5_000L), BROKEN_REF_SCHEMA)).matches(null, "not json {"), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    @Test
    public void jsonSchemaValidatorStillReportsAFailedValidationAsAnError() {
        assertThat(new JsonSchemaValidator(new MockServerLogger(), BROKEN_REF_SCHEMA).isValid("{\"a\": 1}", false), startsWith("1 error:" + NEW_LINE + " - the schema cannot be checked, because its $ref"));
    }

    // parameter, header and cookie schemas

    @Test
    public void parameterSchemaWhoseValidationThrowsIsUndecided() {
        MatchDifference context = context(HEADERS);
        long mark = MatchIndeterminacy.mark();
        assertThat(schemaString(BROKEN_REF_SCHEMA).matches(new MockServerLogger(), context, "1"), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(true));
        assertThat(context.getDifferences(HEADERS), hasItem(containsString("schema match undecided")));
    }

    @Test
    public void negatedParameterSchemaWhoseValidationThrowsDoesNotMatch() {
        MatchDifference context = context(HEADERS);
        NottableSchemaString negated = notSchema(BROKEN_REF_SCHEMA);
        assertThat(negated.matches(new MockServerLogger(), context, "1"), is(false));
        assertThat(context.getDifferences(HEADERS), hasItem(containsString("never matches, even when negated")));
    }

    @Test
    public void parameterSchemaThatDecidesIsUnchanged() {
        long mark = MatchIndeterminacy.mark();
        assertThat(schemaString("{\"type\": \"number\"}").matches("1"), is(true));
        assertThat(notSchema("{\"type\": \"number\"}").matches("abc"), is(true));
        assertThat(MatchIndeterminacy.since(mark), is(false));
    }

    // json-rpc params and graphql variables schemas

    @Test
    public void jsonRpcParamsSchemaWhoseValidationThrowsDoesNotMatch() {
        String body = "{\"jsonrpc\": \"2.0\", \"method\": \"tools/call\", \"params\": {\"a\": 1}, \"id\": 1}";
        MatchDifference context = context(BODY);
        long mark = MatchIndeterminacy.mark();
        assertThat(new JsonRpcMatcher(logger(5_000L), "tools/call", BROKEN_REF_SCHEMA).matches(context, body), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(true));
        assertThat(context.getDifferences(BODY), hasItem(containsString("json-rpc params schema validation undecided")));
        assertThat(context.getDifferences(BODY), hasItem(containsString("the schema cannot be checked, because its $ref")));
        assertThat(context.getDifferences(BODY), org.hamcrest.Matchers.not(hasItem(containsString("Exception"))));
        assertThat(notMatcher(new JsonRpcMatcher(logger(5_000L), "tools/call", BROKEN_REF_SCHEMA)).matches(null, body), is(false));

        assertThat("control: params that fail a working schema match the negated matcher",
            notMatcher(new JsonRpcMatcher(logger(5_000L), "tools/call", "{\"type\": \"array\"}")).matches(null, body), is(true));
    }

    @Test
    public void graphQLVariablesSchemaWhoseValidationThrowsDoesNotMatch() {
        String body = "{\"query\": \"query { a }\", \"variables\": {\"a\": 1}}";
        MatchDifference context = context(BODY);
        long mark = MatchIndeterminacy.mark();
        assertThat(new GraphQLMatcher(logger(5_000L), "query { a }", null, BROKEN_REF_SCHEMA).matches(context, body), is(false));
        assertThat(MatchIndeterminacy.since(mark), is(true));
        assertThat(context.getDifferences(BODY), hasItem(containsString("graphql variables schema validation undecided")));
        assertThat(context.getDifferences(BODY), hasItem(containsString("the schema cannot be checked, because its $ref")));
        assertThat(context.getDifferences(BODY), org.hamcrest.Matchers.not(hasItem(containsString("Exception"))));
        assertThat(notMatcher(new GraphQLMatcher(logger(5_000L), "query { a }", null, BROKEN_REF_SCHEMA)).matches(null, body), is(false));

        assertThat("control: variables that fail a working schema match the negated matcher",
            notMatcher(new GraphQLMatcher(logger(5_000L), "query { a }", null, "{\"type\": \"array\"}")).matches(null, body), is(true));
    }

    // quadratic backtracking that the deadline guard stops at the 1ms timeout, so it is undecided however the thread is scheduled
    private static final String CATASTROPHIC_PATTERN = "(a+)+y";
    private static final String CATASTROPHIC_INPUT = "a".repeat(4096) + "z";

    @Test
    public void negatedJsonRpcMethodRegexThatPassesTheTimeoutDoesNotMatch() {
        String body = "{\"jsonrpc\": \"2.0\", \"method\": \"" + CATASTROPHIC_INPUT + "\", \"id\": 1}";
        assertThat(notMatcher(new JsonRpcMatcher(logger(1L), CATASTROPHIC_PATTERN, null)).matches(null, body), is(false));
    }

    @Test
    public void negatedGraphQLOperationNameRegexThatPassesTheTimeoutDoesNotMatch() {
        String body = "{\"query\": \"query { a }\", \"operationName\": \"" + CATASTROPHIC_INPUT + "\"}";
        assertThat(notMatcher(new GraphQLMatcher(logger(1L), "query { a }", CATASTROPHIC_PATTERN, null)).matches(null, body), is(false));
    }

    // through request matching, where a negated request or a negated header value wraps the schema

    private static HttpRequestPropertiesMatcher requestMatcher(HttpRequest expected) {
        Configuration configuration = configuration();
        HttpRequestPropertiesMatcher matcher = new HttpRequestPropertiesMatcher(configuration, new MockServerLogger(configuration, SchemaValidationFailsClosedTest.class));
        matcher.update(new Expectation(expected));
        return matcher;
    }

    @Test
    public void negatedRequestWithABodySchemaWhoseValidationThrowsDoesNotMatch() {
        HttpRequest actual = request().withMethod("POST").withPath("/some_path").withBody("{\"a\": 1}");
        assertThat(requestMatcher(request().withPath("/some_path").withBody(jsonSchema(BROKEN_REF_SCHEMA))).matches(null, actual), is(false));
        assertThat(requestMatcher(not(request().withPath("/some_path").withBody(jsonSchema(BROKEN_REF_SCHEMA)))).matches(null, actual), is(false));

        assertThat("control: a negated request whose body fails a working schema matches",
            requestMatcher(not(request().withPath("/some_path").withBody(jsonSchema("{\"type\": \"array\"}")))).matches(null, actual), is(true));
    }

    @Test
    public void requestWithANegatedHeaderSchemaWhoseValidationThrowsDoesNotMatch() {
        HttpRequest actual = request().withPath("/some_path").withHeader("x-check", "1");
        assertThat(requestMatcher(request().withPath("/some_path").withHeader(header(string("x-check"), notSchema(BROKEN_REF_SCHEMA)))).matches(null, actual), is(false));

        assertThat("control: a header that fails a working negated schema matches",
            requestMatcher(request().withPath("/some_path").withHeader(header(string("x-check"), notSchema("{\"type\": \"number\", \"minimum\": 5}")))).matches(null, actual), is(true));
    }
}
