package org.mockserver.openapi;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * {@code __generationOptions__} in the {@code operationsAndResponses} of {@code PUT /mockserver/openapi} passes the REST
 * schema and reaches the import. Realistic values are set off on the instance only, so this runs in the parallel phase.
 */
public class OpenAPIGenerationOptionsRestTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenAPIGenerationOptionsRestTest.class);
    private static final String SPEC = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"rest options\",\"version\":\"1\"},\"paths\":{" +
        "\"/code\":{\"get\":{\"operationId\":\"getCode\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Code\"}}}}}}," +
        "\"post\":{\"operationId\":\"createCode\",\"responses\":{\"201\":{\"description\":\"created\",\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Code\"}}}}}}}}," +
        "\"components\":{\"schemas\":{\"Code\":{\"type\":\"object\",\"properties\":{\"reference\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{12}$\"}}}}}}";

    private final Configuration configuration = configuration().generateRealisticExampleValues(false);
    private Scheduler scheduler;
    private HttpState httpState;

    @Before
    public void start() {
        // asynchronous, as under Netty: the import runs on the scheduler's executor
        scheduler = new Scheduler(configuration, LOGGER);
        httpState = new HttpState(configuration, LOGGER, scheduler);
    }

    @After
    public void stop() {
        httpState.stop();
        scheduler.shutdown();
    }

    @Test
    public void shouldAcceptOptionsOnlyAndImportEveryOperationWithTheSeed() {
        HttpResponse response = put("{\"__generationOptions__\":{\"seed\":7}}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(201));
        Map<String, String> bodies = importedBodies();
        assertThat(bodies.keySet(), is(Set.of("getCode", "createCode")));
        assertThat(bodies, is(expectedBodies(Map.of("seed", 7))));
        assertThat(bodies, is(not(expectedBodies(Map.of("seed", 987654)))));
    }

    @Test
    public void shouldAcceptOptionsBesideAnOperationAndEveryDeclaredOption() {
        HttpResponse response = put("{\"__generationOptions__\":{\"seed\":\"7\",\"realisticValues\":false,\"fieldOverrides\":{\"other\":\"x\"}},\"getCode\":\"200\"}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(201));
        assertThat(importedBodies(), is(Map.of("getCode", expectedBodies(Map.of("seed", 7)).get("getCode"))));
    }

    @Test
    public void shouldRejectAnUndeclaredOption() {
        HttpResponse response = put("{\"__generationOptions__\":{\"sead\":7}}");

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("sead"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldRejectASeedStringThatIsNotAnInteger() {
        HttpResponse response = put("{\"__generationOptions__\":{\"seed\":\"seven\"}}");

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("seed"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldRejectARealisticValuesStringThatIsNotTrueOrFalse() {
        HttpResponse response = put("{\"__generationOptions__\":{\"realisticValues\":\"yes\"}}");

        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("realisticValues"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), is(empty()));
    }

    @Test
    public void shouldAcceptTheStringFormsOfSeedAndRealisticValues() {
        HttpResponse response = put("{\"__generationOptions__\":{\"seed\":\" 7 \",\"realisticValues\":\" False \"}}");

        assertThat(response.getBodyAsString(), response.getStatusCode(), is(201));
        assertThat(importedBodies(), is(expectedBodies(Map.of("seed", 7))));
    }

    private HttpResponse put(String operationsAndResponses) {
        return send(request("/mockserver/openapi").withMethod("PUT")
            .withBody("{\"specUrlOrPayload\":" + SPEC + ",\"operationsAndResponses\":" + operationsAndResponses + "}"));
    }

    private Map<String, String> importedBodies() {
        return httpState.getRequestMatchers().retrieveActiveExpectations(null).stream()
            .collect(Collectors.toMap(expectation -> ((OpenAPIDefinition) expectation.getHttpRequest()).getOperationId(), expectation -> expectation.getHttpResponse().getBodyAsString()));
    }

    private Map<String, String> expectedBodies(Map<String, Object> options) {
        return new OpenAPIConverter(LOGGER, configuration).buildExpectations(SPEC, Map.of(GenerationOptions.OPERATIONS_KEY, options)).stream()
            .collect(Collectors.toMap(expectation -> ((OpenAPIDefinition) expectation.getHttpRequest()).getOperationId(), expectation -> expectation.getHttpResponse().getBodyAsString()));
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
