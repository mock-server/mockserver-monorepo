package org.mockserver.openapi;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.load.LoadScenarioFromOpenAPI;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The maxOpenAPIImport* totals set on a {@link Configuration} instance are the ones an OpenAPI import enforces.
 * Only instance values are set, never the static properties, so this runs in the parallel phase.
 */
public class OpenAPIImportTotalConfigurationTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenAPIImportTotalConfigurationTest.class);
    // every operation's 200 response is an object of ten integer properties, about 25 values and 200 characters
    private static final String SPEC = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"limits\",\"version\":\"1\"},\"paths\":{" +
        IntStream.range(0, 2)
            .mapToObj(i -> "\"/p" + i + "\":{\"get\":{\"operationId\":\"op" + i + "\",\"responses\":{\"200\":{\"description\":\"ok\"," +
                "\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Thing\"}}}}}}}")
            .collect(Collectors.joining(",")) +
        "},\"components\":{\"schemas\":{\"Thing\":{\"type\":\"object\",\"properties\":{" +
        IntStream.range(0, 10)
            .mapToObj(i -> "\"field" + i + "\":{\"type\":\"integer\"}")
            .collect(Collectors.joining(",")) +
        "}}}}}";
    // the same operations, each also taking a ten-integer object as its request body
    private static final String SPEC_WITH_REQUEST_BODY = SPEC.replace("\"responses\"",
        "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Thing\"}}}},\"responses\"");
    // one operation whose request body has a 5000-character maxLength string, for the maxLength+1 mutation
    private static final String SPEC_WITH_LONG_STRING = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"long\",\"version\":\"1\"},\"paths\":{" +
        "\"/things\":{\"post\":{\"operationId\":\"createThing\",\"requestBody\":{\"required\":true,\"content\":{\"application/json\":{\"schema\":" +
        "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\",\"maxLength\":5000}}}}}}," +
        "\"responses\":{\"201\":{\"description\":\"created\"}}}}}}";

    private Scheduler scheduler;
    private HttpState httpState;

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    @Test
    public void shouldImportWithinTheDefaultTotals() {
        assertThat(new OpenAPIConverter(LOGGER, configuration()).buildExpectations(SPEC, null), hasSize(2));
    }

    @Test
    public void shouldEnforceTheValuesTotalSetOnTheInstance() {
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> new OpenAPIConverter(LOGGER, configuration().maxOpenAPIImportExampleValues(5L)).buildExpectations(SPEC, null));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("together they exceed the limit of 5 values for one request or initializer file"));
    }

    @Test
    public void shouldEnforceTheCharactersTotalSetOnTheInstance() {
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> new OpenAPIConverter(LOGGER, configuration().maxOpenAPIImportExampleCharacters(10L)).buildExpectations(SPEC, null));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("together they exceed the limit of 10 characters for one request or initializer file"));
    }

    @Test
    public void shouldEnforceTheSerializedCharactersTotalSetOnTheInstance() {
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> new OpenAPIConverter(LOGGER, configuration().maxOpenAPIImportSerializedExampleCharacters(10L)).buildExpectations(SPEC, null));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("the limit of 10 serialised characters for one request or initializer file"));
    }

    @Test(timeout = 120_000)
    public void shouldImportASpecOverTheDefaultTotalsOnceTheyAreRaised() {
        // twenty-five operations of 900000 characters each pass the 20000000-character default totals
        String paths = IntStream.range(0, 25)
            .mapToObj(i -> "\"/p" + i + "\":{\"get\":{\"operationId\":\"op" + i + "\",\"responses\":{\"200\":{\"description\":\"ok\"," +
                "\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Big\"}}}}}}}")
            .collect(Collectors.joining(","));
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"big\",\"version\":\"1\"},\"paths\":{" + paths +
            "},\"components\":{\"schemas\":{\"Big\":{\"type\":\"string\",\"pattern\":\"^a{900000}$\"}}}}";

        assertThat(assertThrows(GeneratedExampleTooLargeException.class, () -> new OpenAPIConverter(LOGGER, configuration()).buildExpectations(spec, null)).isImportTotalExceeded(), is(true));
        Configuration raised = configuration()
            .maxOpenAPIImportExampleCharacters(40_000_000L)
            .maxOpenAPIImportSerializedExampleCharacters(40_000_000L);
        assertThat(new OpenAPIConverter(LOGGER, raised).buildExpectations(spec, null), hasSize(25));
    }

    @Test
    public void shouldEnforceTheInstanceTotalOnTheLoadScenarioGenerator() {
        // the request bodies of a generated load scenario share one total too
        assertThat(LoadScenarioFromOpenAPI.generate("s", SPEC_WITH_REQUEST_BODY, null, null, LOGGER, configuration()), notNullValue());
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> LoadScenarioFromOpenAPI.generate("s", SPEC_WITH_REQUEST_BODY, null, null, LOGGER, configuration().maxOpenAPIImportExampleValues(5L)));
        assertThat(tooLarge.isImportTotalExceeded(), is(true));
    }

    @Test
    public void shouldEnforceTheInstanceTotalOnExampleRequests() {
        assertThat(new OpenAPIConverter(LOGGER, configuration()).buildExampleRequests(SPEC_WITH_REQUEST_BODY).size(), is(2));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> new OpenAPIConverter(LOGGER, configuration().maxOpenAPIImportExampleValues(5L)).buildExampleRequests(SPEC_WITH_REQUEST_BODY));
        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("the limit of 5 values"));
    }

    @Test
    public void shouldEnforceTheInstanceTotalOnAContractTestRun() {
        Function<HttpRequest, HttpResponse> ok = request -> HttpResponse.response().withStatusCode(200)
            .withHeader("content-type", "application/json").withBody("{}");

        // within the default total every operation gets its example request
        List<OpenApiContractTest.ContractTestResult> within = new OpenApiContractTest(LOGGER, configuration())
            .runContractTests(SPEC_WITH_REQUEST_BODY, "http://localhost:1", null, ok);
        assertThat(within, hasSize(2));
        assertThat(within.stream().allMatch(result -> result.getRequestSent() != null), is(true));

        // over the instance total a run reports the operations it could not build, with the total's error
        List<OpenApiContractTest.ContractTestResult> over = new OpenApiContractTest(LOGGER, configuration().maxOpenAPIImportExampleValues(5L))
            .runContractTests(SPEC_WITH_REQUEST_BODY, "http://localhost:1", null, ok);
        assertThat(over, hasSize(2));
        assertThat(over.stream().noneMatch(OpenApiContractTest.ContractTestResult::isPassed), is(true));
        assertThat(over.stream().allMatch(result -> result.getRequestSent() == null), is(true));
        assertThat(String.join("\n", over.get(0).getValidationErrors()), containsString("together they exceed the limit of 5 values"));
    }

    @Test
    public void shouldBoundResiliencyMutationsByTheInstanceCharactersTotal() {
        Function<HttpRequest, HttpResponse> badRequest = request -> HttpResponse.response().withStatusCode(400);

        // the maxLength+1 mutation is a 5001-character string: kept within the default total, skipped within 1000
        assertThat(maxLengthMutations(new OpenApiResiliencyTest(LOGGER, configuration())
            .runResiliencyTests(SPEC_WITH_LONG_STRING, "http://localhost:1", null, badRequest)), is(1L));
        assertThat(maxLengthMutations(new OpenApiResiliencyTest(LOGGER, configuration().maxOpenAPIImportExampleCharacters(1_000L))
            .runResiliencyTests(SPEC_WITH_LONG_STRING, "http://localhost:1", null, badRequest)), is(0L));
    }

    private static long maxLengthMutations(OpenApiResiliencyTest.ResiliencyTestReport report) {
        return report.getResults().stream()
            .filter(result -> result.getMutationDescription().contains("maxLength+1"))
            .count();
    }

    @Test
    public void shouldRejectABaselineCompareOverTheInstanceTotalWithBadRequest() {
        startHttpState(configuration().maxOpenAPIImportExampleValues(5L));

        HttpResponse response = send(request("/mockserver/baseline/compare").withMethod("PUT")
            .withBody("{\"baseline\":[{\"specUrlOrPayload\":" + SPEC + "}],\"current\":[]}"));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("the limit of 5 values"));
    }

    @Test
    public void shouldCompareABaselineWithinTheInstanceTotal() {
        startHttpState(configuration().maxOpenAPIImportExampleValues(1_000L));

        HttpResponse response = send(request("/mockserver/baseline/compare").withMethod("PUT")
            .withBody("{\"baseline\":[{\"specUrlOrPayload\":" + SPEC + "}],\"current\":[]}"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(200));
    }

    @Test
    public void shouldRejectAnOpenAPIImportOverTheInstanceTotalWithBadRequest() {
        startHttpState(configuration().maxOpenAPIImportExampleValues(5L));

        HttpResponse response = send(request("/mockserver/openapi").withMethod("PUT").withBody("{\"specUrlOrPayload\":" + SPEC + "}"));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("the limit of 5 values"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldRejectAnExpectationArrayOverTheInstanceTotalWithBadRequest() {
        startHttpState(configuration().maxOpenAPIImportSerializedExampleCharacters(10L));

        HttpResponse response = send(request("/mockserver/expectation").withMethod("PUT").withBody("[{\"specUrlOrPayload\":" + SPEC + "}]"));

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("the limit of 10 serialised characters"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldAcceptAnOpenAPIImportWithinTheInstanceTotal() {
        startHttpState(configuration().maxOpenAPIImportExampleValues(1_000L));

        HttpResponse response = send(request("/mockserver/openapi").withMethod("PUT").withBody("{\"specUrlOrPayload\":" + SPEC + "}"));

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(201));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), hasSize(2));
    }

    private void startHttpState(Configuration configuration) {
        // asynchronous, as under Netty: the import runs on the scheduler's executor, which answers a bad request with 400
        scheduler = new Scheduler(configuration, LOGGER);
        httpState = new HttpState(configuration, LOGGER, scheduler);
    }

    private HttpResponse send(HttpRequest request) {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter(httpState.getConfiguration());
        assertThat(httpState.handle(request, responseWriter, false), is(true));
        HttpResponse response = responseWriter.awaitResponse();
        assertThat("a response", response, notNullValue());
        return response;
    }

    private static class CapturingResponseWriter extends ResponseWriter {
        private final CompletableFuture<HttpResponse> response = new CompletableFuture<>();

        private CapturingResponseWriter(Configuration configuration) {
            super(configuration, LOGGER);
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response.complete(response);
        }

        private HttpResponse awaitResponse() {
            try {
                return response.get(30, TimeUnit.SECONDS);
            } catch (Exception noResponse) {
                return null;
            }
        }
    }
}
