package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.templates.engine.mustache.MustacheTemplateEngine;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.io.IOException;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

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
    public void shouldMatchAnIntegerNumberOrBooleanPathArray() {
        assertRoundTrip(null, null, "{type: array, items: {type: integer}}", "[1, 2]", "/items/1,2");
        assertRoundTrip(null, null, "{type: array, items: {type: number}}", "[1.5, 2]", "/items/1.5,2");
        assertRoundTrip(null, null, "{type: array, items: {type: boolean}}", "[true, false]", "/items/true,false");
        assertRoundTrip("label", true, "{type: array, items: {type: integer}}", "[1, 2]", "/items/.1.2");
        assertRoundTrip("matrix", true, "{type: array, items: {type: number}}", "[1.5, 2]", "/items/;p=1.5;p=2");
        assertRoundTrip("3.1.0", null, null, "{type: array, items: {type: integer}}", "[1, 2]", "/items/1,2");
        assertRoundTrip("3.1.0", null, null, "{type: [array, 'null'], items: {type: [integer, 'null']}}", "[1, 2]", "/items/1,2");
    }

    @Test
    public void shouldNotMatchAPathArrayItemThatIsNotOfTheItemType() {
        String spec = spec("3.0.3", null, null, "{type: array, items: {type: integer}}", "[1, 2]");
        assertThat(expectation(spec).matches(request().withMethod("GET").withPath("/items/1,x")), is(false));
        assertThat(expectation(spec).matches(request().withMethod("GET").withPath("/items/1,2.5")), is(false));
    }

    @Test
    public void shouldMatchAnIntegerQueryArray() {
        assertParameterRoundTrip("3.0.3", "query", null, null, "{type: array, items: {type: integer}}", "[1, 2]");
        assertParameterRoundTrip("3.0.3", "query", "form", false, "{type: array, items: {type: integer}}", "[1, 2]");
        assertParameterRoundTrip("3.1.0", "query", "form", false, "{type: array, items: {type: integer}}", "[1, 2]");
    }

    @Test
    public void shouldMatchAQueryObjectAgainOnTheSameRequest() {
        String objectSchema = "{type: object, properties: {min: {type: string}, max: {type: string}}}";
        assertParameterRoundTrip("3.0.3", "query", "form", false, objectSchema, "{min: 'a', max: 'b'}");
        assertParameterRoundTrip("3.0.3", "query", "deepObject", true, objectSchema, "{min: 'a', max: 'b'}");
    }

    @Test
    public void shouldMatchAnOpenApi31QueryObject() {
        String objectSchema = "{type: object, properties: {min: {type: string}, max: {type: string}}}";
        assertParameterRoundTrip("3.1.0", "query", "deepObject", true, objectSchema, "{min: 'a', max: 'b'}");
        assertParameterRoundTrip("3.1.0", "query", "form", false, objectSchema, "{min: 'a', max: 'b'}");
        assertParameterRoundTrip("3.1.0", "query", "form", false, "{type: [object, 'null'], properties: {min: {type: string}}}", "{min: 'a'}");
        HttpRequest deepObjectRequest = request().withMethod("GET").withPath("/items").withQueryStringParameter("p[min]", "a").withQueryStringParameter("p[max]", "b");
        assertThat(expectation(parameterSpec("3.1.0", "query", "deepObject", true, objectSchema, "{min: 'a', max: 'b'}")).matches(deepObjectRequest), is(true));
        HttpRequest notAnObject = request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "min,a,max");
        assertThat(expectation(parameterSpec("3.1.0", "query", "form", false, "{type: object, properties: {min: {type: string}}, additionalProperties: false}", "{min: 'a'}")).matches(notAnObject), is(false));
    }

    @Test
    public void shouldMatchAnObjectWithAnIntegerNumberOrBooleanProperty() {
        String objectSchema = "{type: object, properties: {n: {type: integer}, x: {type: number}, b: {type: boolean}, s: {type: string}}, required: [n, x, b, s]}";
        String example = "{n: 1, x: 1.5, b: true, s: '2'}";
        assertRoundTrip("simple", true, objectSchema, example, "/items/n=1,x=1.5,b=true,s=2");
        assertRoundTrip("simple", false, objectSchema, example, "/items/n,1,x,1.5,b,true,s,2");
        assertRoundTrip("3.1.0", "simple", true, "{type: object, properties: {n: {type: [integer, 'null']}}, required: [n]}", "{n: 1}", "/items/n=1");
        assertParameterRoundTrip("3.0.3", "query", "deepObject", true, objectSchema, example);
        assertParameterRoundTrip("3.1.0", "query", "deepObject", true, objectSchema, example);
        assertParameterRoundTrip("3.0.3", "query", "form", false, objectSchema, example);
        assertParameterRoundTrip("3.0.3", "header", "simple", true, objectSchema, example);
        assertParameterRoundTrip("3.0.3", "cookie", null, null, objectSchema, example);
        String integerProperty = "{type: object, properties: {n: {type: integer}}}";
        assertThat(expectation(spec("3.0.3", "simple", true, integerProperty, "{n: 1}")).matches(request().withMethod("GET").withPath("/items/n=x")), is(false));
        assertThat(expectation(spec("3.0.3", "simple", true, "{type: object, properties: {n: {type: string, enum: ['1']}}}", "{n: '1'}")).matches(request().withMethod("GET").withPath("/items/n=1")), is(true));
    }

    @Test
    public void shouldLeaveTheQueryOfARequestAsSentWhenAnOpenApiExpectationDoesNotMatchIt() {
        String objectSchema = "{type: object, properties: {min: {type: string, enum: ['a']}}}";
        HttpRequest request = request().withMethod("GET").withPath("/items").withQueryStringParameter("p[min]", "b");
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            assertThat(expectation(parameterSpec(version, "query", "deepObject", true, objectSchema, "{min: 'a'}")).matches(request), is(false));
        }
        assertThat(request.getQueryStringParameters().getValues("p[min]"), contains("b"));
        assertThat(request.getQueryStringParameters().containsEntry("p"), is(false));
        assertThat(matcher(request().withQueryStringParameter("p[min]", "b")).matches(request), is(true));

        HttpRequest matching = request().withMethod("GET").withPath("/items").withQueryStringParameter("p[min]", "a");
        assertThat(expectation(parameterSpec("3.1.0", "query", "deepObject", true, objectSchema, "{min: 'a'}")).matches(matching), is(true));
        assertThat(matching.getQueryStringParameters().getValues("p"), contains("{\"min\":\"a\"}"));
    }

    @Test
    public void shouldMatchAHeaderArray() {
        assertParameterRoundTrip("3.0.3", "header", null, null, "{type: array, items: {type: string, enum: [abc, def]}, minItems: 2}", "['abc', 'def']");
        assertParameterRoundTrip("3.0.3", "header", null, null, "{type: array, items: {type: string, enum: ['a,b', 'c%d']}, minItems: 2}", "['a,b', 'c%d']");
        assertParameterRoundTrip("3.0.3", "header", null, null, "{type: array, items: {type: integer}}", "[1, 2]");
        assertParameterRoundTrip("3.1.0", "header", null, null, "{type: array, items: {type: integer}, minItems: 2}", "[1, 2]");
    }

    @Test
    public void shouldMatchAHeaderObject() {
        String objectSchema = "{type: object, properties: {k: {type: string, enum: ['v,w']}, n: {type: string}}, required: [k, n]}";
        assertParameterRoundTrip("3.0.3", "header", null, null, objectSchema, "{k: 'v,w', n: 'x'}");
        assertParameterRoundTrip("3.0.3", "header", "simple", true, objectSchema, "{k: 'v,w', n: 'x'}");
        assertParameterRoundTrip("3.1.0", "header", "simple", true, objectSchema, "{k: 'v,w', n: 'x'}");
    }

    @Test
    public void shouldMatchACookieArrayOrObject() {
        assertParameterRoundTrip("3.0.3", "cookie", null, null, "{type: array, items: {type: string, enum: [abc, 'd;e']}, minItems: 2}", "['abc', 'd;e']");
        assertParameterRoundTrip("3.0.3", "cookie", "form", false, "{type: array, items: {type: string}, minItems: 2}", "['abc', 'def']");
        assertParameterRoundTrip("3.0.3", "cookie", null, null, "{type: array, items: {type: integer}}", "[1, 2]");
        assertParameterRoundTrip("3.1.0", "cookie", null, null, "{type: array, items: {type: number}, minItems: 2}", "[1.5, 2]");
        String objectSchema = "{type: object, properties: {k: {type: string}, n: {type: string}}, required: [k, n]}";
        assertParameterRoundTrip("3.0.3", "cookie", null, null, objectSchema, "{k: 'v', n: 'x'}");
        assertParameterRoundTrip("3.0.3", "cookie", "form", false, objectSchema, "{k: 'v', n: 'x'}");
    }

    @Test
    public void shouldNotMatchAHeaderOrCookieArrayItemThatIsNotOfTheItemType() {
        HttpRequest header = request().withMethod("GET").withPath("/items").withHeader("p", "1,x");
        assertThat(expectation(parameterSpec("3.0.3", "header", null, null, "{type: array, items: {type: integer}}", "[1, 2]")).matches(header), is(false));
        HttpRequest cookie = request().withMethod("GET").withPath("/items").withCookie("p", "1,x");
        assertThat(expectation(parameterSpec("3.0.3", "cookie", null, null, "{type: array, items: {type: integer}}", "[1, 2]")).matches(cookie), is(false));
        HttpRequest tooFew = request().withMethod("GET").withPath("/items").withHeader("p", "abc");
        assertThat(expectation(parameterSpec("3.0.3", "header", null, null, "{type: array, items: {type: string}, minItems: 2}", "['abc', 'def']")).matches(tooFew), is(false));
    }

    @Test
    public void shouldLeaveTheHeadersAndCookiesOfARequestAsSentAfterAnOpenApiMatch() {
        HttpRequest request = request().withMethod("GET").withPath("/items").withHeader("p", "a%2Cb,c").withCookie("p", "a%2Cb,c");
        String headerSpec = parameterSpec("3.0.3", "header", null, null, "{type: array, items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']");
        String cookieSpec = parameterSpec("3.0.3", "cookie", null, null, "{type: array, items: {type: string, enum: ['a,b', 'c']}}", "['a,b', 'c']");
        assertThat(expectation(headerSpec).matches(request), is(true));
        assertThat(expectation(cookieSpec).matches(request), is(true));
        assertThat(request.getHeaders().getValues("p"), contains("a%2Cb,c"));
        assertThat(request.getCookies().getMap().get(org.mockserver.model.NottableString.string("p")).getValue(), is("a%2Cb,c"));
        assertThat(matcher(request().withHeader("p", "a%2Cb,c").withCookie("p", "a%2Cb,c")).matches(request), is(true));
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

    @Test
    public void shouldMatchAContentParameterAsOneJsonDocumentWithoutSplittingIt() {
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            for (String in : new String[]{"query", "header", "cookie"}) {
                for (String[] schemaAndValue : CONTENT_PARAMETERS) {
                    assertContentParameterRoundTrip(version, in, schemaAndValue[0], schemaAndValue[1]);
                }
            }
            assertContentParameterRoundTrip(version, "path", "{type: array, items: {type: string}, minItems: 2}", "[\"a\",\"b\"]");
        }
    }

    @Test
    public void shouldNotMatchAContentParameterThatDoesNotFitItsSchema() {
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            for (String in : new String[]{"query", "header", "cookie"}) {
                String integers = contentParameterSpec(version, in, "{type: array, items: {type: integer}}");
                assertThat(version + " " + in, expectation(integers).matches(contentParameterRequest(in, "[1,\"x\"]")), is(false));
                String object = contentParameterSpec(version, in, "{type: object, properties: {n: {type: integer}, m: {type: integer}}, required: [n, m]}");
                assertThat(version + " " + in, expectation(object).matches(contentParameterRequest(in, "{\"n\":1,\"m\":\"x\"}")), is(false));
                assertThat(version + " " + in, expectation(object).matches(contentParameterRequest(in, "{\"n\":1}")), is(false));
                String closed = contentParameterSpec(version, in, "{type: object, properties: {min: {type: string}}, additionalProperties: false}");
                assertThat(version + " " + in, expectation(closed).matches(contentParameterRequest(in, "{\"min\":\"a\",\"max\":\"b\"}")), is(false));
                assertThat(version + " " + in, expectation(closed).matches(contentParameterRequest(in, "{\"min\":\"a\"}")), is(true));
                String typedOthers = contentParameterSpec(version, in, "{type: object, properties: {min: {type: string}}, additionalProperties: {type: integer}}");
                assertThat(version + " " + in, expectation(typedOthers).matches(contentParameterRequest(in, "{\"min\":\"a\",\"max\":\"b\"}")), is(false));
                assertThat(version + " " + in, expectation(typedOthers).matches(contentParameterRequest(in, "{\"min\":\"a\",\"max\":1}")), is(true));
            }
        }
    }

    @Test
    public void shouldNotMatchAnObjectParameterWithAPropertyThatAdditionalPropertiesFalseForbids() {
        String schema = "{type: object, properties: {min: {type: string}}, additionalProperties: false}";
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            for (Object[] location : STYLED_OBJECTS) {
                assertStyledObject(version, location, schema, null, true);
                assertStyledObject(version, location, schema, "b", false);
            }
            assertParameterRoundTrip(version, "query", "deepObject", true, schema, "{min: 'a'}");
            assertParameterRoundTrip(version, "header", "simple", true, schema, "{min: 'a'}");
            assertRoundTrip(version, "simple", true, schema, "{min: 'a'}", "/items/min=a");
        }
    }

    @Test
    public void shouldMatchAnObjectParameterWhoseOtherPropertiesFitAnAdditionalPropertiesSchema() {
        String schema = "{type: object, properties: {min: {type: string}}, additionalProperties: {type: string, enum: [b]}}";
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            for (Object[] location : STYLED_OBJECTS) {
                assertStyledObject(version, location, schema, null, true);
                assertStyledObject(version, location, schema, "b", true);
                assertStyledObject(version, location, schema, "c", false);
            }
        }
    }

    @Test
    public void shouldMatchAndValidateABodyByTheBooleanSchemasOfItsOpenApi31Schema() {
        String closed = "{type: object, properties: {min: {type: string}}, additionalProperties: false}";
        assertBody(closed, "{\"min\":\"a\"}", true);
        assertBody(closed, "{\"min\":\"a\",\"max\":\"b\"}", false);
        // swagger-parser types a boolean property schema as an object too, which must not decide what it allows
        String forbidden = "{type: object, properties: {min: {type: string}, none: false}}";
        assertBody(forbidden, "{\"min\":\"a\"}", true);
        assertBody(forbidden, "{\"min\":\"a\",\"none\":{}}", false);
        String anything = "{type: object, properties: {min: {type: string}, any: true}, additionalProperties: false}";
        assertBody(anything, "{\"min\":\"a\",\"any\":\"b\"}", true);
        assertBody(anything, "{\"min\":\"a\",\"max\":\"b\"}", false);

        String oneOf = "{oneOf: [false, {type: object, properties: {min: {type: string}}, required: [min]}]}";
        assertBody(oneOf, "{\"min\":\"a\"}", true);
        assertBody(oneOf, "{\"max\":\"b\"}", false);
    }

    @Test
    public void shouldGenerateExamplesThatFitTheBooleanSchemasOfTheirOpenApi31Spec() {
        String item = "{type: object, properties: {s: {type: string}, none: false, any: true, empty: {type: array, items: false},"
            + " tags: {type: array, items: {type: object, properties: {x: false, y: {type: string}}, required: [y]}}},"
            + " required: [s, empty, tags], additionalProperties: false}";
        String spec = bodySpec(item).replace("      requestBody:\n", "      parameters:\n"
            + "        - {name: p, in: query, required: true, style: deepObject, explode: true, schema: {type: object, properties: {min: {type: string}, none: false}, additionalProperties: false}}\n"
            + "      requestBody:\n");
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op");
        JsonNode body = jsonTree(request.getBodyAsString());
        assertThat(body.toString(), body.has("none"), is(false));
        assertThat(body.toString(), body.get("empty").toString(), is("[]"));
        assertThat(body.toString(), body.get("tags").get(0).has("x"), is(false));
        assertThat(request.toString(), request.getQueryStringParameters() != null && request.getQueryStringParameters().containsEntry("p[none]"), is(false));
        assertThat(request.toString(), request.getQueryStringParameters().containsEntry("p[min]"), is(true));
        assertThat(request.toString(), expectation(spec).matches(request.clone()), is(true));
        assertThat(OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(empty()));
        HttpResponse response = new OpenAPIConverter(LOGGER).buildExpectations(spec, null).get(0).getHttpResponse();
        assertThat(response.getBodyAsString(), jsonTree(response.getBodyAsString()).has("none"), is(false));
        assertThat(OpenAPIResponseValidator.validate(spec, "op", response, LOGGER), is(empty()));
        // no object can hold a required property whose schema is false, so none is generated
        String impossible = bodySpec("{type: object, properties: {s: {type: string}, none: false}, required: [s, none]}");
        assertThat(new OpenAPIConverter(LOGGER).buildExpectations(impossible, null).get(0).getHttpResponse().getBodyAsString(), is(emptyOrNullString()));
    }

    @Test
    public void shouldKeepAcceptingWhatAnOpenApi31TupleAllowsThoughTheValidatorReadsDraft7() {
        // draft 7 does not read prefixItems or minContains, so items: false and contains: false beside them stay unread
        String closed = "{type: array, prefixItems: [{type: string}], items: false}";
        assertBody(closed, "[\"x\"]", true);
        assertBody(closed, "[]", true);
        // draft 7 applies items to the first item too, so the booleans below it stay unread
        assertBody("{type: array, prefixItems: [{type: object}], items: {type: object, properties: {a: false}}}", "[{\"a\":{}}]", true);
        assertBody("{type: array, prefixItems: [{type: string}], additionalItems: false}", "[\"x\",1]", true);
        assertBody("{type: array, items: {type: string}, contains: false, minContains: 0}", "[\"x\"]", true);
        assertBody("{type: array, prefixItems: [{type: string}, {type: [number, 'null']}], items: false}", "[\"x\",null]", true);
        // a known gap, in the upgrade guide and backlog row E26: draft 7 still wants one contains match, which the
        // ignored items: false of the other branch used to hide; declaring 2020-12 reads minContains
        String counted = "{anyOf: [{type: array, items: false}, {type: array, contains: {enum: [x]}, minContains: 0}]}";
        assertBody(counted, "[\"y\"]", false);
        assertBody("{$schema: 'https://json-schema.org/draft/2020-12/schema', " + counted.substring(1), "[\"y\"]", true);
        // a declared 2020-12 schema is read as 2020-12, so its tuple is checked
        String declared = "{$schema: 'https://json-schema.org/draft/2020-12/schema', type: array, prefixItems: [{type: string}], items: false}";
        assertBody(declared, "[\"x\"]", true);
        assertBody(declared, "[\"x\",1]", false);
        // draft 7 ignores the $ref siblings swagger-parser merges in, so a schema declaring it is read as before
        String spec = bodySpec("{$schema: 'http://json-schema.org/draft-07/schema#', $ref: '#/components/schemas/C', properties: {a: false}}")
            + "components:\n  schemas:\n    C: {type: object, properties: {c: {type: string}}}\n";
        HttpRequest request = request().withMethod("POST").withPath("/items").withHeader("content-type", "application/json").withBody("{\"a\":{}}");
        assertThat(expectation(spec).matches(request.clone()), is(true));
        assertThat(OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(empty()));
    }

    @Test
    public void shouldGenerateAnExampleThatFitsAnArrayDeclaringAnOlderDraftBesidePrefixItems() {
        // prefixItems is not a 2019-09 keyword, so items applies to every item
        String spec = bodySpec("{$schema: 'https://json-schema.org/draft/2019-09/schema', type: array, prefixItems: [{type: integer}], items: {type: string}}");
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op");
        assertThat(request.getBodyAsString(), expectation(spec).matches(request.clone()), is(true));
        assertThat(OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(empty()));
    }

    @Test
    public void shouldAcceptNullWhereAnOpenApi31TypeListIncludesNull() {
        String object = "{type: object, properties: {x: {type: [string, 'null']}, d: {type: [string, 'null'], format: date-time}, "
            + "e: {type: [string, 'null'], enum: [a, null]}, c: {type: [integer, 'null'], const: null}, n: {type: [integer, 'null']}}}";
        assertBody(object, "{\"x\":null,\"d\":null,\"e\":null,\"c\":null,\"n\":null}", true);
        assertBody(object, "{\"x\":\"a\",\"d\":\"2024-01-01T00:00:00Z\",\"e\":\"a\",\"n\":1}", true);
        assertBody(object, "{\"x\":1}", false);
        assertBody(object, "{\"n\":\"1\"}", false);
        assertBody(object, "{\"e\":\"b\"}", false);
        assertBody(object, "{\"c\":1}", false);
        // as in JSON Schema, an enum without null still refuses null
        assertBody("{type: object, properties: {e: {type: [string, 'null'], enum: [a]}}}", "{\"e\":null}", false);
        assertBody("{type: [array, 'null'], items: {type: integer}}", "null", true);
        assertBody("{type: [array, 'null'], items: {type: integer}}", "[1]", true);
        assertBody("{type: [array, 'null'], items: {type: integer}}", "\"x\"", false);
        // a value in the right branch of closed alternatives, which a wrong branch used to hide
        String closed = "{anyOf: [{type: object, properties: {name: {type: [string, 'null']}, meow: {type: boolean}}, additionalProperties: false}, "
            + "{type: object, properties: {bark: {type: boolean}}, additionalProperties: false}]}";
        assertBody(closed, "{\"name\":null,\"meow\":true}", true);
        assertBody(closed, "{\"name\":1,\"meow\":true}", false);
        assertBody(closed.replace("anyOf", "oneOf"), "{\"name\":null,\"meow\":true}", true);
    }

    @Test
    public void shouldAcceptNullThroughReferencedOpenApi31SchemasAndInTheirGeneratedExamples() {
        String components = "components:\n  schemas:\n"
            + "    Cat: {type: object, properties: {kind: {type: string}, name: {type: [string, 'null']}, meow: {type: boolean}}, required: [kind], additionalProperties: false}\n"
            + "    Dog: {type: object, properties: {kind: {type: string}, bark: {type: boolean}}, required: [kind], additionalProperties: false}\n";
        for (String schema : new String[]{
            "{oneOf: [{$ref: '#/components/schemas/Cat'}, {$ref: '#/components/schemas/Dog'}], discriminator: {propertyName: kind}}",
            "{type: object, properties: {pet: {anyOf: [{$ref: '#/components/schemas/Cat'}, {$ref: '#/components/schemas/Dog'}]}}}",
            "{type: object, properties: {pet: {$ref: '#/components/schemas/Cat'}}}"}) {
            String spec = bodySpec(schema) + components;
            String cat = "{\"kind\":\"Cat\",\"name\":null,\"meow\":true}";
            String body = schema.startsWith("{oneOf") ? cat : "{\"pet\":" + cat + "}";
            HttpRequest request = request().withMethod("POST").withPath("/items").withHeader("content-type", "application/json").withBody(body);
            assertThat(schema, expectation(spec).matches(request.clone()), is(true));
            assertThat(schema, OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(empty()));
            if (schema.contains("Of:")) {
                // a oneOf or anyOf gets no example, or an empty object, that fits it yet: backlog row E25
                continue;
            }
            HttpRequest example = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op");
            assertThat(schema + " " + example.getBodyAsString(), expectation(spec).matches(example.clone()), is(true));
            assertThat(schema + " " + example.getBodyAsString(), OpenAPIRequestValidator.validate(spec, example.clone(), LOGGER, "/items"), is(empty()));
        }
    }

    @Test
    public void shouldReadAParameterWhoseOpenApi31TypeListIncludesNullAsItsOtherType() {
        for (String in : new String[]{"query", "header"}) {
            String integer = parameterSpec("3.1.0", in, null, null, "{type: [integer, 'null']}", "1");
            assertThat(in, expectation(integer).matches(withParameter(in, "1")), is(true));
            assertThat(in, expectation(integer).matches(withParameter(in, "x")), is(false));
            // a string is still read as a string, though it spells a number
            String string = parameterSpec("3.1.0", in, null, null, "{type: ['null', string]}", "a");
            assertThat(in, expectation(string).matches(withParameter(in, "123")), is(true));
            boolean query = "query".equals(in);
            String array = parameterSpec("3.1.0", in, query ? "form" : null, query ? false : null, "{type: [array, 'null'], items: {type: integer}}", "[1]");
            assertThat(in, expectation(array).matches(withParameter(in, "1,2")), is(true));
            assertThat(in, expectation(array).matches(withParameter(in, "1,x")), is(false));
            String content = contentParameterSpec("3.1.0", in, "{type: object, properties: {n: {type: [integer, 'null']}}}");
            assertThat(in, expectation(content).matches(contentParameterRequest(in, "{\"n\":null}")), is(true));
            assertThat(in, expectation(content).matches(contentParameterRequest(in, "{\"n\":\"x\"}")), is(false));
        }
    }

    private static HttpRequest withParameter(String in, String value) {
        HttpRequest request = request().withMethod("GET").withPath("/items");
        return "query".equals(in) ? request.withQueryStringParameter("p", value) : request.withHeader("p", value);
    }

    /** @return a 3.1 spec whose operation {@code op} has the schema as its request body and its 200 response body */
    private static String bodySpec(String schema) {
        return "openapi: 3.1.0\n"
            + "info: {title: t, version: '1'}\n"
            + "paths:\n"
            + "  /items:\n"
            + "    post:\n"
            + "      operationId: op\n"
            + "      requestBody:\n"
            + "        required: true\n"
            + "        content:\n"
            + "          application/json:\n"
            + "            schema: " + schema + "\n"
            + "      responses:\n"
            + "        '200':\n"
            + "          description: ok\n"
            + "          content:\n"
            + "            application/json:\n"
            + "              schema: " + schema + "\n";
    }

    /**
     * Checks that the body matches the expectation from a 3.1 spec whose request and response body have the schema,
     * and passes request and response validation, exactly when {@code fits}.
     */
    private static void assertBody(String schema, String body, boolean fits) {
        String spec = bodySpec(schema);
        String description = body + " for " + schema;
        HttpRequest request = request().withMethod("POST").withPath("/items").withHeader("content-type", "application/json").withBody(body);
        assertThat("match of " + description, expectation(spec).matches(request.clone()), is(fits));
        assertThat("request validation of " + description, OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items").isEmpty(), is(fits));
        assertThat("response validation of " + description, OpenAPIResponseValidator.validate(spec, "op", response().withStatusCode(200).withHeader("content-type", "application/json").withBody(body), LOGGER).isEmpty(), is(fits));
    }

    @Test
    public void shouldNotMatchAFormQueryArrayWhoseItemsDoNotFitTheSchemaThoughTheValueAsSentWould() {
        HttpRequest request = request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "a,b");
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            String tooMany = parameterSpec(version, "query", "form", false, "{type: array, items: {type: string}, maxItems: 1}", "['a']");
            assertThat(version + " maxItems", expectation(tooMany).matches(request.clone()), is(false));
            assertThat(version + " maxItems", OpenAPIRequestValidator.validate(tooMany, request.clone(), LOGGER, "/items"), is(not(empty())));
            String notAnItem = parameterSpec(version, "query", "form", false, "{type: array, items: {type: string, enum: ['a,b']}}", "['a,b']");
            assertThat(version + " enum", expectation(notAnItem).matches(request.clone()), is(false));
            assertThat(version + " enum", OpenAPIRequestValidator.validate(notAnItem, request.clone(), LOGGER, "/items"), is(not(empty())));
        }
    }

    @Test
    public void shouldDeliberatelyMatchAScalarFormQueryValueOnlyAsSplitOnTheDataPlane() {
        // a known gap, backlog row E21: the value never matches its own example; the control plane also reads it as
        // received, see HttpStateOpenApiPathParameterVerificationTest
        HttpRequest request = request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "a,b");
        String spec = parameterSpec("3.0.3", "query", "form", false, "{type: string, enum: ['a,b']}", "'a,b'");
        assertThat(expectation(spec).matches(request.clone()), is(false));
    }

    @Test
    public void shouldMatchAHeaderArrayWhicheverCaseItsNameIsSentIn() {
        String spec = parameterSpec("3.0.3", "header", null, null, "{type: array, items: {type: integer}, minItems: 2}", "[1, 2]").replace("name: p", "name: X-Ids");
        HttpRequest request = request().withMethod("GET").withPath("/items").withHeader("x-ids", "1,2");
        assertThat(expectation(spec).matches(request.clone()), is(true));
        assertThat(OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(empty()));
    }

    @Test
    public void shouldNotMatchAHeaderOrCookieArrayWithATrailingEmptyItem() {
        for (String in : new String[]{"header", "cookie"}) {
            String spec = parameterSpec("3.0.3", in, null, null, "{type: array, items: {type: string, minLength: 1}}", "['a', 'b']");
            HttpRequest request = "header".equals(in)
                ? request().withMethod("GET").withPath("/items").withHeader("p", "a,b,")
                : request().withMethod("GET").withPath("/items").withCookie("p", "a,b,");
            assertThat(in, expectation(spec).matches(request.clone()), is(false));
            assertThat(in, OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "/items"), is(not(empty())));
        }
    }

    @Test
    public void shouldMatchAnArrayWhoseItemTypeListsNullFirst() {
        String schema = "{type: array, items: {type: ['null', integer]}}";
        assertRoundTrip("3.1.0", null, null, schema, "[1, 2]", "/items/1,2");
        assertParameterRoundTrip("3.1.0", "query", "form", false, schema, "[1, 2]");
        assertParameterRoundTrip("3.1.0", "header", null, null, schema, "[1, 2]");
    }

    private static void assertRoundTrip(String style, Boolean explode, String schema, String example, String expectedPath) {
        assertRoundTrip("3.0.3", style, explode, schema, example, expectedPath);
    }

    // an object parameter in each location and style: in, style, explode
    private static final Object[][] STYLED_OBJECTS = {
        {"path", "simple", true},
        {"path", "simple", false},
        {"query", "deepObject", true},
        {"query", "form", false},
        {"header", "simple", true},
        {"header", "simple", false},
        {"cookie", "form", false},
    };

    /**
     * Checks that the request holding object parameter {@code {min: a}}, plus property {@code max} when it is given,
     * matches the expectation from the spec, and passes request validation, exactly when {@code fits}.
     */
    private static void assertStyledObject(String version, Object[] location, String schema, String max, boolean fits) {
        String in = (String) location[0];
        String style = (String) location[1];
        Boolean explode = (Boolean) location[2];
        String spec = "path".equals(in) ? spec(version, style, explode, schema, "{min: 'a'}") : parameterSpec(version, in, style, explode, schema, "{min: 'a'}");
        String exploded = "min=a" + (max != null ? ",max=" + max : "");
        String flat = "min,a" + (max != null ? ",max," + max : "");
        String value = explode ? exploded : flat;
        HttpRequest request = request().withMethod("GET").withPath("/items");
        switch (in) {
            case "path":
                request.withPath("/items/" + value);
                break;
            case "query":
                if ("deepObject".equals(style)) {
                    request.withQueryStringParameter("p[min]", "a");
                    if (max != null) {
                        request.withQueryStringParameter("p[max]", max);
                    }
                } else {
                    request.withQueryStringParameter("p", value);
                }
                break;
            case "header":
                request.withHeader("p", value);
                break;
            default:
                request.withCookie("p", value);
        }
        String description = version + " " + in + " style=" + style + " explode=" + explode + " " + schema + " " + request;
        assertThat("match of " + description, expectation(spec).matches(request.clone()), is(fits));
        if (!"cookie".equals(in)) {
            // request validation does not read a cookie object, backlog row E24
            assertThat("validation of " + description, OpenAPIRequestValidator.validate(spec, request.clone(), LOGGER, "path".equals(in) ? "/items/{p}" : "/items").isEmpty(), is(fits));
        }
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

    /**
     * As {@link #assertRoundTrip} for a query, header or cookie parameter of {@code /items}.
     */
    private static void assertParameterRoundTrip(String version, String in, String style, Boolean explode, String schema, String example) {
        String spec = parameterSpec(version, in, style, explode, schema, example);
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op").withMethod("GET");
        String description = version + " " + in + " style=" + style + " explode=" + explode + " " + schema + " " + request;
        HttpRequestMatcher expectation = expectation(spec);
        HttpRequest matched = request.clone();
        assertThat("expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("second expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("match by a new expectation of " + description, expectation(spec).matches(matched), is(true));
        assertThat("validation of " + description, OpenAPIRequestValidator.validate(spec, request, LOGGER, "/items"), is(empty()));
    }

    /**
     * As {@link #assertParameterRoundTrip} for a {@code content} parameter, whose value is one JSON document; the
     * request keeps the value as sent. Request validation only checks a content parameter is present, so the value is
     * checked against the schema directly.
     */
    private static void assertContentParameterRoundTrip(String version, String in, String schema, String value) {
        String spec = contentParameterSpec(version, in, schema);
        HttpRequest request = contentParameterRequest(in, value);
        String description = version + " " + in + " content " + schema + " " + request;
        HttpRequestMatcher expectation = expectation(spec);
        HttpRequest matched = request.clone();
        assertThat("expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("second expectation match of " + description, expectation.matches(matched), is(true));
        assertThat("match by a new expectation of " + description, expectation(spec).matches(matched), is(true));
        if (!"path".equals(in)) {
            // a match writes path parameters back onto the request for templates, but leaves the rest as sent
            assertThat("request as sent after " + description, matched, is(request));
        }
        assertThat("schema check of " + description, new JsonSchemaValidator(LOGGER, schemaJson(schema)).isValid(value, false), is(emptyOrNullString()));
    }

    private static JsonNode jsonTree(String json) {
        try {
            return new ObjectMapper().readTree(json);
        } catch (IOException exception) {
            throw new IllegalArgumentException(json, exception);
        }
    }

    private static String schemaJson(String yamlSchema) {
        try {
            return new ObjectMapper(new YAMLFactory()).readTree(yamlSchema).toString();
        } catch (IOException exception) {
            throw new IllegalArgumentException(yamlSchema, exception);
        }
    }

    // a content parameter's schema and a value that fits it: arrays and objects with more than one item or property
    public static final String[][] CONTENT_PARAMETERS = {
        {"{type: array, items: {type: integer}, minItems: 2}", "[1,2]"},
        {"{type: array, items: {type: string}, minItems: 2}", "[\"a\",\"b\"]"},
        {"{type: object, properties: {min: {type: string}, max: {type: string}}, required: [min, max], additionalProperties: false}", "{\"min\":\"a\",\"max\":\"b\"}"},
        {"{type: object, properties: {n: {type: integer}, m: {type: integer}}, required: [n, m]}", "{\"n\":1,\"m\":2}"},
    };

    public static HttpRequest contentParameterRequest(String in, String value) {
        HttpRequest request = request().withMethod("GET").withPath("/items");
        switch (in) {
            case "query":
                return request.withQueryStringParameter("p", value);
            case "header":
                return request.withHeader("p", value);
            case "cookie":
                return request.withCookie("p", value);
            default:
                return request.withPath("/items/" + value);
        }
    }

    public static String contentParameterSpec(String version, String in, String schema) {
        return "openapi: " + version + "\n"
            + "info: {title: t, version: '1'}\n"
            + "paths:\n"
            + ("path".equals(in) ? "  /items/{p}:\n" : "  /items:\n")
            + "    get:\n"
            + "      operationId: op\n"
            + "      parameters:\n"
            + "        - name: p\n"
            + "          in: " + in + "\n"
            + "          required: true\n"
            + "          content:\n"
            + "            application/json:\n"
            + "              schema: " + schema + "\n"
            + "      responses:\n"
            + "        '204': {description: ok}\n";
    }

    private static HttpRequestMatcher expectation(String spec) {
        return new MatcherBuilder(Configuration.configuration(), LOGGER).transformsToMatcher(new Expectation(new OpenAPIDefinition().withSpecUrlOrPayload(spec)));
    }

    private static HttpRequestMatcher matcher(HttpRequest expectation) {
        return new MatcherBuilder(Configuration.configuration(), LOGGER).transformsToMatcher(new Expectation(expectation));
    }

    static String parameterSpec(String version, String in, String style, Boolean explode, String schema, String example) {
        return spec(version, style, explode, schema, example).replace("/items/{p}:", "/items:").replace("in: path", "in: " + in);
    }

    static String spec(String version, String style, Boolean explode, String schema, String example) {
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
