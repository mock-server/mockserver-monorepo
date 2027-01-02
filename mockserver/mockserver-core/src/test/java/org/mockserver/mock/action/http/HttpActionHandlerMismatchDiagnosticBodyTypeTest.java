package org.mockserver.mock.action.http;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.ArgumentCaptor;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchType;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.Body;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.MediaType;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.Arrays;
import java.util.Collection;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.ParameterBody.params;

/**
 * With a configured body field, the 404 diagnostic's body lines give the reason the real match failed for and never
 * the field's value.
 */
@RunWith(Parameterized.class)
public class HttpActionHandlerMismatchDiagnosticBodyTypeTest {

    private static final String PASSWORD = "VPW12345";
    private static final String REQUEST_BODY = "{\"password\":\"" + PASSWORD + "\",\"age\":\"old\",\"extra\":1}";

    @Parameterized.Parameters(name = "redactSecretsInLog: {0}")
    public static Collection<Object[]> redactSecretsInLog() {
        return Arrays.asList(new Object[]{false}, new Object[]{true});
    }

    private final boolean redactSecretsInLog;
    private HttpState httpState;

    public HttpActionHandlerMismatchDiagnosticBodyTypeTest(boolean redactSecretsInLog) {
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void shouldGiveTheSchemaReasonForAJsonSchemaBody() {
        String diagnostic = notFoundDiagnostic(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"const\":\"" + PASSWORD + "\"},\"age\":{\"type\":\"integer\"}}}"),
            request().withMethod("POST").withPath("/login").withBody(json(REQUEST_BODY)));

        assertThat(diagnostic, allOf(
            containsString("json schema match failed"),
            containsString("$.age: expected an integer"),
            not(containsString("exact string match failed")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldGiveTheJsonReasonForAJsonBodyThatAllowsExtraFields() {
        String diagnostic = notFoundDiagnostic(json("{\"password\":\"" + PASSWORD + "\",\"age\":5}", MatchType.ONLY_MATCHING_FIELDS),
            request().withMethod("POST").withPath("/login").withBody(json(REQUEST_BODY)));

        assertThat(diagnostic, allOf(
            containsString("json match failed"),
            containsString("wrong value at"),
            not(containsString("exact string match failed")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldShowTheDifferenceOfAParametersBodyAgainstAForm() {
        String diagnostic = notFoundDiagnostic(params(param("password", PASSWORD), param("name", "bob")),
            request().withMethod("POST").withPath("/login")
                .withHeader("Content-Type", MediaType.APPLICATION_FORM_URLENCODED.toString())
                .withBody("password=" + PASSWORD + "&name=alice"));

        assertThat(diagnostic, allOf(
            containsString("multimap"),
            containsString("alice"),
            not(containsString("could not be checked for credentials")),
            not(containsString("could not be parsed for field redaction")),
            not(containsString(PASSWORD))
        ));
    }

    private String notFoundDiagnostic(Body<?> expectedBody, HttpRequest request) {
        Configuration configuration = configuration().logLevel(Level.WARN).attachMismatchDiagnosticToResponse(true)
            .redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields("password");
        MockServerLogger logger = new MockServerLogger(configuration, HttpActionHandlerMismatchDiagnosticBodyTypeTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        httpState.add(new Expectation(request().withMethod("POST").withPath("/login").withBody(expectedBody)).withId("login").thenRespond(response()));
        ResponseWriter writer = mock(ResponseWriter.class);

        new HttpActionHandler(configuration, null, httpState, null, null).processAction(request, writer, null, Set.of("localhost"), false, true);

        ArgumentCaptor<HttpResponse> written = ArgumentCaptor.forClass(HttpResponse.class);
        verify(writer, timeout(10_000)).writeResponse(eq(request), written.capture(), eq(false));
        assertThat(written.getValue().getStatusCode(), is(404));
        return written.getValue().getBodyAsString() + "\n" + written.getValue().getHeaders();
    }
}
