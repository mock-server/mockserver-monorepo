package org.mockserver.serialization;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Cookie;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.NottableDateTimeString;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.model.NottableString;
import org.mockserver.serialization.java.ExpectationToJavaSerializer;
import org.mockserver.state.ExpectationEntry;
import org.mockserver.validator.SchemaProblem;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;

/**
 * A header, query, path or cookie matcher keeps what the user wrote through every serialisation, and one with
 * nothing to match on is refused when it is saved rather than failing every request with a 500.
 */
public class MatcherValueSerializationTest {

    private static final String OPTIONAL_SCHEMA = "{\"optional\": true, \"schema\": {\"type\": \"string\", \"pattern\": \"^X-Trace$\"}}";
    private final MockServerLogger mockServerLogger = new MockServerLogger(MatcherValueSerializationTest.class);
    private final ExpectationSerializer serializer = new ExpectationSerializer(mockServerLogger);

    private static String expectation(String httpRequest) {
        return "{\"httpRequest\": " + httpRequest + ", \"httpResponse\": {\"body\": \"hit\"}}";
    }

    private Expectation roundTrip(String httpRequest) {
        return serializer.deserialize(serializer.serialize(serializer.deserialize(expectation(httpRequest))));
    }

    // refused as the house error format says: where the value is, what it needs, and how to fix it
    private static void assertRefused(String json, Throwable error, String location, String because) {
        assertThat(json, error, instanceOf(MockServerErrorException.class));
        SchemaProblem problem = ((MockServerErrorException) error).getError().getProblems().get(0);
        assertThat(json, problem.getLocation(), is(location));
        assertThat(json, problem.getMessage(), is("needs a non-empty value, a schema, or one of before, after or equalToDateTime" + because));
        assertThat(json, problem.getHint(), is("give the value, schema or date-time comparison to match, or remove it"));
    }

    private HttpRequestMatcher matcher(Expectation expectation) {
        return new MatcherBuilder(Configuration.configuration(), mockServerLogger).transformsToMatcher(expectation);
    }

    // ---- optional with a schema ----

    @Test
    public void shouldKeepAnOptionalSchemaHeaderNameThroughSerialisation() {
        String httpRequest = "{\"path\": \"/a\", \"headers\": [{\"name\": " + OPTIONAL_SCHEMA + ", \"values\": [\"abc\"]}]}";

        Expectation saved = serializer.deserialize(expectation(httpRequest));
        String json = serializer.serialize(saved);
        Expectation restored = serializer.deserialize(json);

        NottableString name = ((HttpRequest) restored.getHttpRequest()).getHeaders().getEntries().get(0).getName();
        assertThat(name, instanceOf(NottableSchemaString.class));
        assertThat(name.isOptional(), is(true));
        assertThat(json, containsString("\"optional\" : true"));
        assertThat(serializer.serialize(restored), is(json));
        // the optional name lets a request without the header match, before and after the round trip
        assertThat(matcher(saved).matches(null, request().withPath("/a")), is(true));
        assertThat(matcher(restored).matches(null, request().withPath("/a")), is(true));
        assertThat(matcher(restored).matches(null, request().withPath("/a").withHeader("X-Trace", "xyz")), is(false));
    }

    @Test
    public void shouldKeepAnOptionalSchemaNameWhenSentToAnotherClusterNode() throws Exception {
        Expectation saved = serializer.deserialize(expectation("{\"path\": \"/a\", \"headers\": [{\"name\": " + OPTIONAL_SCHEMA + ", \"values\": [\"abc\"]}]}"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ExpectationEntry(saved));
        }

        ExpectationEntry received;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            received = (ExpectationEntry) in.readObject();
        }

        NottableString name = ((HttpRequest) received.getExpectation().getHttpRequest()).getHeaders().getEntries().get(0).getName();
        assertThat(name, instanceOf(NottableSchemaString.class));
        assertThat(name.isOptional(), is(true));
    }

    @Test
    public void shouldKeepOptionalAndNotOnSchemaValuesOfHeadersQueryPathAndCookies() {
        String valueMatcher = "{\"not\": true, \"optional\": true, \"schema\": {\"type\": \"string\"}}";
        Expectation restored = roundTrip("{\"path\": \"/a/{id}\","
            + " \"headers\": {\"X\": [" + valueMatcher + "]},"
            + " \"queryStringParameters\": {\"q\": [" + valueMatcher + "]},"
            + " \"pathParameters\": {\"id\": [" + valueMatcher + "]},"
            + " \"cookies\": {\"c\": " + valueMatcher + "}}");
        HttpRequest request = (HttpRequest) restored.getHttpRequest();

        List<NottableString> values = new ArrayList<>();
        values.add(request.getHeaders().getEntries().get(0).getValues().get(0));
        values.add(request.getQueryStringParameters().getEntries().get(0).getValues().get(0));
        values.add(request.getPathParameters().getEntries().get(0).getValues().get(0));
        values.add(request.getCookies().getEntries().get(0).getValue());
        for (NottableString value : values) {
            assertThat(value, instanceOf(NottableSchemaString.class));
            assertThat(value.isOptional(), is(true));
            assertThat(value.isNot(), is(true));
        }
    }

    @Test
    public void shouldKeepOptionalSchemaAndDateTimeNamesOfCookiesAndParameters() {
        Expectation restored = roundTrip("{\"path\": \"/a\","
            + " \"cookies\": [{\"name\": " + OPTIONAL_SCHEMA + ", \"value\": \"y\"}],"
            + " \"queryStringParameters\": [{\"name\": {\"not\": true, \"schema\": {\"type\": \"string\"}}, \"values\": [\"y\"]}],"
            + " \"headers\": [{\"name\": {\"after\": \"now -1 days\"}, \"values\": [\"y\"]}]}");
        HttpRequest request = (HttpRequest) restored.getHttpRequest();

        NottableString cookieName = request.getCookies().getEntries().get(0).getName();
        assertThat(cookieName, instanceOf(NottableSchemaString.class));
        assertThat(cookieName.isOptional(), is(true));
        NottableString queryName = request.getQueryStringParameters().getEntries().get(0).getName();
        assertThat(queryName, instanceOf(NottableSchemaString.class));
        assertThat(queryName.isNot(), is(true));
        assertThat(request.getHeaders().getEntries().get(0).getName(), instanceOf(NottableDateTimeString.class));
    }

    @Test
    public void shouldKeepAValidMatcherJsonByteForByte() {
        String json = serializer.serialize(serializer.deserialize(expectation("{\"path\": \"/a\","
            + " \"headers\": {\"!X\": [\"?y\"], \"Z\": [{\"not\": true, \"schema\": {\"type\": \"string\"}}]},"
            + " \"cookies\": {\"c\": \"v\"}}")));

        assertThat(json, containsString("\"headers\" : {\n"
            + "      \"Z\" : [ {\n"
            + "        \"not\" : true,\n"
            + "        \"schema\" : {\n"
            + "          \"type\" : \"string\"\n"
            + "        }\n"
            + "      } ],\n"
            + "      \"!X\" : [ \"?y\" ]\n"
            + "    },\n"
            + "    \"cookies\" : {\n"
            + "      \"c\" : \"v\"\n"
            + "    }"));
        assertThat(json, not(containsString("optional")));
    }

    @Test
    public void shouldGenerateJavaThatBuildsAnOptionalSchema() {
        Expectation expectation = serializer.deserialize(expectation("{\"path\": \"/a\","
            + " \"headers\": [{\"name\": {\"optional\": true, \"schema\": {\"type\": \"string\"}}, \"values\": [\"y\"]}],"
            + " \"cookies\": {\"c\": {\"not\": true, \"schema\": {\"type\": \"string\"}}}}"));

        String java = new ExpectationToJavaSerializer().serialize(1, expectation);

        assertThat(java, containsString("new Header(NottableSchemaString.schemaString(\"{\\n  \\\"type\\\" : \\\"string\\\"\\n}\", false, true), string(\"y\"))"));
        assertThat(java, containsString("new Cookie(string(\"c\"), NottableSchemaString.schemaString(\"{\\n  \\\"type\\\" : \\\"string\\\"\\n}\", true, false))"));
    }

    // ---- a matcher with nothing to match on ----

    @Test
    public void shouldRefuseAHeaderQueryPathOrBodyParameterValueWithNothingToMatchOn() {
        String[][] cases = {
            {"{\"path\": \"/a\", \"headers\": {\"X\": [{\"not\": true}]}}", "$.httpRequest.headers[\"X\"][0]"},
            {"{\"path\": \"/a\", \"headers\": {\"X\": [\"y\", {}]}}", "$.httpRequest.headers[\"X\"][1]"},
            {"{\"path\": \"/a\", \"headers\": {\"X\": {\"values\": [{\"value\": \"\"}]}}}", "$.httpRequest.headers[\"X\"][0]"},
            {"{\"path\": \"/a\", \"headers\": {\"X\": [{\"not\": true, \"value\": \"\"}]}}", "$.httpRequest.headers[\"X\"][0]"},
            {"{\"path\": \"/a\", \"headers\": [{\"name\": \"X\", \"values\": [{\"parameterStyle\": \"SIMPLE\"}]}]}", "$.httpRequest.headers[\"X\"][0]"},
            {"{\"path\": \"/a\", \"queryStringParameters\": {\"q\": [{\"not\": true}]}}", "$.httpRequest.queryStringParameters[\"q\"][0]"},
            {"{\"path\": \"/a/{id}\", \"pathParameters\": {\"id\": [{}]}}", "$.httpRequest.pathParameters[\"id\"][0]"},
            {"{\"path\": \"/a\", \"body\": {\"type\": \"PARAMETERS\", \"parameters\": {\"p\": [{\"not\": true}]}}}", "$.httpRequest.body.parameters[\"p\"][0]"},
        };
        for (String[] refused : cases) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> serializer.deserialize(expectation(refused[0])));
            assertRefused(refused[0], error, refused[1], ", as no request could match it");
        }
    }

    @Test
    public void shouldRefuseANameOrPathWithNothingToMatchOn() {
        String[][] cases = {
            {"{\"path\": \"/a\", \"headers\": [{\"name\": \"X\", \"values\": [\"y\"]}, {\"name\": {\"not\": true}, \"values\": [\"y\"]}]}", "$.httpRequest.headers[1].name"},
            {"{\"path\": \"/a\", \"queryStringParameters\": [{\"name\": {}, \"values\": [\"y\"]}]}", "$.httpRequest.queryStringParameters[0].name"},
            {"{\"path\": \"/a\", \"cookies\": [{\"name\": {\"not\": true}, \"value\": \"y\"}]}", "$.httpRequest.cookies[0].name"},
            {"{\"path\": {\"not\": true}}", "$.httpRequest.path"},
            {"{\"path\": {}}", "$.httpRequest.path"},
            {"{\"path\": {\"not\": true, \"value\": \"\"}}", "$.httpRequest.path"},
        };
        for (String[] refused : cases) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> serializer.deserialize(expectation(refused[0])));
            assertRefused(refused[0], error, refused[1], "");
        }
    }

    @Test
    public void shouldRefuseAVerificationOrRequestMatcherWithNothingToMatchOn() {
        String requestMatcher = "{\"path\": \"/a\", \"headers\": {\"X\": [{\"not\": true}]}}";

        IllegalArgumentException retrieve = assertThrows(IllegalArgumentException.class, () -> new RequestDefinitionSerializer(mockServerLogger).deserialize(requestMatcher));
        IllegalArgumentException verify = assertThrows(IllegalArgumentException.class, () -> new VerificationSerializer(mockServerLogger).deserialize("{\"httpRequest\": " + requestMatcher + ", \"times\": {\"atLeast\": 1}}"));

        assertRefused(requestMatcher, retrieve, "$.headers[\"X\"][0]", ", as no request could match it");
        assertRefused(requestMatcher, verify, "$.httpRequest.headers[\"X\"][0]", ", as no request could match it");
    }

    @Test
    public void shouldStillAcceptWhatMatchesWithNothingToMatchOn() {
        // an optional value, a method and a cookie value each match any value, as they did before
        Expectation optionalValue = roundTrip("{\"path\": \"/a\", \"headers\": {\"X\": [{\"optional\": true}]}}");
        assertThat(matcher(optionalValue).matches(null, request().withPath("/a").withHeader("X", "y")), is(true));

        Expectation anyMethod = roundTrip("{\"method\": {\"not\": true}, \"path\": \"/a\"}");
        assertThat(matcher(anyMethod).matches(null, request().withMethod("DELETE").withPath("/a")), is(true));
        Expectation anyMethodWithEmptyValue = roundTrip("{\"method\": {\"not\": true, \"value\": \"\"}, \"path\": \"/a\"}");
        assertThat(matcher(anyMethodWithEmptyValue).matches(null, request().withMethod("DELETE").withPath("/a")), is(true));

        Expectation anyPath = roundTrip("{\"path\": {\"optional\": true}}");
        assertThat(matcher(anyPath).matches(null, request().withPath("/b")), is(true));
    }

    @Test
    public void shouldKeepAValueWithNothingToMatchOnWhereARequestCanStillMatch() {
        // 9.4.1 matched a request without q and answered any other with a 500; the value now matches no value, as "!" does
        Expectation saved = serializer.deserialize(expectation("{\"path\": \"/a\", \"queryStringParameters\": {\"?q\": [{\"not\": true}]}}"));
        String json = serializer.serialize(saved);

        Expectation restored = serializer.deserialize(json);

        assertThat(json, containsString("\"?q\" : [ \"!\" ]"));
        for (Expectation expectation : new Expectation[]{saved, restored}) {
            assertThat(matcher(expectation).matches(null, request().withPath("/a")), is(true));
            assertThat(matcher(expectation).matches(null, request().withPath("/a").withQueryStringParameter("q", "y")), is(false));
        }
    }

    @Test
    public void shouldRefuseAResponseHeaderOrCookieWithNothingToSend() {
        // 9.4.1 saved these, then sent only a status line and never finished the response
        String[][] cases = {
            {"{\"headers\": {\"X\": [\"y\", {\"not\": true}]}}", "$.httpResponse.headers[\"X\"][1]"},
            {"{\"cookies\": {\"c\": {\"not\": true}}}", "$.httpResponse.cookies[\"c\"]"},
        };
        for (String[] refused : cases) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> serializer.deserialize("{\"httpRequest\": {\"path\": \"/a\"}, \"httpResponse\": " + refused[0] + "}"));
            assertRefused(refused[0], error, refused[1], "");
        }
    }

    @Test
    public void shouldGenerateJavaForACookieValueWithNothingToMatchOn() {
        Expectation expectation = serializer.deserialize(expectation("{\"path\": \"/a\", \"cookies\": {\"c\": {\"not\": true}}}"));

        assertThat(new ExpectationToJavaSerializer().serialize(1, expectation), containsString("new Cookie(string(\"c\"), string(\"\"))"));
    }

    @Test
    public void shouldGenerateJavaForAMethodAndPathThatMatchNone() {
        Expectation expectation = serializer.deserialize(expectation("{\"method\": \"!\", \"path\": \"!\"}"));

        String java = new ExpectationToJavaSerializer().serialize(1, expectation);

        assertThat(java, containsString(".withMethod(not(\"\"))"));
        assertThat(java, containsString(".withPath(not(\"\"))"));
    }

    @Test
    public void shouldKeepWhatHasNothingToMatchOnInsideANestedRequestMatcher() {
        // 9.4.1 matched /b through the other member, and answered /a with a 500
        String[] nested = {
            "{\"anyOf\": [{\"path\": \"/a\", \"headers\": {\"X\": [{\"not\": true}]}}, {\"path\": \"/b\"}]}",
            "{\"anyOf\": [{\"path\": \"/a\", \"headers\": [{\"name\": {\"not\": true}, \"values\": [\"y\"]}]}, {\"path\": \"/b\"}]}",
            "{\"anyOf\": [{\"path\": \"/a\", \"body\": {\"type\": \"PARAMETERS\", \"parameters\": {\"p\": [{\"not\": true}]}}}, {\"path\": \"/b\"}]}",
            "{\"anyOf\": [{\"path\": {\"not\": true}}, {\"path\": \"/b\"}]}",
            "{\"if\": {\"path\": \"/a\"}, \"then\": {\"headers\": {\"X\": [{\"not\": true}]}}, \"else\": {\"path\": \"/b\"}}",
            "{\"anyOf\": [{\"anyOf\": [{\"path\": \"/a\", \"headers\": {\"X\": [{\"not\": true}]}}, {\"path\": \"/b\"}]}]}",
        };
        for (String httpRequest : nested) {
            Expectation saved = serializer.deserialize(expectation(httpRequest));
            Expectation restored = serializer.deserialize(serializer.serialize(saved));

            for (Expectation expectation : new Expectation[]{saved, restored}) {
                assertThat(httpRequest, matcher(expectation).matches(null, request().withPath("/b")), is(true));
                assertThat(httpRequest, matcher(expectation).matches(null, request().withPath("/a").withHeader("X", "y")
                    .withHeader("Content-Type", "application/x-www-form-urlencoded").withBody("p=y")), is(false));
            }
        }
    }

    @Test
    public void shouldRoundTripACookieValueWithNothingToMatchOnAsAnyValue() {
        Expectation saved = serializer.deserialize(expectation("{\"path\": \"/a\", \"cookies\": {\"c\": {\"not\": true}}}"));
        String json = serializer.serialize(saved);

        Expectation restored = serializer.deserialize(json);

        assertThat(json, containsString("\"c\" : \"\""));
        for (Expectation expectation : new Expectation[]{saved, restored}) {
            assertThat(matcher(expectation).matches(null, request().withPath("/a").withCookie(new Cookie("c", "y"))), is(true));
            assertThat(matcher(expectation).matches(null, request().withPath("/a")), is(false));
        }
    }

    @Test
    public void shouldLoadTheOtherExpectationsOfAFileWithOneThatHasNothingToMatchOn() {
        String file = "[" + expectation("{\"path\": \"/good\"}") + ", "
            + expectation("{\"path\": \"/bad\", \"headers\": {\"X\": [{\"not\": true}]}}") + ", "
            + expectation("{\"path\": \"/also-good\"}") + "]";
        List<String> errors = new ArrayList<>();

        Expectation[] loaded = serializer.deserializeArrayDroppingInvalidEntries(file, (entry, expectations) -> expectations, (entry, error) -> errors.add(error));

        assertThat(loaded.length, is(2));
        assertThat(((HttpRequest) loaded[0].getHttpRequest()).getPath().getValue(), is("/good"));
        assertThat(((HttpRequest) loaded[1].getHttpRequest()).getPath().getValue(), is("/also-good"));
        assertThat(errors.size(), is(1));
        assertThat(errors.get(0), containsString("$.httpRequest.headers[\"X\"][0]: needs a non-empty value"));
    }
}
