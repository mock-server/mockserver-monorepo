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
 * object path parameter as a data-plane match does, split by its style and percent-decoded.
 */
public class HttpStateOpenApiPathParameterVerificationTest {

    private static final String OBJECT = "{type: object, properties: {k: {type: string}}}";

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

    private void assertVerifiedRetrievedAndCleared(String spec, String path) throws Exception {
        String body = retrieveRecordedRequests(spec);
        assertThat("retrieval of " + path, body, containsString(path));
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
            if (body != null && body.contains("/items/")) {
                return body;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return body;
    }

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
