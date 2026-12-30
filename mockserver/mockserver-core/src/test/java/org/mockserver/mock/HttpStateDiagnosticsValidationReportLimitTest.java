package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.log.model.LogEntry;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.AnyOfRequestDefinition.requestAnyOf;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS;

/**
 * A diagnostic that compares one request with many expectations, or with every branch of many anyOf expectations,
 * keeps at most about {@code maxJsonSchemaErrorCharacters} of validation text in its response. Reads only the default
 * limit.
 */
public class HttpStateDiagnosticsValidationReportLimitTest {

    // a report lists at most 25 problems, so it takes this many expectations' reports to reach the limit
    private static final int EXPECTATIONS = 60;
    private HttpState httpState;

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void shouldKeepTheReportsOfEveryComparedExpectationWithinOneLimit() {
        Configuration configuration = configuration();
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateDiagnosticsValidationReportLimitTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        String schema = schemaWithAllowedValues(20);
        for (int i = 0; i < EXPECTATIONS; i++) {
            httpState.add(new Expectation(request().withPath("/p").withBody(jsonSchema(schema))).withId("e" + i).thenRespond(response()));
        }
        String body = listOf(3_000);

        HttpResponse response = httpState.debugMismatch(request().withMethod("PUT")
            .withBody("{\"path\":\"/p\",\"body\":{\"type\":\"JSON\",\"json\":" + body + "}}"));

        assertThat(response.getStatusCode(), is(200));
        String report = response.getBodyAsString();
        assertThat(report, containsString("expected one of "));
        assertThat(report, containsString("3000 errors not shown, raise maxJsonSchemaErrorCharacters"));
        // without one shared limit the response would be about twice the limit
        assertThat((long) report.length(), lessThan(3 * DEFAULT_MAX_ERROR_CHARACTERS + EXPECTATIONS * 3L * (body.length() + schema.length())));
    }

    @Test
    public void shouldKeepTheReportsOfEveryAnyOfBranchWithinOneLimit() throws Exception {
        Configuration configuration = configuration();
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateDiagnosticsValidationReportLimitTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        String schema = schemaWithAllowedValues(20);
        for (int i = 0; i < EXPECTATIONS; i++) {
            httpState.add(new Expectation(requestAnyOf(
                request().withPath("/p").withBody(jsonSchema(schema)),
                request().withPath("/p").withMethod("POST").withBody(jsonSchema(schema))
            )).withId("e" + i).thenRespond(response()));
        }
        String body = listOf(3_000);
        long bound = 3 * DEFAULT_MAX_ERROR_CHARACTERS + EXPECTATIONS * 3L * (body.length() + schema.length());

        HttpResponse debugMismatch = httpState.debugMismatch(request().withMethod("PUT")
            .withBody("{\"path\":\"/p\",\"body\":{\"type\":\"JSON\",\"json\":" + body + "}}"));
        assertThat(debugMismatch.getStatusCode(), is(200));
        assertWithinOneLimit(debugMismatch.getBodyAsString(), bound);
        assertThat(debugMismatch.getBodyAsString(), containsString("\"closestBranch\""));

        HttpRequest received = request().withMethod("GET").withPath("/p").withBody(json(body));
        long arrival = httpState.getRequestMatchers().lastModifiedEpochMillis() + 1;
        httpState.log(new LogEntry().setType(RECEIVED_REQUEST).setLogLevel(Level.INFO).setCorrelationId("anyof").setEpochTime(arrival).setHttpRequest(received));
        httpState.log(new LogEntry().setType(NO_MATCH_RESPONSE).setLogLevel(Level.INFO).setCorrelationId("anyof").setEpochTime(arrival)
            .setHttpRequest(received).setHttpResponse(response().withStatusCode(404))
            .setMessageFormat("no expectation for:{}returning response:{}").setArguments(received, response().withStatusCode(404)));

        HttpResponse explain = awaitStatus(() -> httpState.explain(request("/mockserver/explain").withMethod("PUT").withQueryStringParameter("correlationId", "anyof")));
        assertThat(explain.getBodyAsString(), explain.getStatusCode(), is(200));
        assertWithinOneLimit(explain.getBodyAsString(), bound);

        HttpResponse explainUnmatched = httpState.explainUnmatched(request().withMethod("PUT").withBody("{\"limit\":10}"));
        assertThat(explainUnmatched.getStatusCode(), is(200));
        assertThat(explainUnmatched.getBodyAsString(), containsString("\"closestBranch\""));
        assertWithinOneLimit(explainUnmatched.getBodyAsString(), bound);
    }

    private static void assertWithinOneLimit(String report, long bound) {
        assertThat(report, containsString("expected one of "));
        assertThat(report, containsString("errors not shown, raise maxJsonSchemaErrorCharacters"));
        assertThat((long) report.length(), lessThan(bound));
    }

    /** The log is written asynchronously: retry a 404 until the recorded entries are visible, within a deadline. */
    private static HttpResponse awaitStatus(java.util.function.Supplier<HttpResponse> call) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        HttpResponse response = call.get();
        while (response.getStatusCode() == 404 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            response = call.get();
        }
        return response;
    }

    private static String schemaWithAllowedValues(int enumValues) {
        StringBuilder schema = new StringBuilder("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[");
        for (int i = 0; i < enumValues; i++) {
            schema.append(i == 0 ? "" : ",").append("\"e").append(i).append("x".repeat(70)).append('"');
        }
        return schema.append("]}}").toString();
    }

    private static String listOf(int items) {
        StringBuilder payload = new StringBuilder("[");
        for (int i = 0; i < items; i++) {
            payload.append(i == 0 ? "" : ",").append("\"z\"");
        }
        return payload.append(']').toString();
    }
}
