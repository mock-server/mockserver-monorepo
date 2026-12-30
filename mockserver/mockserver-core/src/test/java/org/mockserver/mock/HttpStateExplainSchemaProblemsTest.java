package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.function.BooleanSupplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.OpenAPIDefinition.openAPI;

/**
 * The explain endpoints give each field's schema problems as structured {@code schemaProblems}, beside the
 * unchanged {@code differences} text, redacted as that text is.
 */
public class HttpStateExplainSchemaProblemsTest {

    private static final String ID_IS_AN_INTEGER = "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}},\"required\":[\"name\"]}";
    private static final String CREATE_PET_SPEC = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"pets\",\"version\":\"1\"},\"paths\":{\"/pets\":{\"post\":{"
        + "\"operationId\":\"createPet\",\"requestBody\":{\"required\":true,\"content\":{\"application/json\":{\"schema\":"
        + "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private HttpState httpState;

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private HttpState httpState(Configuration configuration) {
        httpState = new HttpState(configuration, new MockServerLogger(configuration, HttpStateExplainSchemaProblemsTest.class),
            new Scheduler(configuration, new MockServerLogger(configuration, HttpStateExplainSchemaProblemsTest.class), true));
        return httpState;
    }

    @Test
    public void explainUnmatchedGivesABodySchemaFailureAsStructuredProblemsBesideItsText() throws Exception {
        httpState(configuration()).add(new Expectation(request().withMethod("POST").withPath("/orders").withBody(jsonSchema(ID_IS_AN_INTEGER)))
            .withId("orders").thenRespond(response()));

        JsonNode closest = closestExpectation(request().withMethod("POST").withPath("/orders").withBody(json("{\"id\":\"abc\"}")));

        JsonNode problems = closest.path("schemaProblems").path("body");
        assertThat(closest.toString(), problems.size(), is(2));
        JsonNode type = problems.get(0);
        assertThat(type.path("kind").asText(), is("TYPE"));
        assertThat(type.path("schemaType").asText(), is("JSON_SCHEMA"));
        assertThat(type.path("keyword").asText(), is("type"));
        assertThat(type.path("location").asText(), is("$.id"));
        assertThat(type.path("pointer").asText(), is("/id"));
        assertThat(type.path("expected").asText(), is("integer"));
        assertThat(type.path("found").asText(), is("\"abc\""));
        assertThat(type.path("message").asText(), is("expected an integer, found \"abc\""));
        assertThat(type.has("hint"), is(false));
        JsonNode required = problems.get(1);
        assertThat(required.path("kind").asText(), is("REQUIRED"));
        assertThat(required.path("location").asText(), is("$.name"));
        // additive: the text a client reads today is still there, without the body or the whole schema
        String difference = closest.path("differences").path("body").get(0).asText();
        assertThat(difference, containsString("$.id: expected an integer, found \"abc\""));
        assertThat(closest.path("remediation").path("body").asText(), is("request body does not match the expected JSON schema"));
    }

    @Test
    public void explainUnmatchedLeavesSchemaProblemsOutWhenNoFieldFailedASchema() throws Exception {
        httpState(configuration()).add(new Expectation(request().withMethod("GET").withPath("/a")).withId("a").thenRespond(response()));

        JsonNode closest = closestExpectation(request().withMethod("GET").withPath("/b"));

        assertThat(closest.toString(), closest.has("differences"), is(true));
        assertThat(closest.toString(), closest.has("schemaProblems"), is(false));
    }

    @Test
    public void explainUnmatchedLocatesAHeaderSchemaProblemUnderTheHeaderAndHidesACredential() throws Exception {
        httpState(configuration()).add(new Expectation(request().withMethod("GET").withPath("/count")
            .withHeader(header(string("X-Count"), schemaString("{\"type\":\"integer\"}")))
            .withHeader(header(string("Authorization"), schemaString("{\"type\":\"string\",\"pattern\":\"^Basic \"}"))))
            .withId("count").thenRespond(response()));

        JsonNode closest = closestExpectation(request().withMethod("GET").withPath("/count")
            .withHeader("X-Count", "zero")
            .withHeader("Authorization", "Bearer secret-token-value"));

        JsonNode problems = closest.path("schemaProblems").path("headers");
        assertThat(closest.toString(), problems.size() > 0, is(true));
        assertThat(closest.toString(), closest.path("schemaProblems").toString(), not(containsString("secret-token-value")));
        boolean countLocated = false;
        for (JsonNode problem : problems) {
            if ("X-Count".equals(problem.path("location").asText())) {
                countLocated = true;
                assertThat(problem.path("kind").asText(), is("TYPE"));
                assertThat(problem.path("found").asText(), is("\"zero\""));
            }
        }
        assertThat(problems.toString(), countLocated, is(true));
    }

    @Test
    public void explainUnmatchedScrubsARecordedSecretFromTheProblemsAsFromTheDifferences() throws Exception {
        httpState(configuration().redactSecretsInLog(true)).add(new Expectation(request().withMethod("POST").withPath("/orders").withBody(jsonSchema(ID_IS_AN_INTEGER)))
            .withId("orders").thenRespond(response()));

        JsonNode closest = closestExpectation(request().withMethod("POST").withPath("/orders")
            .withHeader("Authorization", "Bearer s3cr3t-t0ken-0123456789")
            .withBody(json("{\"id\":\"s3cr3t-t0ken-0123456789\"}")));

        assertThat(closest.toString(), closest.path("schemaProblems").path("body").size() > 0, is(true));
        assertThat(closest.toString(), closest.toString(), not(containsString("s3cr3t-t0ken-0123456789")));
    }

    @Test
    public void explainUnmatchedKeepsTheProblemsOfAnOpenApiOperationsBody() throws Exception {
        httpState(configuration()).add(new Expectation(openAPI(CREATE_PET_SPEC, "createPet")).withId("pets").thenRespond(response()));

        JsonNode closest = closestExpectation(request().withMethod("POST").withPath("/pets")
            .withHeader("Content-Type", "application/json")
            .withBody(json("{\"id\":\"abc\"}")));

        JsonNode problems = closest.path("schemaProblems").path("body");
        assertThat(closest.toString(), problems.size(), is(1));
        assertThat(problems.get(0).path("location").asText(), is("$.id"));
        assertThat(problems.get(0).path("kind").asText(), is("TYPE"));
    }

    @Test
    public void debugMismatchGivesEachResultsSchemaProblems() throws Exception {
        httpState(configuration()).add(new Expectation(request().withMethod("POST").withPath("/orders").withBody(jsonSchema(ID_IS_AN_INTEGER)))
            .withId("orders").thenRespond(response()));

        HttpResponse response = httpState.debugMismatch(request().withMethod("PUT").withBody(
            "{\"method\":\"POST\",\"path\":\"/orders\",\"body\":{\"type\":\"JSON\",\"json\":{\"id\":\"abc\"}}}"));
        JsonNode result = objectMapper.readTree(response.getBodyAsString()).path("results").get(0);

        JsonNode problems = result.path("schemaProblems").path("body");
        assertThat(result.toString(), problems.size(), is(2));
        assertThat(problems.get(0).path("location").asText(), is("$.id"));
        assertThat(problems.get(1).path("kind").asText(), is("REQUIRED"));
    }

    @Test
    public void debugMismatchHidesACredentialHeadersValueInItsSchemaProblems() throws Exception {
        httpState(configuration()).add(new Expectation(request().withMethod("GET").withPath("/count")
            .withHeader(header(string("Authorization"), schemaString("{\"type\":\"string\",\"pattern\":\"^Basic \"}"))))
            .withId("count").thenRespond(response()));

        HttpResponse response = httpState.debugMismatch(request().withMethod("PUT").withBody(
            "{\"method\":\"GET\",\"path\":\"/count\",\"headers\":{\"Authorization\":[\"Bearer secret-token-value\"]}}"));
        JsonNode result = objectMapper.readTree(response.getBodyAsString()).path("results").get(0);

        JsonNode problems = result.path("schemaProblems").path("headers");
        assertThat(result.toString(), problems.size() > 0, is(true));
        assertThat(result.toString(), result.path("schemaProblems").toString(), not(containsString("secret-token-value")));
        boolean authorizationLocated = false;
        for (JsonNode problem : problems) {
            if ("Authorization".equals(problem.path("location").asText())) {
                authorizationLocated = true;
                assertThat(problem.toString(), problem.path("found").asText(), is("a redacted value"));
            }
        }
        assertThat(problems.toString(), authorizationLocated, is(true));
    }

    @Test
    public void explainGivesASkippedExpectationsSchemaProblems() throws Exception {
        httpState(configuration()).add(
            new Expectation(request().withMethod("POST").withPath("/orders").withBody(jsonSchema(ID_IS_AN_INTEGER))).withId("orders").thenRespond(response()),
            new Expectation(request()).withId("catch-all").thenRespond(response())
        );
        HttpRequest recorded = request().withMethod("POST").withPath("/orders").withBody(json("{\"id\":\"abc\"}"));
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setLogLevel(org.slf4j.event.Level.INFO).setCorrelationId("corr-1")
            .setEpochTime(httpState.getRequestMatchers().lastModifiedEpochMillis() + 1).setHttpRequest(recorded));
        HttpRequest explainRequest = request().withMethod("PUT").withPath("/mockserver/explain").withQueryStringParameter("correlationId", "corr-1");
        HttpResponse response = httpState.explain(explainRequest);
        for (long deadline = System.currentTimeMillis() + 5000; response.getStatusCode() == 404 && System.currentTimeMillis() < deadline; response = httpState.explain(explainRequest)) {
            Thread.sleep(20);
        }
        JsonNode explanation = objectMapper.readTree(response.getBodyAsString());

        JsonNode skipped = explanation.path("skippedExpectations").get(0);
        assertThat(explanation.toString(), skipped.path("expectationId").asText(), is("orders"));
        assertThat(skipped.toString(), skipped.path("schemaProblems").path("body").get(0).path("location").asText(), is("$.id"));
    }

    private JsonNode closestExpectation(HttpRequest unmatched) throws Exception {
        log(unmatched);
        pollUntilTrue(() -> {
            try {
                return explainUnmatched().path("unmatchedRequestCount").asInt() >= 1;
            } catch (Exception e) {
                return false;
            }
        });
        return explainUnmatched().path("unmatchedRequests").get(0).path("closestExpectations").get(0);
    }

    private void log(HttpRequest unmatched) {
        httpState.log(new LogEntry()
            .setType(NO_MATCH_RESPONSE)
            .setLogLevel(org.slf4j.event.Level.INFO)
            .setHttpRequest(unmatched)
            .setHttpResponse(response().withStatusCode(404))
            .setMessageFormat("no expectation for:{}returning response:{}")
            .setArguments(unmatched, response().withStatusCode(404)));
    }

    private JsonNode explainUnmatched() throws Exception {
        return objectMapper.readTree(httpState.explainUnmatched(request().withMethod("PUT").withBody("{\"limit\":10}")).getBodyAsString());
    }

    private static void pollUntilTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not met within 10 seconds");
            }
            Thread.sleep(20);
        }
    }
}
