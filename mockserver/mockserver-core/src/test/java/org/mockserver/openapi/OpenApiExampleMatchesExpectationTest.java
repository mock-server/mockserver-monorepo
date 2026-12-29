package org.mockserver.openapi;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.templates.engine.mustache.MustacheTemplateEngine;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;

/**
 * The example request {@link OpenAPIConverter#buildExampleRequests} generates for an operation, with reserved characters
 * percent-encoded inside its path items, still matches the expectation generated from the same spec and passes
 * {@link OpenAPIRequestValidator}; an expectation that is not from OpenAPI still matches the path as sent.
 */
public class OpenApiExampleMatchesExpectationTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenApiExampleMatchesExpectationTest.class);

    @Test
    public void shouldMatchAPathArrayWithReservedCharactersInItsItems() {
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['k;v=w', 'abc']}}", "['k;v=w', 'abc']", "/items/k%3Bv%3Dw,abc");
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['50%', 'abc']}}", "['50%', 'abc']", "/items/50%25,abc");
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['a\"b', 'x[1]', 'a|b']}}", "['a\"b', 'x[1]', 'a|b']", "/items/a%22b,x%5B1%5D,a%7Cb");
        assertRoundTrip(null, null, "{type: array, items: {type: string, maxLength: 3}}", "['a=b', 'c']", "/items/a%3Db,c");
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['a,b', 'c/d']}}", "['a,b', 'c/d']", "/items/a%2Cb,c%2Fd");
    }

    @Test
    public void shouldMatchAPathArrayWithReservedCharactersInEachStyle() {
        String schema = "{type: array, items: {type: string, enum: ['a,b', 'k;v=w', 'x.y']}}";
        String example = "['a,b', 'k;v=w', 'x.y']";
        assertRoundTrip("simple", false, schema, example, "/items/a%2Cb,k%3Bv%3Dw,x.y");
        assertRoundTrip("label", false, schema, example, "/items/.a%2Cb,k%3Bv%3Dw,x.y");
        assertRoundTrip("label", true, schema, example, "/items/.a%2Cb.k%3Bv%3Dw.x%2Ey");
        assertRoundTrip("matrix", false, schema, example, "/items/;p=a%2Cb,k%3Bv%3Dw,x.y");
        assertRoundTrip("matrix", true, schema, example, "/items/;p=a%2Cb;p=k%3Bv%3Dw;p=x.y");
    }

    @Test
    public void shouldMatchAPathArrayWithoutReservedCharactersAsBefore() {
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['abc', 'def']}}", "['abc', 'def']", "/items/abc,def");
        assertRoundTrip("label", true, "{type: array, items: {type: string, format: email}}", "['user@example.com']", "/items/.user@example%2Ecom");
        assertRoundTrip("label", true, "{type: array, items: {type: string}}", "['1.5', 'x']", "/items/.1%2E5.x");
    }

    @Test
    public void shouldMatchAnExplodedPathObjectWithReservedCharactersInItsKeysAndValues() {
        String schema = "{type: object, properties: {'a=b': {type: string, enum: ['c,d']}, e: {type: string, enum: ['f/g']}}}";
        assertRoundTrip("simple", true, schema, "{'a=b': 'c,d', e: 'f/g'}", "/items/a%3Db=c%2Cd,e=f%2Fg");
    }

    @Test
    public void shouldMatchAnOpenApi31PathArrayOrObjectWithReservedCharacters() {
        assertRoundTrip("3.1.0", null, null, "{type: array, items: {type: string, enum: ['a|b', 'x[1]']}}", "['a|b', 'x[1]']", "/items/a%7Cb,x%5B1%5D");
        assertRoundTrip("3.1.0", null, null, "{type: array, items: {type: string, enum: ['\u00e9', 'c']}}", "['\u00e9', 'c']", "/items/%C3%A9,c");
        assertRoundTrip("3.1.0", null, null, "{type: [array, 'null'], items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']", "/items/a%2Cb,c");
        assertRoundTrip("3.1.0", "simple", true, "{type: object, properties: {'a=b': {type: string, enum: ['c,d']}, e: {type: string, enum: ['f/g']}}}",
            "{'a=b': 'c,d', e: 'f/g'}", "/items/a%3Db=c%2Cd,e=f%2Fg");
    }

    @Test
    public void shouldMatchTheSameRequestAgainWithoutDecodingItTwice() {
        assertRoundTrip(null, null, "{type: array, items: {type: string, enum: ['%41', 'abc']}}", "['%41', 'abc']", "/items/%2541,abc");
        assertRoundTrip("simple", false, "{type: array, items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']", "/items/a%2Cb,c");
        assertRoundTrip("label", true, "{type: array, items: {type: string, enum: ['1.5', 'x']}}", "['1.5', 'x']", "/items/.1%2E5.x");
        assertRoundTrip("simple", true, "{type: object, properties: {k: {type: string, enum: ['%41']}}}", "{k: '%41'}", "/items/k=%2541");
    }

    @Test
    public void shouldGiveTheDecodedPathItemsToTemplatesAndCallbacksAfterAnOpenApiMatch() {
        String spec = spec("3.0.3", null, null, "{type: array, items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']");
        HttpRequest request = request().withMethod("GET").withPath("/items/a%2Cb,c");
        assertThat(expectation(spec).matches(request), is(true));
        assertThat(request.getPathParameters().getValues("p"), contains("a,b", "c"));
        String rendered = new MustacheTemplateEngine(LOGGER, Configuration.configuration())
            .renderTemplate("{{ request.pathParameters.p.0 }}|{{ request.pathParameters.p.1 }}", request);
        assertThat(rendered, is("a,b|c"));
    }

    @Test
    public void shouldMatchAnExpectationThatIsNotFromOpenApiOnTheValuesAsSentAfterAnOpenApiMatch() {
        String spec = spec("3.0.3", null, null, "{type: array, items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']");
        HttpRequest request = request().withMethod("GET").withPath("/items/a%2Cb,c");
        assertThat(expectation(spec).matches(request), is(true));
        HttpRequestMatcher asSent = matcher(request().withPath("/items/{p}").withPathParameter("p", "a%2Cb"));
        assertThat(asSent.matches(request), is(true));
        assertThat(request.getPathParameters().getValues("p"), contains("a%2Cb", "c"));
    }

    @Test
    public void shouldLeaveTheMatchingOfOpenApi31QueryObjectsAsItWas() {
        // FU-QUERY31: unlike 3.0, a 3.1 query object gets no schema type, so it is neither rebuilt nor matched
        String objectSchema = "{type: object, properties: {min: {type: string}, max: {type: string}}}";
        String deepObject = querySpec("deepObject", true, objectSchema, "{min: 'a', max: 'b'}");
        HttpRequest deepObjectRequest = request().withMethod("GET").withPath("/items").withQueryStringParameter("p[min]", "a").withQueryStringParameter("p[max]", "b");
        assertThat(expectation(deepObject).matches(deepObjectRequest), is(false));
        assertThat(expectation(deepObject).matches(deepObjectRequest), is(false));
        assertThat(deepObjectRequest.getQueryStringParameters().getValues("p[min]"), contains("a"));
        assertThat(deepObjectRequest.getQueryStringParameters().containsEntry("p"), is(false));

        String form = querySpec("form", false, objectSchema, "{min: 'a', max: 'b'}");
        HttpRequest formRequest = request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "min,a,max,b");
        assertThat(expectation(form).matches(formRequest), is(false));
        assertThat(expectation(form).matches(formRequest), is(false));
        assertThat(formRequest.getQueryStringParameters().getValues("p"), contains("min", "a", "max", "b"));
    }

    @Test
    public void shouldKeepMatchingAPathParameterOfAnExpectationThatIsNotFromOpenApiAsSent() {
        HttpRequestMatcher encodedValue = matcher(request().withPath("/items/{p}").withPathParameter("p", "a%2Cb"));
        assertThat(encodedValue.matches(request().withMethod("GET").withPath("/items/a%2Cb")), is(true));
        HttpRequestMatcher decodedValue = matcher(request().withPath("/items/{p}").withPathParameter("p", "a,b"));
        assertThat(decodedValue.matches(request().withMethod("GET").withPath("/items/a%2Cb")), is(false));
        HttpRequestMatcher schemaValue = matcher(request().withPath("/items/{p}").withSchemaPathParameter("p", "{\"type\": \"string\", \"pattern\": \"^a%2Cb$\"}"));
        assertThat(schemaValue.matches(request().withMethod("GET").withPath("/items/a%2Cb")), is(true));
    }

    private static void assertRoundTrip(String style, Boolean explode, String schema, String example, String expectedPath) {
        assertRoundTrip("3.0.3", style, explode, schema, example, expectedPath);
    }

    /**
     * Checks the generated path, then that it matches the generated expectation twice on the same request object, as
     * a match writes the decoded path parameters back onto the request, and that it passes validation.
     */
    private static void assertRoundTrip(String version, String style, Boolean explode, String schema, String example, String expectedPath) {
        String spec = spec(version, style, explode, schema, example);
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op").withMethod("GET");
        String description = version + " style=" + style + " explode=" + explode + " " + example;
        assertThat(description, request.getPath().getValue(), is(expectedPath));
        HttpRequestMatcher expectation = expectation(spec);
        HttpRequest matched = request.clone();
        assertThat("expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("second expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("match by a new expectation of " + description, expectation(spec).matches(matched), is(true));
        assertThat("validation of " + description, OpenAPIRequestValidator.validate(spec, request, LOGGER, "/items/{p}"), is(empty()));
    }

    private static HttpRequestMatcher expectation(String spec) {
        return new MatcherBuilder(Configuration.configuration(), LOGGER).transformsToMatcher(new Expectation(new OpenAPIDefinition().withSpecUrlOrPayload(spec)));
    }

    private static HttpRequestMatcher matcher(HttpRequest expectation) {
        return new MatcherBuilder(Configuration.configuration(), LOGGER).transformsToMatcher(new Expectation(expectation));
    }

    private static String querySpec(String style, Boolean explode, String schema, String example) {
        return spec("3.1.0", style, explode, schema, example).replace("/items/{p}:", "/items:").replace("in: path", "in: query");
    }

    private static String spec(String version, String style, Boolean explode, String schema, String example) {
        return "openapi: " + version + "\n"
            + "info: {title: t, version: '1'}\n"
            + "paths:\n"
            + "  /items/{p}:\n"
            + "    get:\n"
            + "      operationId: op\n"
            + "      parameters:\n"
            + "        - name: p\n"
            + "          in: path\n"
            + "          required: true\n"
            + (style != null ? "          style: " + style + "\n" : "")
            + (explode != null ? "          explode: " + explode + "\n" : "")
            + "          schema: " + schema + "\n"
            + "          example: " + example + "\n"
            + "      responses:\n"
            + "        '204': {description: ok}\n";
    }
}
