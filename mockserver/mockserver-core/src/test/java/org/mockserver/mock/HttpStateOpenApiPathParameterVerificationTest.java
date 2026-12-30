package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.model.RequestDefinition;
import org.mockserver.openapi.OpenApiExampleMatchesExpectationTest;
import org.mockserver.openapi.OpenAPIConverter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.RequestDefinitionSerializer;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationTimes;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A request matched through an expectation imported from OpenAPI is found again by a verification, a retrieval or a log clear with
 * the same {@link OpenAPIDefinition}, as is one no expectation matched: the control plane reads a literal path's array or
 * object path parameter, and an array or object query, header or cookie, as a data-plane match does.
 */
public class HttpStateOpenApiPathParameterVerificationTest {

    private static final String OBJECT = "{type: object, properties: {k: {type: string}}}";
    // appended to a schema, as the line after it, to give the parameter an example
    private static final String EXAMPLE = "\n          example: ";

    private Configuration configuration;
    private Scheduler scheduler;
    private HttpState httpState;

    @Before
    public void createHttpState() {
        configuration = Configuration.configuration();
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateOpenApiPathParameterVerificationTest.class);
        scheduler = new Scheduler(configuration, logger);
        httpState = new HttpState(configuration, logger, scheduler);
    }

    @After
    public void stopHttpState() {
        httpState.stop();
        scheduler.shutdown();
    }

    @Test
    public void shouldVerifyAndRetrieveASimpleExplodedObject() throws Exception {
        assertMatchedVerifiedAndRetrieved(spec("simple", true, OBJECT), "/items/k=v");
    }

    @Test
    public void shouldVerifyAndRetrieveASimpleObject() throws Exception {
        assertMatchedVerifiedAndRetrieved(spec("simple", false, OBJECT), "/items/k,v");
    }

    @Test
    public void shouldVerifyAndRetrieveALabelExplodedObject() throws Exception {
        assertMatchedVerifiedAndRetrieved(spec("label", true, OBJECT), "/items/.k=v");
    }

    @Test
    public void shouldVerifyAndRetrieveAnObjectWithAnEscapedValue() throws Exception {
        assertMatchedVerifiedAndRetrieved(spec("simple", true, "{type: object, properties: {k: {type: string, enum: ['a,b']}}}"), "/items/k=a%2Cb");
    }

    @Test
    public void shouldVerifyAndRetrieveAPathArrayInEachStyle() throws Exception {
        String array = "{type: array, items: {type: string, enum: ['a,b', 'c']}, minItems: 2}" + EXAMPLE + "['a,b', 'c']";
        assertExampleMatchedVerifiedAndRetrieved(spec(null, null, array), "/items/a%2Cb,c");
        assertExampleMatchedVerifiedAndRetrieved(spec("label", false, array), "/items/.a%2Cb,c");
        assertExampleMatchedVerifiedAndRetrieved(spec("label", true, array), "/items/.a%2Cb.c");
        assertExampleMatchedVerifiedAndRetrieved(spec("matrix", false, array), "/items/;p=a%2Cb,c");
        assertExampleMatchedVerifiedAndRetrieved(spec("matrix", true, array), "/items/;p=a%2Cb;p=c");
    }

    @Test
    public void shouldVerifyAndRetrieveAnIntegerOrNumberPathArray() throws Exception {
        assertExampleMatchedVerifiedAndRetrieved(spec(null, null, "{type: array, items: {type: integer}}" + EXAMPLE + "[1, 2]"), "/items/1,2");
        assertExampleMatchedVerifiedAndRetrieved(spec(null, null, "{type: array, items: {type: number}}" + EXAMPLE + "[1.5, 2]"), "/items/1.5,2");
    }

    @Test
    public void shouldVerifyAndRetrieveAScalarPathParameter() throws Exception {
        assertExampleMatchedVerifiedAndRetrieved(spec(null, null, "{type: integer}" + EXAMPLE + "1"), "/items/1");
        assertExampleMatchedVerifiedAndRetrieved(spec(null, null, "{type: string, enum: ['a=b']}" + EXAMPLE + "'a=b'"), "/items/a=b");
    }

    @Test
    public void shouldVerifyAndRetrieveAPathArrayThatNoExpectationMatched() throws Exception {
        assertExampleVerifiedWithoutAMatch(spec(null, null, "{type: array, items: {type: integer}}" + EXAMPLE + "[1, 2]"), "/items/1,2");
        assertExampleVerifiedWithoutAMatch(spec("matrix", true, "{type: array, items: {type: string}, minItems: 2}" + EXAMPLE + "['a', 'b']"), "/items/;p=a;p=b");
    }

    @Test
    public void shouldVerifyAndRetrieveAQueryHeaderOrCookieArrayOrObject() throws Exception {
        String integers = "{type: array, items: {type: integer}, minItems: 2}";
        String object = "{type: object, properties: {min: {type: string}, max: {type: string}}, required: [min, max]}";
        for (String in : new String[]{"query", "header", "cookie"}) {
            assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.0.3", in, null, null, integers), "/items");
            assertExampleVerifiedWithoutAMatch(parameterSpec("3.0.3", in, null, null, integers), "/items");
        }
        assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.0.3", "query", "form", false, object), "/items");
        assertExampleVerifiedWithoutAMatch(parameterSpec("3.0.3", "query", "form", false, object), "/items");
        assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.1.0", "query", "deepObject", true, object), "/items");
        assertExampleVerifiedWithoutAMatch(parameterSpec("3.1.0", "query", "deepObject", true, object), "/items");
        assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.1.0", "query", "form", false, object), "/items");
        assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.0.3", "header", "simple", true, object), "/items");
        assertExampleMatchedVerifiedAndRetrieved(parameterSpec("3.1.0", "cookie", null, null, object), "/items");
    }

    @Test
    public void shouldDeliberatelyStillVerifyAndRetrieveAScalarQueryValueAsReceivedThatTheDataPlaneSplits() throws Exception {
        String spec = parameterSpec("3.0.3", "query", "form", false, "{type: string, enum: ['a,b']}");
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "a,b")));

        assertVerifiedRetrievedAndCleared(spec, "/items");
    }

    @Test
    public void shouldNotVerifyOrRetrieveAFormQueryArrayWhoseItemsAreNotOfTheItemType() throws Exception {
        String spec = parameterSpec("3.0.3", "query", "form", false, "{type: array, items: {type: integer}}");
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request().withMethod("GET").withPath("/items").withQueryStringParameter("p", "1,x")));
        assertThat("the request is recorded", verify(request().withPath("/items"), VerificationTimes.exactly(1)), is(emptyOrNullString()));

        assertThat(verify(new OpenAPIDefinition().withSpecUrlOrPayload(spec), VerificationTimes.exactly(0)), is(emptyOrNullString()));
        assertThat(verify(new OpenAPIDefinition().withSpecUrlOrPayload(spec), VerificationTimes.atLeast(1)), not(emptyOrNullString()));
        assertThat(retrieve(spec), not(containsString("/items")));
    }

    @Test
    public void shouldVerifyAndRetrieveAContentParameterAsOneJsonDocument() throws Exception {
        for (String version : new String[]{"3.0.3", "3.1.0"}) {
            for (String in : new String[]{"query", "header", "cookie"}) {
                for (String[] schemaAndValue : OpenApiExampleMatchesExpectationTest.CONTENT_PARAMETERS) {
                    String spec = OpenApiExampleMatchesExpectationTest.contentParameterSpec(version, in, schemaAndValue[0]);
                    assertMatchedVerifiedAndRetrieved(spec, OpenApiExampleMatchesExpectationTest.contentParameterRequest(in, schemaAndValue[1]), "/items");
                    httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(OpenApiExampleMatchesExpectationTest.contentParameterRequest(in, schemaAndValue[1])));
                    assertVerifiedRetrievedAndCleared(spec, "/items");
                }
            }
            String spec = OpenApiExampleMatchesExpectationTest.contentParameterSpec(version, "path", "{type: array, items: {type: string}, minItems: 2}");
            assertMatchedVerifiedAndRetrieved(spec, OpenApiExampleMatchesExpectationTest.contentParameterRequest("path", "[\"a\",\"b\"]"), "/items/[\\\"a\\\",\\\"b\\\"]");
        }
    }

    @Test
    public void shouldKeepVerifyingAPathParameterThatIsNotFromOpenApiAgainstAnyOfItsItems() throws Exception {
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request().withMethod("GET").withPath("/items/a,b")));

        assertThat(verify(request().withPath("/items/{p}").withPathParameter("p", "a"), VerificationTimes.exactly(1)), is(emptyOrNullString()));
    }

    @Test
    public void shouldVerifyAndRetrieveARequestThatNoExpectationMatched() throws Exception {
        String spec = spec("simple", true, OBJECT);
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request().withMethod("GET").withPath("/items/k=v")));

        assertVerifiedRetrievedAndCleared(spec, "/items/k=v");
    }

    @Test
    public void shouldRetrieveAndClearALiteralPathExpectationWhoseObjectPathParameterFitsTheSpec() {
        OpenAPIDefinition definition = new OpenAPIDefinition().withSpecUrlOrPayload(spec("simple", true, OBJECT));
        httpState.add(new Expectation(definition).thenRespond(response().withStatusCode(204)));
        httpState.add(new Expectation(request().withMethod("GET").withPath("/items/{p}").withPathParameter("p", "x")).thenRespond(response()));
        httpState.add(new Expectation(request().withMethod("GET").withPath("/items/k=v")).thenRespond(response()));

        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(definition).size(), is(2));
        httpState.clear(request("/mockserver/clear")
            .withMethod("PUT")
            .withQueryStringParameter("type", "EXPECTATIONS")
            .withBody(definition(spec("simple", true, OBJECT))));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(1));
        HttpRequest remaining = (HttpRequest) httpState.getRequestMatchers().retrieveActiveExpectations(null).get(0).getHttpRequest();
        assertThat(remaining.getPath().getValue(), is("/items/{p}"));
    }

    private void assertMatchedVerifiedAndRetrieved(String spec, String path) throws Exception {
        httpState.add(new Expectation(new OpenAPIDefinition().withSpecUrlOrPayload(spec)).thenRespond(response().withStatusCode(204)));
        HttpRequest received = request().withMethod("GET").withPath(path);
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(received));
        assertThat("data-plane match of " + path, httpState.firstMatchingExpectation(received), is(notNullValue()));

        assertVerifiedRetrievedAndCleared(spec, path);
    }

    /**
     * As {@link #assertExampleMatchedVerifiedAndRetrieved} for {@code received}, whose path appears in the retrieved
     * JSON as {@code retrievedPath}.
     */
    private void assertMatchedVerifiedAndRetrieved(String spec, HttpRequest received, String retrievedPath) throws Exception {
        OpenAPIDefinition definition = new OpenAPIDefinition().withSpecUrlOrPayload(spec);
        httpState.add(new Expectation(definition).thenRespond(response().withStatusCode(204)));
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(received));
        assertThat("data-plane match of " + received, httpState.firstMatchingExpectation(received), is(notNullValue()));

        assertVerifiedRetrievedAndCleared(spec, retrievedPath);
        httpState.getRequestMatchers().clear(definition);
    }

    private String verify(RequestDefinition requestDefinition, VerificationTimes times) throws Exception {
        return httpState.verify(new Verification().withRequest(requestDefinition).withTimes(times)).get(10, TimeUnit.SECONDS);
    }

    private String retrieve(String spec) {
        return httpState.retrieve(request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", "REQUESTS")
            .withQueryStringParameter("format", "JSON")
            .withBody(definition(spec))).getBodyAsString();
    }

    /**
     * Logs the example request generated from {@code spec}, checks it matches the expectation generated from it, then
     * that a verification, retrieval and clear with the spec find it.
     */
    private void assertExampleMatchedVerifiedAndRetrieved(String spec, String path) throws Exception {
        HttpRequest received = new OpenAPIConverter(new MockServerLogger()).buildExampleRequests(spec).get("op").withMethod("GET");
        assertThat(spec, received.getPath().getValue(), is(path));
        Expectation expectation = new Expectation(new OpenAPIDefinition().withSpecUrlOrPayload(spec)).thenRespond(response().withStatusCode(204));
        httpState.add(expectation);
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(received));
        assertThat("data-plane match of " + received, httpState.firstMatchingExpectation(received), is(notNullValue()));

        assertVerifiedRetrievedAndCleared(spec, path);
        httpState.getRequestMatchers().clear(new OpenAPIDefinition().withSpecUrlOrPayload(spec));
    }

    private void assertExampleVerifiedWithoutAMatch(String spec, String path) throws Exception {
        HttpRequest received = new OpenAPIConverter(new MockServerLogger()).buildExampleRequests(spec).get("op").withMethod("GET");
        assertThat(spec, received.getPath().getValue(), is(path));
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(received));

        assertVerifiedRetrievedAndCleared(spec, path);
    }

    private void assertVerifiedRetrievedAndCleared(String spec, String path) throws Exception {
        String body = retrieveRecordedRequests(spec);
        assertThat("retrieval of " + path, body, containsString("\"" + path + "\""));
        String verification = httpState.verify(new Verification()
            .withRequest(new OpenAPIDefinition().withSpecUrlOrPayload(spec))
            .withTimes(VerificationTimes.exactly(1))).get(10, TimeUnit.SECONDS);
        assertThat("verification of " + path, verification, is(emptyOrNullString()));

        httpState.clear(request("/mockserver/clear")
            .withMethod("PUT")
            .withQueryStringParameter("type", "LOG")
            .withBody(definition(spec)));
        String afterClear = httpState.verify(new Verification()
            .withRequest(new OpenAPIDefinition().withSpecUrlOrPayload(spec))
            .withTimes(VerificationTimes.exactly(0))).get(10, TimeUnit.SECONDS);
        assertThat("clear of " + path, afterClear, is(emptyOrNullString()));
    }

    private static String definition(String spec) {
        return new RequestDefinitionSerializer(new MockServerLogger()).serialize(new OpenAPIDefinition().withSpecUrlOrPayload(spec));
    }

    /**
     * @return the recorded requests the definition retrieves, waiting for the event log to record the request
     */
    private String retrieveRecordedRequests(String spec) throws InterruptedException {
        String body = "";
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        while (System.currentTimeMillis() < deadline) {
            HttpResponse response = httpState.retrieve(request("/mockserver/retrieve")
                .withMethod("PUT")
                .withQueryStringParameter("type", "REQUESTS")
                .withQueryStringParameter("format", "JSON")
                .withBody(definition(spec)));
            body = response.getBodyAsString();
            if (body != null && body.contains("/items")) {
                return body;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return body;
    }

    private static String parameterSpec(String version, String in, String style, Boolean explode, String schema) {
        return spec(style, explode, schema).replace("openapi: 3.0.3", "openapi: " + version).replace("/items/{p}:", "/items:").replace("in: path", "in: " + in);
    }

    /**
     * Unless {@code schema} ends with an {@link #EXAMPLE}, the example request is generated from the schema.
     */
    private static String spec(String style, Boolean explode, String schema) {
        return "openapi: 3.0.3\n"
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
            + "      responses:\n"
            + "        '204': {description: ok}\n";
    }
}
