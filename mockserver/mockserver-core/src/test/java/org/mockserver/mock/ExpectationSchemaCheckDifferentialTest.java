package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatcherBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.model.*;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.AnyOfRequestDefinition.requestAnyOf;
import static org.mockserver.model.ConditionalRequestDefinition.requestIf;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableOptionalString.optional;
import static org.mockserver.model.NottableSchemaString.notSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.not;
import static org.mockserver.model.NottableString.string;

/**
 * Every expectation {@link ExpectationSchemaCheck} refuses already could not work before the check existed: a schema
 * of it did not compile, so it could not be built, or it matched no request, each one failing or undecided. The one
 * exception is a JSON Schema body, which also matches a request whose body is the schema's own text. The corpus puts
 * each kind of schema mistake in each place an expectation holds a schema, including where a request can match
 * without passing it: negated, under an optional key, one of several {@code MATCHING_KEY} values, a {@code MATCHING_KEY}
 * regex, numeric-comparison or accept key that selects another key's values, a {@code MATCHING_KEY} literal key beside a
 * negated key with values, which it also selects, one of several {@code anyOf} branches, a conditional branch, a path
 * schema with path parameters, a path parameter with no path and a {@code nullable} schema, which a blank value
 * matches. A schema that does not compile is refused wherever it is.
 */
public class ExpectationSchemaCheckDifferentialTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    static final Map<String, String> DEFECTS = new LinkedHashMap<>();
    static final Map<String, Function<String, RequestDefinition>> POSITIONS = new LinkedHashMap<>();
    // every request a server receives has a method and a path, and a matcher with either matches one without it
    static final List<HttpRequest> REQUESTS = List.of(
        request("/a").withMethod("GET"),
        request("/a").withMethod("POST").withHeader("x-id", "abc").withQueryStringParameter("q", "abc").withCookie("c", "abc").withBody("\"abc\""),
        request("/a").withMethod("GET").withHeader("x-id", "1").withQueryStringParameter("q", "1").withCookie("c", "1").withBody("1"),
        request("/a").withMethod("PUT").withHeader("x-id", "abc").withBody("{\"id\": 1}"),
        request("/a").withMethod("POST").withHeader("content-type", "application/x-www-form-urlencoded").withBody("f=abc"),
        request("/b").withMethod("DELETE").withHeader("x-id", "1").withBody("{}"),
        request("/a").withMethod("GET").withHeader("x-id", "").withQueryStringParameter("q", "").withCookie("c", ""),
        request("/a").withMethod("POST").withHeader("content-type", "application/x-www-form-urlencoded").withBody("f="),
        request("/a/1").withMethod("GET").withHeader("x-id", "abc"),
        request("/a/abc").withMethod("GET").withHeader("X-ID", "abc"),
        request("/a").withMethod("GET").withHeader("x-id", "abc").withHeader("y", "abc"),
        request("/a").withMethod("GET").withHeader("6", "abc").withHeader("text/plain", "abc")
    );

    static {
        DEFECTS.put("valid", "{\"type\": \"string\"}");
        DEFECTS.put("unknown type", "{\"type\": \"integr\"}");
        DEFECTS.put("unknown type in allOf", "{\"allOf\": [{\"type\": \"integr\"}]}");
        DEFECTS.put("dangling ref", "{\"$ref\": \"#/definitions/missing\"}");
        DEFECTS.put("ref loop", "{\"$ref\": \"#\"}");
        DEFECTS.put("remote ref", "{\"$ref\": \"http://192.0.2.1/x.json\"}");
        DEFECTS.put("bad pattern", "{\"type\": \"string\", \"pattern\": \"([a\"}");
        DEFECTS.put("nullable unknown type", "{\"type\": \"integr\", \"nullable\": true}");
        DEFECTS.put("nullable dangling ref", "{\"$ref\": \"#/definitions/missing\", \"nullable\": true}");
        DEFECTS.put("nullable as text", "{\"type\": \"integr\", \"nullable\": \"true\"}");
        DEFECTS.put("nested nullable", "{\"allOf\": [{\"type\": \"integr\", \"nullable\": true}]}");
        DEFECTS.put("array schema", "[1, 2]");
        DEFECTS.put("not JSON", "{\"type\": ");
        DEFECTS.put("ref deeper than the schema", "{\"$ref\": \"#/definitions/" + "a/".repeat(1_001) + "a\"}");

        POSITIONS.put("header", s -> request().withHeader(Header.header(string("x-id"), schemaString(s))));
        POSITIONS.put("negated header value", s -> request().withHeader(Header.header(string("x-id"), notSchema(s))));
        POSITIONS.put("negated header name", s -> request().withHeader(Header.header(not("x-id"), schemaString(s))));
        POSITIONS.put("optional header", s -> request().withHeader(Header.header(optional("x-id"), schemaString(s))));
        POSITIONS.put("matching-key header with another value", s -> request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(s), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header alone", s -> request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(s))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header beside a key differing in case", s -> request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(s)), Header.header("X-ID", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header regex key covering a literal key", s -> request().withHeaders(new Headers(Header.header(string("x-.*"), schemaString(s)), Header.header("x-id", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header regex key covering a literal key, read from JSON", s -> fromJson(request().withHeaders(new Headers(Header.header(string("x-.*"), schemaString(s)), Header.header("x-id", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY))));
        POSITIONS.put("matching-key query regex key covering a literal key", s -> request().withQueryStringParameters(new Parameters(Parameter.param(string("q.*"), schemaString(s)), Parameter.param("q", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header beside a negated key with values", s -> request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(s)), Header.header(not("y"), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header beside another negated key with values", s -> request().withHeaders(new Headers(Header.header(string("x-id"), schemaString(s)), Header.header(not("z"), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key query beside a negated key with values", s -> request().withQueryStringParameters(new Parameters(Parameter.param(string("q"), schemaString(s)), Parameter.param(not("z"), string("abc"))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header numeric-comparison key", s -> request().withHeaders(new Headers(Header.header(string("> 5"), schemaString(s)), Header.header("6", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("matching-key header accept key", s -> request().withHeaders(new Headers(Header.header(string("accept:text/plain"), schemaString(s)), Header.header("text/plain", "abc")).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)));
        POSITIONS.put("path schema with an optional path parameter", s -> request().withPath(schemaString(s)).withPathParameter(Parameter.param(optional("id"), string("1"))));
        POSITIONS.put("header built with schemaString(schema, false)", s -> request().withHeader(Header.header(string("x-id"), schemaString(s, false))));
        POSITIONS.put("header value negated with a leading !", s -> request().withHeader(Header.header(string("x-id"), schemaString("!" + s))));
        POSITIONS.put("optional header negated with a leading !", s -> request().withHeader(Header.header(optional("x-id"), schemaString("!" + s))));
        POSITIONS.put("header with a regex path", s -> request("/a.*").withHeader(Header.header(string("x-id"), schemaString(s))));
        POSITIONS.put("header with a negated path", s -> request().withPath(not("/b")).withHeader(Header.header(string("x-id"), schemaString(s))));
        POSITIONS.put("path parameter", s -> request("/a/{id}").withPathParameter(string("id"), schemaString(s)));
        POSITIONS.put("path parameter with no path", s -> request().withPathParameter(string("id"), schemaString(s)));
        POSITIONS.put("path parameter with a blank path", s -> request("").withPathParameter(string("id"), schemaString(s)));
        POSITIONS.put("path parameter with a regex path", s -> request("/a/.*").withPathParameter(string("id"), schemaString(s)));
        POSITIONS.put("path parameter with a negated path", s -> request().withPath(not("/a/{id}")).withPathParameter(string("id"), schemaString(s)));
        POSITIONS.put("query parameter", s -> request().withQueryStringParameter(Parameter.param(string("q"), schemaString(s))));
        POSITIONS.put("optional query parameter", s -> request().withQueryStringParameter(Parameter.param(optional("q"), schemaString(s))));
        POSITIONS.put("cookie", s -> request().withCookie(Cookie.cookie(string("c"), schemaString(s))));
        POSITIONS.put("optional cookie", s -> request().withCookie(Cookie.cookie(optional("c"), schemaString(s))));
        POSITIONS.put("path", s -> request().withPath(schemaString(s)));
        POSITIONS.put("negated path", s -> request().withPath(notSchema(s)));
        POSITIONS.put("method", s -> request().withMethod(schemaString(s)));
        POSITIONS.put("body", s -> request().withBody(jsonSchema(s)));
        POSITIONS.put("negated body", s -> request().withBody(Not.not(jsonSchema(s))));
        POSITIONS.put("optional body", s -> request().withBody(jsonSchema(s).withOptional(true)));
        POSITIONS.put("allOf body", s -> request().withBody(AllOfBody.allOf(jsonSchema("{\"type\": \"object\"}"), jsonSchema(s))));
        POSITIONS.put("form parameter", s -> request().withBody(ParameterBody.params(Parameter.param(string("f"), schemaString(s)))));
        POSITIONS.put("negated request", s -> Not.not(request().withHeader(Header.header(string("x-id"), schemaString(s)))));
        POSITIONS.put("second of two anyOf branches", s -> requestAnyOf(request("/a"), request().withHeader(Header.header(string("x-id"), schemaString(s)))));
        POSITIONS.put("first of two anyOf branches", s -> requestAnyOf(request().withHeader(Header.header(string("x-id"), schemaString(s))), request("/a")));
        POSITIONS.put("only anyOf branch", s -> requestAnyOf(request().withHeader(Header.header(string("x-id"), schemaString(s)))));
        POSITIONS.put("conditional if", s -> requestIf(request().withHeader(Header.header(string("x-id"), schemaString(s))), request("/a"), request("/b")));
        POSITIONS.put("conditional then", s -> requestIf(request("/a"), request().withHeader(Header.header(string("x-id"), schemaString(s))), request("/b")));
        POSITIONS.put("conditional else", s -> requestIf(request("/a"), request("/a"), request().withHeader(Header.header(string("x-id"), schemaString(s)))));
    }

    // whether each row is refused: true only where every request the expectation matches must pass the schema
    static final Map<String, Boolean> MUST_PASS = new LinkedHashMap<>();

    static {
        for (String position : List.of("header", "matching-key header alone", "header built with schemaString(schema, false)",
            "header with a regex path", "header with a negated path", "path parameter", "path parameter with a regex path",
            "path parameter with a negated path", "query parameter", "cookie", "path", "method", "body", "allOf body",
            "form parameter", "only anyOf branch")) {
            MUST_PASS.put("unknown type at " + position, true);
        }
        for (String position : List.of("negated header value", "negated header name", "optional header",
            "matching-key header with another value", "matching-key header beside a key differing in case",
            "matching-key header regex key covering a literal key",
            "matching-key query regex key covering a literal key", "path schema with an optional path parameter",
            "matching-key header beside a negated key with values", "matching-key header beside another negated key with values",
            "matching-key query beside a negated key with values", "matching-key header numeric-comparison key",
            "matching-key header accept key",
            "path parameter with no path", "path parameter with a blank path", "optional query parameter", "optional cookie",
            "negated path", "negated body", "optional body", "negated request", "second of two anyOf branches",
            "first of two anyOf branches", "conditional if", "conditional then", "conditional else",
            "header value negated with a leading !", "optional header negated with a leading !")) {
            MUST_PASS.put("unknown type at " + position, false);
        }
        // reading JSON refuses an unknown header type, so a dangling $ref stands for it
        MUST_PASS.put("dangling ref at matching-key header regex key covering a literal key, read from JSON", false);
        MUST_PASS.put("dangling ref at matching-key header alone", true);
        // negated with a leading '!', a schema that is not a JSON object built and matched no value
        MUST_PASS.put("array schema at header value negated with a leading !", true);
        MUST_PASS.put("array schema at optional header negated with a leading !", false);
        MUST_PASS.put("not JSON at header value negated with a leading !", true);
        MUST_PASS.put("not JSON at negated request", false);
        // compiled by its constructor, so it threw before
        MUST_PASS.put("array schema at header built with schemaString(schema, false)", true);
        MUST_PASS.put("array schema at negated header value", true);
        MUST_PASS.put("array schema at header", false);
    }

    enum Outcome { NOT_BUILT, MATCHED, NOT_MATCHED, UNDECIDED }

    static final class Row {
        final String name;
        final boolean compileFailure;
        final boolean refused;
        final List<Outcome> outcomes;
        // matching a request whose method, path, header, parameter, cookie and body are all the schema's own text
        final Outcome ownText;

        Row(String name, boolean compileFailure, boolean refused, List<Outcome> outcomes, Outcome ownText) {
            this.name = name;
            this.compileFailure = compileFailure;
            this.refused = refused;
            this.outcomes = outcomes;
            this.ownText = ownText;
        }

        @Override
        public String toString() {
            return name + " | refused=" + refused + " | " + outcomes + " | own text " + ownText;
        }
    }

    static List<Row> rows() {
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, String> defect : DEFECTS.entrySet()) {
            for (Map.Entry<String, Function<String, RequestDefinition>> position : POSITIONS.entrySet()) {
                String name = defect.getKey() + " at " + position.getKey();
                Supplier<RequestDefinition> matcher = () -> position.getValue().apply(defect.getValue());
                try {
                    matcher.get();
                } catch (RuntimeException notReadFromJson) {
                    // refused when it is read, so it is never saved
                    continue;
                }
                List<Outcome> outcomes = matched(name, matcher, REQUESTS);
                Outcome ownText = matched(name, matcher, List.of(ownTextRequest(defect.getValue()))).get(0);
                rows.add(new Row(name, !compiles(defect.getValue(), COMPILED_WITH_NEGATION.get(position.getKey())), refused(name, matcher), outcomes, ownText));
            }
        }
        return rows;
    }

    private static HttpRequest ownTextRequest(String schema) {
        return request(schema).withMethod(schema).withHeader("x-id", schema).withQueryStringParameter("q", schema).withCookie("c", schema).withBody(schema);
    }

    private static RequestDefinition fromJson(RequestDefinition requestDefinition) {
        ExpectationSerializer serializer = new ExpectationSerializer(new MockServerLogger());
        // an expectation read from JSON needs an action
        return serializer.deserialize(serializer.serialize(new Expectation(requestDefinition).thenRespond(HttpResponse.response()))).getHttpRequest();
    }

    // the positions built with schemaString(schema, not) or notSchema, whose constructor compiles even a schema that is
    // not a JSON object, with a leading '!' when negated; schemaString(schema) compiles only a JSON object
    static final Map<String, Boolean> COMPILED_WITH_NEGATION = Map.of(
        "negated header value", true,
        "negated path", true,
        "header built with schemaString(schema, false)", false
    );

    // before the check a method, path, header, cookie or parameter schema that did not compile threw when it was built,
    // so its expectation could not be created or saved; it is kept now, so here it is matched as undecided
    private static boolean compiles(String schema, Boolean compiledWithNegation) {
        boolean object;
        try {
            object = OBJECT_MAPPER.readTree(schema) instanceof ObjectNode;
        } catch (Exception notJson) {
            object = false;
        }
        if (!object) {
            if (compiledWithNegation == null) {
                // not compiled, so it built and matched every value, or none when negated
                return true;
            }
            try {
                new JsonSchemaValidator(new MockServerLogger(), (compiledWithNegation ? "!" : "") + schema, null);
                return true;
            } catch (RuntimeException notCompiled) {
                return false;
            }
        }
        try {
            new JsonSchemaValidator(new MockServerLogger(), schema);
            return true;
        } catch (RuntimeException notCompiled) {
            return false;
        }
    }

    private static boolean refused(String name, Supplier<RequestDefinition> matcher) {
        try {
            ExpectationSchemaCheck.check(null, new Expectation(matcher.get()).withId(name));
            return false;
        } catch (ExpectationSchemaCheck.InvalidSchemaException invalid) {
            return true;
        }
    }

    private static List<Outcome> matched(String name, Supplier<RequestDefinition> matcher, List<HttpRequest> requests) {
        List<Outcome> outcomes = new ArrayList<>();
        HttpRequestMatcher requestMatcher;
        try {
            requestMatcher = new MatcherBuilder(configuration(), new MockServerLogger()).transformsToMatcher(new Expectation(matcher.get()).withId(name));
        } catch (Throwable notBuilt) {
            outcomes.add(Outcome.NOT_BUILT);
            return outcomes;
        }
        for (HttpRequest request : requests) {
            try {
                outcomes.add(requestMatcher.matches(request) ? Outcome.MATCHED : Outcome.NOT_MATCHED);
            } catch (Throwable undecided) {
                outcomes.add(Outcome.UNDECIDED);
            }
        }
        return outcomes;
    }

    @Test
    public void shouldOnlyRefuseExpectationsThatMatchNoRequestAndRefuseEverySchemaThatDoesNotCompile() {
        List<String> refusedButMatched = new ArrayList<>();
        List<String> notCompiledButSaved = new ArrayList<>();
        List<String> validButRefused = new ArrayList<>();
        List<String> refusedButMatchedOwnText = new ArrayList<>();
        int refused = 0;
        int saved = 0;
        for (Row row : rows()) {
            if (row.refused) {
                refused++;
                if (row.outcomes.contains(Outcome.MATCHED) && !row.compileFailure) {
                    refusedButMatched.add(row.toString());
                }
                // a JSON Schema body first compares the body with the schema's text, so matches it; nothing else does
                if (row.ownText == Outcome.MATCHED && !row.compileFailure && !row.name.contains(" body")) {
                    refusedButMatched.add(row.toString());
                } else if (row.ownText == Outcome.MATCHED) {
                    refusedButMatchedOwnText.add(row.toString());
                }
                if (row.name.startsWith("valid ")) {
                    validButRefused.add(row.toString());
                }
            } else {
                saved++;
                // an expectation whose matcher cannot be built is not stored either way
                if (row.compileFailure && !row.outcomes.equals(List.of(Outcome.NOT_BUILT))) {
                    notCompiledButSaved.add(row.toString());
                }
            }
        }

        assertThat(String.join("\n", refusedButMatched), refusedButMatched, empty());
        assertThat(String.join("\n", notCompiledButSaved), notCompiledButSaved, empty());
        assertThat(String.join("\n", validButRefused), validButRefused, empty());
        // the documented exception exists, so a change to it shows
        assertThat(refusedButMatchedOwnText.size(), greaterThan(0));
        // a schema that compiles but never matches is refused exactly where every request must pass it
        Map<String, Boolean> refusedByName = new LinkedHashMap<>();
        for (Row row : rows()) {
            refusedByName.put(row.name, row.refused);
        }
        List<String> misclassified = new ArrayList<>();
        for (Map.Entry<String, Boolean> expected : MUST_PASS.entrySet()) {
            if (!expected.getValue().equals(refusedByName.get(expected.getKey()))) {
                misclassified.add(expected.getKey() + " should be " + (expected.getValue() ? "refused" : "saved"));
            }
        }
        assertThat(String.join("\n", misclassified), misclassified, empty());
        // the corpus exercises both sides, so a change that refuses too little or too much shows
        assertThat(refused, greaterThan(60));
        assertThat(saved, greaterThan(60));
    }
}
