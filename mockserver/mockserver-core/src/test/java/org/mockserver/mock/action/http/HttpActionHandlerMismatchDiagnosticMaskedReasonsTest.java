package org.mockserver.mock.action.http;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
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

/**
 * The opt-in 404 diagnostic takes its reasons and structured {@code schemaProblems} from the real match, so a schema
 * constraint on a masked field is checked against the real value, never against the placeholder.
 */
@RunWith(Parameterized.class)
public class HttpActionHandlerMismatchDiagnosticMaskedReasonsTest {

    @Parameterized.Parameters(name = "redactSecretsInLog: {0}")
    public static Collection<Object[]> redactSecretsInLog() {
        return Arrays.asList(new Object[]{false}, new Object[]{true});
    }

    private final boolean redactSecretsInLog;
    private HttpState httpState;

    public HttpActionHandlerMismatchDiagnosticMaskedReasonsTest(boolean redactSecretsInLog) {
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void shouldGiveOnlyTheRealProblemsInDifferencesAndSchemaProblems() throws Exception {
        String code = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        JsonNode diagnostic = notFoundDiagnostic("password,code",
            "{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"format\":\"email\"},\"code\":{\"type\":\"string\",\"minLength\":20},\"age\":{\"type\":\"integer\"}}}",
            request().withMethod("POST").withPath("/login").withBody(json("{\"password\":\"someone@example.com\",\"code\":\"" + code + "\",\"age\":\"old\"}")));

        JsonNode problems = diagnostic.path("schemaProblems").path("body");
        assertThat(diagnostic.toString(), problems.size(), is(1));
        assertThat(problems.get(0).path("kind").asText(), is("TYPE"));
        assertThat(problems.get(0).path("pointer").asText(), is("/age"));
        assertThat(diagnostic.toString(), allOf(
            not(containsString("LENGTH")),
            not(containsString("/code")),
            not(containsString("is not a valid email address")),
            not(containsString("someone@example.com")),
            not(containsString(code))
        ));
    }

    @Test
    public void shouldNotReportATypeProblemOnAMaskedArrayOrObject() throws Exception {
        JsonNode diagnostic = notFoundDiagnostic("password,secret",
            "{\"type\":\"object\",\"properties\":{\"user\":{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"array\"}}},\"secret\":{\"type\":\"object\"},\"n\":{\"type\":\"string\"}}}",
            request().withMethod("POST").withPath("/login").withBody(json("{\"user\":{\"password\":[\"S1-first\",\"S2-second\"]},\"secret\":{\"inner\":\"S3-third\"},\"n\":1}")));

        JsonNode problems = diagnostic.path("schemaProblems").path("body");
        assertThat(diagnostic.toString(), problems.size(), is(1));
        assertThat(problems.get(0).path("pointer").asText(), is("/n"));
        assertThat(diagnostic.toString(), allOf(
            not(containsString("$.secret")),
            not(containsString("$.user.password")),
            not(containsString("S1-first")),
            not(containsString("S3-third"))
        ));
    }

    @Test
    public void shouldMaskTheCountOfALengthProblemOnACopiedCredential() throws Exception {
        String password = "Pw12345678";
        JsonNode diagnostic = notFoundDiagnostic("password",
            "{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\",\"maxLength\":2}}}",
            request().withMethod("POST").withPath("/login").withBody(json("{\"password\":\"" + password + "\",\"note\":\"" + password + " copied\"}")));

        JsonNode problems = diagnostic.path("schemaProblems").path("body");
        assertThat(diagnostic.toString(), problems.size(), is(1));
        assertThat(problems.get(0).path("kind").asText(), is("LENGTH"));
        assertThat(problems.get(0).path("pointer").asText(), is("/note"));
        assertThat(problems.get(0).path("message").asText(), is("differs (value masked)"));
        assertThat(diagnostic.toString(), allOf(
            not(containsString("found 21")),
            not(containsString("found 17")),
            not(containsString(password))
        ));
    }

    private JsonNode notFoundDiagnostic(String bodyFields, String schema, HttpRequest request) throws Exception {
        Configuration configuration = configuration().logLevel(Level.WARN).attachMismatchDiagnosticToResponse(true)
            .redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields(bodyFields);
        MockServerLogger logger = new MockServerLogger(configuration, HttpActionHandlerMismatchDiagnosticMaskedReasonsTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        httpState.add(new Expectation(request().withMethod("POST").withPath("/login").withBody(jsonSchema(schema))).withId("login").thenRespond(response()));
        ResponseWriter writer = mock(ResponseWriter.class);

        new HttpActionHandler(configuration, null, httpState, null, null).processAction(request, writer, null, Set.of("localhost"), false, true);

        ArgumentCaptor<HttpResponse> written = ArgumentCaptor.forClass(HttpResponse.class);
        verify(writer, timeout(10_000)).writeResponse(eq(request), written.capture(), eq(false));
        assertThat(written.getValue().getStatusCode(), is(404));
        return ObjectMapperFactory.createObjectMapper().readTree(written.getValue().getBodyAsString());
    }
}
