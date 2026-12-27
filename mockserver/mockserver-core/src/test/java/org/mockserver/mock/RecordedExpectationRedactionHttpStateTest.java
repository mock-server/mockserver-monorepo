package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.Body;
import org.mockserver.model.Format;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.RetrieveType;
import org.mockserver.model.StringBody;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.RequestDefinitionSerializer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.core.Is.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.FORWARDED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;

/**
 * Behavioural tests for the opt-in {@code redactSecretsInRecordedExpectations}
 * configuration flag wired into the RECORDED_EXPECTATIONS retrieve path. Proves
 * that proxied {@code Authorization} / {@code Cookie} / {@code x-api-key} /
 * bearer-token values are masked before recorded expectations are returned (and
 * therefore before they are generated as client code or persisted to JSON).
 * <p>
 * Uses a per-instance {@link Configuration} so it never mutates global
 * {@code ConfigurationProperties} state (and therefore needs no two-phase
 * Surefire registration).
 *
 * @author jamesdbloom
 */
public class RecordedExpectationRedactionHttpStateTest {

    private final List<HttpState> httpStates = new ArrayList<>();

    private final RequestDefinitionSerializer requestDefinitionSerializer = new RequestDefinitionSerializer(new MockServerLogger());
    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger());

    private static final String BEARER_TOKEN = "Bearer eyJhbGciOiJIUzI1Ni1234567890SECRET";
    private static final String API_KEY = "sk-secret-api-key-value-123";
    private static final String COOKIE = "session=super-secret-session-id";

    private static class FakeResponseWriter extends ResponseWriter {
        public HttpResponse response;

        protected FakeResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }

    @After
    public void stopHttpStates() {
        httpStates.forEach(HttpState::stop);
    }

    private HttpState newHttpState(Configuration configuration) {
        Scheduler scheduler = mock(Scheduler.class);
        HttpState httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler);
        httpStates.add(httpState);
        return httpState;
    }

    private void recordCallWithSecrets(HttpState httpState) {
        HttpRequest recordedRequest = request("/secure")
            .withMethod("GET")
            .withHeader("Authorization", BEARER_TOKEN)
            .withHeader("x-api-key", API_KEY)
            .withHeader("Cookie", COOKIE);
        httpState.log(
            new LogEntry()
                .setType(FORWARDED_REQUEST)
                .setHttpRequest(recordedRequest)
                .setHttpResponse(response("ok"))
                .setExpectation(new Expectation(recordedRequest, Times.once(), TimeToLive.unlimited(), 0).withId("key_one").thenRespond(response("ok")))
        );
    }

    private HttpResponse retrieveRecorded(HttpState httpState) {
        FakeResponseWriter responseWriter = new FakeResponseWriter();
        HttpRequest retrieveRequest = request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", RetrieveType.RECORDED_EXPECTATIONS.name())
            .withBody(requestDefinitionSerializer.serialize(request()));
        boolean handle = httpState.handle(retrieveRequest, responseWriter, false);
        assertThat(handle, is(true));
        assertThat(responseWriter.response.getStatusCode(), is(200));
        return responseWriter.response;
    }

    @Test
    public void shouldReturnRecordedSecretsVerbatimWhenFlagOff() {
        // given - default flag is OFF
        Configuration configuration = configuration();
        assertThat(configuration.redactSecretsInRecordedExpectations(), is(false));
        HttpState httpState = newHttpState(configuration);
        recordCallWithSecrets(httpState);

        // when
        HttpResponse response = retrieveRecorded(httpState);

        // then - secrets are returned unchanged
        String body = response.getBodyAsString();
        assertThat(body, containsString(BEARER_TOKEN));
        assertThat(body, containsString(API_KEY));
        assertThat(body, containsString(COOKIE));
        assertThat(body, not(containsString(FixtureRedactor.REDACTED_PLACEHOLDER)));
    }

    @Test
    public void shouldRedactRecordedSecretsWhenFlagOn() {
        // given - flag explicitly ON via the instance Configuration
        Configuration configuration = configuration().redactSecretsInRecordedExpectations(true);
        assertThat(configuration.redactSecretsInRecordedExpectations(), is(true));
        HttpState httpState = newHttpState(configuration);
        recordCallWithSecrets(httpState);

        // when
        HttpResponse response = retrieveRecorded(httpState);

        // then - every sensitive value is masked, structure preserved
        String body = response.getBodyAsString();
        assertThat(body, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(body, not(containsString(BEARER_TOKEN)));
        assertThat(body, not(containsString(API_KEY)));
        assertThat(body, not(containsString(COOKIE)));
        // still a single recorded expectation for the same path
        Expectation[] redacted = expectationSerializer.deserializeArray(body, true);
        assertThat(redacted.length, is(1));
        assertThat(body, containsString("/secure"));
        // replay constraints and id are preserved (not reset to unlimited / dropped)
        assertThat(redacted[0].getTimes().getRemainingTimes(), is(1));
        assertThat(redacted[0].getTimes().isUnlimited(), is(false));
        assertThat(redacted[0].getId(), is("key_one"));
    }

    // ---- body fields named by fixtureBodyRedactFields -----------------------------------------------------------

    private static final String TEXT_BODY_SECRET = "TEXT-BODY-SECRET-VALUE-1";
    private static final String BINARY_BODY_SECRET = "BINARY-BODY-SECRET-VALUE-2";
    private static final String UNTYPED_BINARY_BODY_SECRET = "UNTYPED-BINARY-SECRET-VALUE-3";
    private static final String RESPONSE_TEXT_BODY_SECRET = "RESPONSE-TEXT-SECRET-VALUE-4";
    private static final List<String> BODY_SECRETS = Arrays.asList(TEXT_BODY_SECRET, BINARY_BODY_SECRET, UNTYPED_BINARY_BODY_SECRET, RESPONSE_TEXT_BODY_SECRET);

    /**
     * Every format whose recorded expectations go through the redaction step (LOG_ENTRIES and CURL do not).
     */
    private static final List<Format> EXPECTATION_FORMATS = Arrays.asList(
        Format.JSON, Format.JAVA, Format.JAVASCRIPT, Format.PYTHON, Format.GO, Format.CSHARP, Format.RUBY, Format.RUST,
        Format.PHP, Format.OPENAPI, Format.POSTMAN, Format.BRUNO, Format.HAR
    );

    /**
     * Bytes that are not valid UTF-8 around a JSON document naming {@code password}.
     */
    private static byte[] binaryJsonWithSecret(String secret) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(("{\"password\":\"" + secret + "\",\"data\":\"").getBytes(StandardCharsets.UTF_8));
        bytes.write(0xFF);
        bytes.write(0xFE);
        bytes.writeBytes("\"}".getBytes(StandardCharsets.UTF_8));
        return bytes.toByteArray();
    }

    private void recordCallWithBodySecrets(HttpState httpState) {
        HttpRequest textRequest = request("/text-body")
            .withMethod("POST")
            .withBody(json("{\"user\":\"bob\",\"password\":\"" + TEXT_BODY_SECRET + "\"}"));
        HttpResponse binaryResponse = response()
            .withStatusCode(200)
            .withBody(new BinaryBody(binaryJsonWithSecret(BINARY_BODY_SECRET), MediaType.APPLICATION_OCTET_STREAM));
        HttpRequest untypedBinaryRequest = request("/binary-body")
            .withMethod("POST")
            .withBody(new BinaryBody(binaryJsonWithSecret(UNTYPED_BINARY_BODY_SECRET)));
        logForwarded(httpState, textRequest, binaryResponse, "key_text");
        HttpResponse textResponse = response()
            .withStatusCode(200)
            .withBody(json("{\"ok\":true,\"password\":\"" + RESPONSE_TEXT_BODY_SECRET + "\"}"));
        logForwarded(httpState, untypedBinaryRequest, textResponse, "key_binary");
    }

    private void logForwarded(HttpState httpState, HttpRequest recordedRequest, HttpResponse recordedResponse, String id) {
        httpState.log(
            new LogEntry()
                .setType(FORWARDED_REQUEST)
                .setHttpRequest(recordedRequest)
                .setHttpResponse(recordedResponse)
                .setExpectation(new Expectation(recordedRequest, Times.once(), TimeToLive.unlimited(), 0).withId(id).thenRespond(recordedResponse))
        );
    }

    /**
     * The retrieved output as text; a zip is read entry by entry.
     */
    private static String retrieveRecorded(HttpState httpState, Format format) throws IOException {
        HttpResponse response = httpState.retrieve(request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", RetrieveType.RECORDED_EXPECTATIONS.name())
            .withQueryStringParameter("format", format.name()));
        assertThat(format + " status", response.getStatusCode(), is(200));
        if (format != Format.BRUNO) {
            return response.getBodyAsString();
        }
        StringBuilder entries = new StringBuilder();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(response.getBody().getRawBytes()))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.append(new String(zip.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
            }
        }
        return entries.toString();
    }

    /**
     * True if {@code output} holds {@code secret} as text or inside base64 at any of the three byte alignments.
     */
    private static boolean holds(String output, String secret) {
        if (output.contains(secret)) {
            return true;
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        for (int offset = 0; offset < 3; offset++) {
            int length = (bytes.length - offset) / 3 * 3;
            if (output.contains(Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, offset, offset + length)))) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void shouldRedactConfiguredBodyFieldsInTextAndBinaryBodiesInEveryFormat() throws IOException {
        // given - the body field is set on the instance Configuration only
        HttpState httpState = newHttpState(configuration().redactSecretsInRecordedExpectations(true).fixtureBodyRedactFields(" password , ,"));
        recordCallWithBodySecrets(httpState);

        for (Format format : EXPECTATION_FORMATS) {
            // when
            String output = retrieveRecorded(httpState, format);

            // then
            for (String secret : BODY_SECRETS) {
                assertThat(format + " leaked " + secret + ":\n" + output, holds(output, secret), is(false));
            }
        }
    }

    @Test
    public void shouldReplaceOnlyTheConfiguredFieldsAndKeepABinaryBodyBinary() {
        HttpState httpState = newHttpState(configuration().redactSecretsInRecordedExpectations(true).fixtureBodyRedactFields("password"));
        recordCallWithBodySecrets(httpState);

        Expectation[] expectations = expectationSerializer.deserializeArray(retrieveRecorded(httpState).getBodyAsString(), true);

        assertThat(expectations.length, is(2));
        Expectation text = "/text-body".equals(((HttpRequest) expectations[0].getHttpRequest()).getPath().getValue()) ? expectations[0] : expectations[1];
        Expectation untyped = text == expectations[0] ? expectations[1] : expectations[0];
        assertThat(((HttpRequest) text.getHttpRequest()).getBodyAsString(), is("{\"user\":\"bob\",\"password\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\"}"));
        Body<?> binary = text.getHttpResponse().getBody();
        assertThat(binary, instanceOf(BinaryBody.class));
        assertThat(new String(binary.getRawBytes(), StandardCharsets.UTF_8), containsString("\"password\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\""));
        assertThat(new String(((HttpRequest) untyped.getHttpRequest()).getBody().getRawBytes(), StandardCharsets.UTF_8),
            containsString("\"password\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\""));
        assertThat(text.getId(), is("key_text"));
        assertThat(text.getTimes().getRemainingTimes(), is(1));
    }

    @Test
    public void shouldKeepBodiesWhenNoBodyFieldsAreConfigured() throws IOException {
        // given - the flag is on but fixtureBodyRedactFields is empty, its default
        HttpState httpState = newHttpState(configuration().redactSecretsInRecordedExpectations(true).fixtureBodyRedactFields(""));
        recordCallWithBodySecrets(httpState);

        for (Format format : EXPECTATION_FORMATS) {
            String output = retrieveRecorded(httpState, format);

            // then - every body secret is still there, which also shows each format writes the bodies checked above
            for (String secret : BODY_SECRETS) {
                if (format == Format.OPENAPI && !secret.equals(RESPONSE_TEXT_BODY_SECRET)) {
                    // an OpenAPI export writes response examples only, and none for a binary body
                    continue;
                }
                assertThat(format + " dropped " + secret + ":\n" + output, holds(output, secret), is(true));
            }
        }
    }

    @Test
    public void shouldKeepBodiesWhenTheFlagIsOffEvenWithBodyFieldsConfigured() throws IOException {
        HttpState httpState = newHttpState(configuration().fixtureBodyRedactFields("password"));
        recordCallWithBodySecrets(httpState);

        String output = retrieveRecorded(httpState, Format.JSON);

        for (String secret : BODY_SECRETS) {
            assertThat("dropped " + secret + ":\n" + output, holds(output, secret), is(true));
        }
    }

    @Test
    public void shouldKeepBodiesWithoutAConfiguredFieldExactlyAsRecorded() throws IOException {
        // pretty-printed JSON matched by its fields, pretty-printed JSON text, a JSON stream and bytes that are not UTF-8
        HttpRequest jsonRequest = request("/clean-json")
            .withMethod("POST")
            .withBody(json("{\n  \"user\" : \"alice\",\n  \"note\" : \"password\"\n}"));
        HttpResponse textResponse = response().withStatusCode(200).withBody(StringBody.exact("[ { \"id\" : 1 } ]", MediaType.APPLICATION_JSON));
        HttpRequest sseRequest = request("/clean-sse").withMethod("POST").withBody("data: { \"delta\" : \"hi\" }\n\ndata: [DONE]\n\n");
        byte[] cleanBytes = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xFF, 0x00};
        HttpResponse binaryResponse = response().withStatusCode(200).withBody(new BinaryBody(cleanBytes, MediaType.parse("image/png")));
        List<String> outputs = new ArrayList<>();
        for (String bodyFields : Arrays.asList("", "password")) {
            HttpState httpState = newHttpState(configuration().redactSecretsInRecordedExpectations(true).fixtureBodyRedactFields(bodyFields));
            logForwarded(httpState, jsonRequest, textResponse, "key_json");
            logForwarded(httpState, sseRequest, binaryResponse, "key_sse");
            outputs.add(retrieveRecorded(httpState, Format.JSON));
        }

        // then - configuring a body field that none of the bodies has changes nothing
        assertThat(outputs.get(1), is(outputs.get(0)));
        Expectation[] expectations = expectationSerializer.deserializeArray(outputs.get(1), true);
        for (Expectation expectation : expectations) {
            HttpRequest recorded = (HttpRequest) expectation.getHttpRequest();
            if ("/clean-json".equals(recorded.getPath().getValue())) {
                assertThat(recorded.getBody(), is(jsonRequest.getBody()));
                assertThat(expectation.getHttpResponse().getBody(), is(textResponse.getBody()));
            } else {
                assertThat(recorded.getBodyAsString(), is(sseRequest.getBodyAsString()));
                assertThat(expectation.getHttpResponse().getBody().getRawBytes(), is(cleanBytes));
            }
        }
    }
}
