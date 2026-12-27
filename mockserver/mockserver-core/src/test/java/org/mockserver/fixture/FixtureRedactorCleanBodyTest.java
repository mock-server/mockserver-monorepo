package org.mockserver.fixture;

import org.junit.Test;
import org.mockserver.matchers.MatchType;
import org.mockserver.model.Body;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.JsonBody;
import org.mockserver.model.MediaType;
import org.mockserver.model.StringBody;

import java.util.Arrays;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpSseResponse.sseResponse;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.SseEvent.sseEvent;

/**
 * Body-field redaction of a text body that holds none of the configured fields: the body is kept exactly as written,
 * while a body whose text holds a configured field in any form still loses its value.
 */
public class FixtureRedactorCleanBodyTest {

    private static final String SECRET = "CLEAN-BODY-TEST-SECRET";

    private final FixtureRedactor redactor = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Arrays.asList("password", "api_key"));

    @Test
    public void aPrettyPrintedJsonStringBodyWithNoConfiguredFieldIsKeptAsWritten() {
        StringBody body = StringBody.exact("{\n  \"user\" : \"alice\",\n  \"items\" : [ 1, 2 ]\n}", MediaType.APPLICATION_JSON);

        assertThat(redactedRequestBody(body), sameInstance(body));
        assertThat(redactedResponseBody(body), sameInstance(body));
    }

    @Test
    public void aJsonBodyMatcherWithNoConfiguredFieldKeepsItsMatchType() {
        JsonBody body = json("{ \"user\" : \"alice\", \"note\" : \"the password field is optional\" }", MatchType.ONLY_MATCHING_FIELDS);

        Body<?> redacted = redactedRequestBody(body);

        assertThat(redacted, sameInstance(body));
        assertThat(((JsonBody) redacted).getMatchType(), is(MatchType.ONLY_MATCHING_FIELDS));
    }

    @Test
    public void anSseStreamWithNoConfiguredFieldIsKeptAsWritten() {
        StringBody body = StringBody.exact("event: delta\r\ndata: { \"delta\" : \"hi\" }\r\n\r\ndata: [DONE]\r\n\r\n");

        assertThat(redactedResponseBody(body), sameInstance(body));
    }

    @Test
    public void sseEventDataWithNoConfiguredFieldIsKeptAsWritten() {
        HttpSseResponse sse = sseResponse().withEvents(Arrays.asList(
            sseEvent().withData("{ \"delta\" : \"hi\" }"),
            sseEvent().withData("{\"api_key\" : \"" + SECRET + "\"}")
        ));

        HttpSseResponse redacted = redactor.redact(new org.mockserver.mock.Expectation[]{
            new org.mockserver.mock.Expectation(request("/stream")).thenRespondWithSse(sse)
        })[0].getHttpSseResponse();

        assertThat(redacted.getEvents().get(0).getData(), is("{ \"delta\" : \"hi\" }"));
        assertThat(redacted.getEvents().get(1).getData(), is("{\"api_key\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\"}"));
    }

    @Test
    public void aJsonDocumentWithAConfiguredFieldIsStillRedacted() {
        Body<?> redacted = redactedRequestBody(json("{ \"user\" : \"bob\", \"password\" : \"" + SECRET + "\" }"));

        assertThat(redacted, instanceOf(StringBody.class));
        assertThat(String.valueOf(redacted.getValue()), is("{\"user\":\"bob\",\"password\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\"}"));
    }

    @Test
    public void aConfiguredFieldOutsideTheFirstDocumentOrInAnyEscapedOrRepeatedFormIsStillRemoved() {
        for (String text : Arrays.asList(
            "{\"user\":\"bob\"} {\"password\":\"" + SECRET + "\"}",
            "{\"user\":\"bob\"}\n{\"password\":\"" + SECRET + "\"}",
            "{\"user\":\"bob\" /* \"password\":\"" + SECRET + "\" */}",
            "{\"pass\\u0077ord\":\"" + SECRET + "\"}",
            "{\"user\":{\"password\":\"" + SECRET + "\"},\"user\":\"bob\"}",
            "data: {\"user\":\"bob\"} {\"password\":\"" + SECRET + "\"}\n\n",
            "data: {\"user\":{\"password\":\"" + SECRET + "\"},\"user\":\"bob\"}\n\n"
        )) {
            for (Body<?> body : Arrays.<Body<?>>asList(StringBody.exact(text), new JsonBody(text))) {
                assertThat(text, bodyText(redactedRequestBody(body)), not(containsString(SECRET)));
                assertThat(text, bodyText(redactedResponseBody(body)), not(containsString(SECRET)));
            }
        }
    }

    private Body<?> redactedRequestBody(Body<?> body) {
        HttpRequest source = request("/api").withMethod("POST").withBody(body);
        return ((HttpRequest) redactor.redactRequestDefinition(source)).getBody();
    }

    private Body<?> redactedResponseBody(Body<?> body) {
        HttpResponse source = response().withBody((org.mockserver.model.BodyWithContentType<?>) body);
        return redactor.redactResponseObject(source).getBody();
    }

    private static String bodyText(Body<?> body) {
        return body == null ? "" : body.toString();
    }
}
