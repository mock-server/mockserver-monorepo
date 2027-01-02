package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A check that throws a plain {@link IllegalArgumentException} on a control-plane request still answers in the house
 * format, with a kind, as JSON when {@code Accept} asks for it.
 */
public class HttpStatePlainClientErrorTest {

    private final Configuration configuration = configuration();
    private final Scheduler scheduler = new Scheduler(configuration, new MockServerLogger(), true);
    private final HttpState httpState = new HttpState(configuration, new MockServerLogger(), scheduler);

    @After
    public void stop() {
        httpState.stop();
        scheduler.shutdown();
    }

    @Test
    public void shouldAnswerAPlainCheckInTheHouseFormatAsJsonWhenAsked() {
        HttpRequest retrieve = request("/mockserver/retrieve").withMethod("PUT")
            .withQueryStringParameter("type", "EVERYTHING")
            .withHeader("accept", "application/json");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> httpState.handle(retrieve, noWriter(), false));

        assertThat(refused, instanceOf(MockServerErrorException.class));
        MockServerErrorException error = (MockServerErrorException) refused;
        assertThat(error.getError().getKind(), is(ErrorKind.INVALID_REQUEST));
        assertThat(error.getError().getMessage(), is("invalid \"type\" parameter: ?type: expected one of logs, requests, request_responses, recorded_expectations, active_expectations, metrics, found EVERYTHING"));
        HttpResponse response = error.getError().toResponse(retrieve, ErrorForm.TEXT);
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getFirstHeader("content-type"), containsString("application/json"));
    }

    private static ResponseWriter noWriter() {
        return new ResponseWriter(configuration(), new MockServerLogger()) {
            @Override
            public void sendResponse(HttpRequest request, HttpResponse response) {
            }
        };
    }
}
