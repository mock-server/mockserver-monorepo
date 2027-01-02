package org.mockserver.mock.action.http;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.slf4j.event.Level;

import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;

/**
 * With {@code attachMismatchDiagnosticToResponse} on, the 404's JSON diagnostic gives the closest expectation's
 * schema problems as {@code schemaProblems}, beside its {@code differences}.
 */
public class HttpActionHandlerMismatchDiagnosticSchemaProblemsTest {

    private HttpState httpState;

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private JsonNode notFoundDiagnostic(Configuration configuration, HttpRequest request) throws Exception {
        return notFoundDiagnostic(configuration, request, new Expectation(request().withMethod("POST").withPath("/orders")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}"))).withId("orders").thenRespond(response()));
    }

    private JsonNode notFoundDiagnostic(Configuration configuration, HttpRequest request, Expectation expectation) throws Exception {
        MockServerLogger logger = new MockServerLogger(configuration, HttpActionHandlerMismatchDiagnosticSchemaProblemsTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        httpState.add(expectation);
        ResponseWriter writer = mock(ResponseWriter.class);

        new HttpActionHandler(configuration, null, httpState, null, null).processAction(request, writer, null, Set.of("localhost"), false, true);

        ArgumentCaptor<HttpResponse> written = ArgumentCaptor.forClass(HttpResponse.class);
        verify(writer, timeout(10_000)).writeResponse(eq(request), written.capture(), eq(false));
        assertThat(written.getValue().getStatusCode(), is(404));
        String body = written.getValue().getBodyAsString();
        return body == null || body.isEmpty() ? null : ObjectMapperFactory.createObjectMapper().readTree(body);
    }

    @Test
    public void showsNoCredentialOfTheRequestOrTheExpectationWhateverItsLength() throws Exception {
        String longToken = "Bearer sent-SECRETMARKER-" + "x".repeat(1_100);
        Expectation expectation = new Expectation(request().withMethod("GET").withPath("/account")
            .withHeader("Authorization", "Bearer expected-SECRETMARKER-1")
            .withHeader("X-Api-Key", "abc")).withId("account").thenRespond(response());

        JsonNode diagnostic = notFoundDiagnostic(configuration().logLevel(Level.WARN).attachMismatchDiagnosticToResponse(true),
            request().withMethod("GET").withPath("/account").withHeader("Authorization", longToken).withHeader("X-Api-Key", "xyz"), expectation);

        assertThat(diagnostic.toString(), diagnostic.path("differences").has("headers"), is(true));
        assertThat(diagnostic.toString(), not(containsString("SECRETMARKER")));
        assertThat(diagnostic.toString(), not(containsString("abc")));
        assertThat(diagnostic.toString(), not(containsString("xyz")));
    }

    @Test
    public void givesTheClosestExpectationsSchemaProblems() throws Exception {
        JsonNode diagnostic = notFoundDiagnostic(configuration().logLevel(Level.WARN).attachMismatchDiagnosticToResponse(true),
            request().withMethod("POST").withPath("/orders").withBody(json("{\"id\":\"abc\"}")));

        JsonNode problem = diagnostic.path("schemaProblems").path("body").get(0);
        assertThat(diagnostic.toString(), problem.path("kind").asText(), is("TYPE"));
        assertThat(problem.path("location").asText(), is("$.id"));
        assertThat(problem.path("found").asText(), is("\"abc\""));
        assertThat(diagnostic.path("differences").has("body"), is(true));
    }

    @Test
    public void addsNoSchemaProblemsWhenTheClosestDiffersOnlyOnItsPath() throws Exception {
        JsonNode diagnostic = notFoundDiagnostic(configuration().logLevel(Level.WARN).attachMismatchDiagnosticToResponse(true),
            request().withMethod("POST").withPath("/other").withBody(json("{\"id\":1}")));

        assertThat(diagnostic.toString(), diagnostic.path("differences").has("path"), is(true));
        assertThat(diagnostic.toString(), diagnostic.has("schemaProblems"), is(false));
    }
}
