package org.mockserver.log.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.RequestDefinition;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.time.GlobalFixedTime;
import org.mockserver.verify.Verification;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.FORWARDED_REQUEST;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.verify.Verification.verification;

/**
 * Behavioural tests for the opt-in {@code mockserver.redactSecretsInLog} flag.
 * <p>
 * Two surfaces are covered: (1) the {@link LogEntry#getHttpUpdatedRequests()} /
 * {@link LogEntry#getHttpUpdatedResponse()} display copies used by the dashboard event view and the
 * {@code retrieveLogMessages} ({@code LOG_ENTRIES}) serialization; and (2) the redaction-aware
 * {@link LogEntry#getRedactedHttpRequests()} / {@link LogEntry#getRedactedHttpResponse()} getters
 * that feed the {@code retrieveRecordedRequests} / {@code retrieveRecordedRequestsAndResponses}
 * retrieval and export paths through {@link MockServerEventLog}. Proves sensitive
 * {@code Authorization} / {@code Cookie} / {@code x-api-key} header values are masked when the flag is
 * on, are byte-for-byte unchanged when it is off (the default), and that request matching and
 * verification read the original (un-redacted) content so enabling the flag never changes a
 * verification pass/fail decision.
 * <p>
 * Mutates global {@code ConfigurationProperties} state, so registered in BOTH Surefire phases.
 *
 * @author jamesdbloom
 */
public class LogEntryRedactionTest {

    @ClassRule
    public static final GlobalFixedTime fixedTime = new GlobalFixedTime();

    private boolean originalValue;
    private final List<HttpState> httpStates = new ArrayList<>();

    @Before
    public void setUp() {
        originalValue = ConfigurationProperties.redactSecretsInLog();
        ConfigurationProperties.redactSecretsInLog(false);
    }

    @After
    public void tearDown() {
        // restore through the setter: System.clearProperty leaves ConfigurationProperties' cached value in
        // place, which kept redaction on for every later test in the same JVM
        ConfigurationProperties.redactSecretsInLog(originalValue);
        httpStates.forEach(HttpState::stop);
    }

    @Test
    public void shouldMaskSensitiveRequestHeaderWhenFlagOn() {
        // given
        ConfigurationProperties.redactSecretsInLog(true);
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpRequest(request()
                .withHeader("Authorization", "Bearer super-secret-token")
                .withHeader("Accept", "application/json"));

        // when
        RequestDefinition displayed = logEntry.getHttpUpdatedRequests()[0];

        // then - secret masked, non-sensitive header untouched
        String json = displayed.toString();
        assertThat(json, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(json, not(containsString("super-secret-token")));
        assertThat(json, containsString("application/json"));

        // and - the live (matching/verification) view is NOT mutated
        assertThat(logEntry.getHttpRequest().toString(), containsString("super-secret-token"));
    }

    @Test
    public void shouldMaskSensitiveResponseHeaderWhenFlagOn() {
        // given
        ConfigurationProperties.redactSecretsInLog(true);
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpResponse(response()
                .withHeader("Set-Cookie", "session=secret-session-value")
                .withBody("ok"));

        // when
        HttpResponse displayed = logEntry.getHttpUpdatedResponse();

        // then
        String json = displayed.toString();
        assertThat(json, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(json, not(containsString("secret-session-value")));

        // and - the live response is NOT mutated
        assertThat(logEntry.getHttpResponse().toString(), containsString("secret-session-value"));
    }

    @Test
    public void shouldLeaveSensitiveRequestHeaderUnchangedWhenFlagOff() {
        // given - flag off (default, set in setUp)
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpRequest(request().withHeader("Authorization", "Bearer super-secret-token"));

        // when
        RequestDefinition displayed = logEntry.getHttpUpdatedRequests()[0];

        // then - unchanged
        assertThat(displayed.toString(), containsString("super-secret-token"));
        assertThat(displayed.toString(), not(containsString(FixtureRedactor.REDACTED_PLACEHOLDER)));
    }

    @Test
    public void shouldRedactSensitiveHeaderInSerializedLogEntryWhenFlagOn() throws Exception {
        // given - proves the retrieve-logs / dashboard serialization path is redacted
        ConfigurationProperties.redactSecretsInLog(true);
        ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpRequest(request().withHeader("api-key", "sk-secret-api-key-value"));

        // when
        String serialised = objectMapper.writeValueAsString(logEntry);

        // then
        assertThat(serialised, not(containsString("sk-secret-api-key-value")));
        assertThat(serialised, containsString("REDACTED"));
    }

    @Test
    public void shouldRedactRetrieveRecordedRequestsWhenFlagOn() {
        // given - proves the retrieveRecordedRequests path (export formats) is redacted end-to-end
        ConfigurationProperties.redactSecretsInLog(true);
        MockServerEventLog eventLog = newEventLog();
        eventLog.add(new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpRequest(request("/some/path")
                .withHeader("Authorization", "Bearer super-secret-token")));

        // when
        List<RequestDefinition> requests = retrieveRequests(eventLog, request("/some/path"));

        // then
        assertThat(requests, hasSize(1));
        String json = requests.get(0).toString();
        assertThat(json, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(json, not(containsString("super-secret-token")));
    }

    @Test
    public void shouldRedactSensitiveFieldInNonUtf8BodyWithoutContentTypeWhenFlagOn() {
        // given - a Latin-1 JSON body with no Content-Type is kept as binary; redaction must still read it
        // as text, or its base64 form hides the field name and value from the masking
        ConfigurationProperties.redactSecretsInLog(true);
        String originalFields = ConfigurationProperties.fixtureBodyRedactFields();
        ConfigurationProperties.fixtureBodyRedactFields("password");
        try {
            MockServerEventLog eventLog = newEventLog();
            eventLog.add(new LogEntry()
                .setType(RECEIVED_REQUEST)
                .setHttpRequest(request("/login")
                    .withBody(new BodyDecoderEncoder().bytesToBody("{\"user\":\"José\",\"password\":\"hunter2-secret\"}".getBytes(ISO_8859_1), null))));

            // when
            List<RequestDefinition> requests = retrieveRequests(eventLog, request("/login"));

            // then
            assertThat(requests, hasSize(1));
            String retrievedBody = ((HttpRequest) requests.get(0)).getBodyAsText();
            assertThat(retrievedBody, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
            assertThat(retrievedBody, not(containsString("hunter2-secret")));
        } finally {
            ConfigurationProperties.fixtureBodyRedactFields(originalFields);
        }
    }

    @Test
    public void shouldRedactNonUtf8BodyWithoutContentTypeOnEveryLogEntrySurfaceWhenFlagOn() throws Exception {
        // given - such a body is kept as binary, which the log renders as base64: it must be redacted before
        // that rendering, or the secret leaks base64-encoded to the dashboard, the JSON log and log messages
        ConfigurationProperties.redactSecretsInLog(true);
        String originalFields = ConfigurationProperties.fixtureBodyRedactFields();
        ConfigurationProperties.fixtureBodyRedactFields("password");
        try {
            byte[] requestBytes = "{\"user\":\"José\",\"password\":\"hunter2-request\"}".getBytes(ISO_8859_1);
            byte[] responseBytes = "{\"user\":\"José\",\"password\":\"hunter2-response\"}".getBytes(ISO_8859_1);
            HttpRequest httpRequest = request("/login").withBody(new BodyDecoderEncoder().bytesToBody(requestBytes, null));
            HttpResponse httpResponse = response().withBody(new BodyDecoderEncoder().bytesToBody(responseBytes, null));
            LogEntry logEntry = new LogEntry()
                .setType(FORWARDED_REQUEST)
                .setHttpRequest(httpRequest)
                .setHttpResponse(httpResponse)
                .setMessageFormat("returning response:{}for forwarded request:{}")
                .setArguments(httpResponse, httpRequest);

            // when
            java.util.Map<String, String> surfaces = new java.util.LinkedHashMap<>();
            surfaces.put("updated request", logEntry.getHttpUpdatedRequests(null)[0].toString());
            surfaces.put("updated response", logEntry.getHttpUpdatedResponse(null).toString());
            surfaces.put("serialized log entry", ObjectMapperFactory.createObjectMapper().writeValueAsString(logEntry));
            surfaces.put("message", logEntry.getMessage());
            surfaces.put("arguments", java.util.Arrays.toString(logEntry.getArguments(null)));

            // then - every surface is checked so a failure names each one that leaks
            List<String> leaks = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, String> surface : surfaces.entrySet()) {
                leaks.addAll(bodySecretLeaks(surface.getKey(), surface.getValue(), requestBytes, responseBytes));
            }
            assertThat(leaks, is(java.util.Collections.emptyList()));
        } finally {
            ConfigurationProperties.fixtureBodyRedactFields(originalFields);
        }
    }

    @Test
    public void shouldRedactNonUtf8XmlBodyWithoutContentTypeOnEveryLogEntrySurfaceWhenFlagOn() throws Exception {
        assertNoBodySecretOnAnyLogEntrySurface("<login><user>José</user><password>hunter2-xml</password></login>".getBytes(ISO_8859_1));
    }

    @Test
    public void shouldRedactCborMapBodyWithoutContentTypeOnEveryLogEntrySurfaceWhenFlagOn() throws Exception {
        byte[] map = {(byte) 0xa1, 0x68, 'p', 'a', 's', 's', 'w', 'o', 'r', 'd', 0x6b, 'h', 'u', 'n', 't', 'e', 'r', '2', '-', 'x', 'm', 'l'};
        assertNoBodySecretOnAnyLogEntrySurface(map);
    }

    @Test
    public void shouldRedactJsonWithASecretInACommentOnEveryLogEntrySurfaceWhenFlagOn() throws Exception {
        assertNoBodySecretOnAnyLogEntrySurface("{\"user\":\"José\"} // password=hunter2-xml".getBytes(ISO_8859_1));
    }

    private void assertNoBodySecretOnAnyLogEntrySurface(byte[] responseBytes) throws Exception {
        ConfigurationProperties.redactSecretsInLog(true);
        String originalFields = ConfigurationProperties.fixtureBodyRedactFields();
        ConfigurationProperties.fixtureBodyRedactFields("password");
        try {
            HttpRequest httpRequest = request("/login");
            HttpResponse httpResponse = response().withBody(new BodyDecoderEncoder().bytesToBody(responseBytes, null));
            LogEntry logEntry = new LogEntry()
                .setType(FORWARDED_REQUEST)
                .setHttpRequest(httpRequest)
                .setHttpResponse(httpResponse)
                .setMessageFormat("returning response:{}for forwarded request:{}")
                .setArguments(httpResponse, httpRequest);

            java.util.Map<String, String> surfaces = new java.util.LinkedHashMap<>();
            surfaces.put("updated response", logEntry.getHttpUpdatedResponse(null).toString());
            surfaces.put("serialized log entry", ObjectMapperFactory.createObjectMapper().writeValueAsString(logEntry));
            surfaces.put("message", logEntry.getMessage());
            surfaces.put("arguments", java.util.Arrays.toString(logEntry.getArguments(null)));

            List<String> leaks = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, String> surface : surfaces.entrySet()) {
                if (surface.getValue().contains("hunter2-xml") || surface.getValue().contains(java.util.Base64.getEncoder().encodeToString(responseBytes))) {
                    leaks.add(surface.getKey());
                }
            }
            assertThat(leaks, is(java.util.Collections.emptyList()));
        } finally {
            ConfigurationProperties.fixtureBodyRedactFields(originalFields);
        }
    }

    private static List<String> bodySecretLeaks(String surface, String rendered, byte[] requestBytes, byte[] responseBytes) {
        List<String> leaks = new java.util.ArrayList<>();
        if (!rendered.contains(FixtureRedactor.REDACTED_PLACEHOLDER)) {
            leaks.add(surface + ": no redaction placeholder");
        }
        for (String secret : new String[]{"hunter2-request", "hunter2-response",
            java.util.Base64.getEncoder().encodeToString(requestBytes), java.util.Base64.getEncoder().encodeToString(responseBytes)}) {
            if (rendered.contains(secret)) {
                leaks.add(surface + ": contains " + (secret.startsWith("hunter2") ? secret : "base64 of the original body"));
            }
        }
        return leaks;
    }

    @Test
    public void shouldLeaveRetrieveRecordedRequestsUnchangedWhenFlagOff() {
        // given - flag off (default)
        MockServerEventLog eventLog = newEventLog();
        eventLog.add(new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setHttpRequest(request("/some/path")
                .withHeader("Authorization", "Bearer super-secret-token")));

        // when
        List<RequestDefinition> requests = retrieveRequests(eventLog, request("/some/path"));

        // then - byte-for-byte unchanged
        assertThat(requests, hasSize(1));
        String json = requests.get(0).toString();
        assertThat(json, containsString("super-secret-token"));
        assertThat(json, not(containsString(FixtureRedactor.REDACTED_PLACEHOLDER)));
    }

    @Test
    public void shouldNotRedactResponseVerificationDecisionWhenFlagOn() {
        // given - a forwarded request/response carrying a sensitive header value that the
        // verification asserts on. With the flag ON, redaction must NOT leak into the
        // verification match decision: matching reads the original (un-redacted) response,
        // so the verification must still PASS exactly as it would with the flag OFF.
        ConfigurationProperties.redactSecretsInLog(true);
        MockServerEventLog eventLog = newEventLog();
        eventLog.add(new LogEntry()
            .setType(FORWARDED_REQUEST)
            .setHttpRequest(request("/some/path"))
            .setHttpResponse(response()
                .withStatusCode(200)
                .withHeader("Set-Cookie", "session=secret-session-value")));

        // when - verify against the sensitive header value (a redacted clone would read ***REDACTED***)
        String result = verify(eventLog, verification()
            .withResponse(response()
                .withStatusCode(200)
                .withHeader("Set-Cookie", "session=secret-session-value")));

        // then - verification PASSES (empty result) because it matched the raw, un-redacted response
        assertThat(result, is(""));
    }

    @Test
    public void defaultIsOff() {
        assertThat(ConfigurationProperties.redactSecretsInLog(), is(false));
    }

    private String verify(MockServerEventLog eventLog, Verification verification) {
        CompletableFuture<String> result = new CompletableFuture<>();
        eventLog.verify(verification, result::complete);
        try {
            return result.get(60, SECONDS);
        } catch (Exception e) {
            fail(e.getMessage());
            return null;
        }
    }

    private MockServerEventLog newEventLog() {
        Configuration configuration = configuration();
        Scheduler scheduler = mock(Scheduler.class);
        HttpState httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler);
        httpStates.add(httpState);
        return httpState.getMockServerLog();
    }

    private List<RequestDefinition> retrieveRequests(MockServerEventLog eventLog, RequestDefinition httpRequest) {
        CompletableFuture<List<RequestDefinition>> result = new CompletableFuture<>();
        eventLog.retrieveRequests(httpRequest, result::complete);
        try {
            return result.get(60, SECONDS);
        } catch (Exception e) {
            fail(e.getMessage());
            return null;
        }
    }

    // The arguments reach output twice - as the `arguments` field of a serialized log entry, and
    // formatted into `message` - and neither was redacted, so a redacted httpRequest sat beside an
    // unredacted copy of the same headers on the SAME entry. No test asserted on either, which is
    // why it survived; these two are that missing assertion.
    @Test
    public void shouldMaskSensitiveHeaderInLogArgumentsWhenFlagOn() {
        // given
        ConfigurationProperties.redactSecretsInLog(true);
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setMessageFormat("received request:{}")
            .setArguments(request()
                .withHeader("Authorization", "Bearer super-secret-token")
                .withHeader("Accept", "application/json"));

        // when
        Object[] displayed = logEntry.getArguments();

        // then - secret masked in the argument, non-sensitive header untouched
        String rendered = displayed[0].toString();
        assertThat(rendered, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(rendered, not(containsString("super-secret-token")));
        assertThat(rendered, containsString("application/json"));
    }

    @Test
    public void shouldMaskSensitiveHeaderInLogMessageWhenFlagOn() {
        // given
        ConfigurationProperties.redactSecretsInLog(true);
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setMessageFormat("received request:{}")
            .setArguments(request()
                .withHeader("Authorization", "Bearer super-secret-token"));

        // when - the message is formatted from the arguments
        String message = logEntry.getMessage();

        // then
        assertThat(message, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(message, not(containsString("super-secret-token")));
    }

    @Test
    public void shouldLeaveLogArgumentsUnchangedWhenFlagOff() {
        // given
        ConfigurationProperties.redactSecretsInLog(false);
        LogEntry logEntry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setMessageFormat("received request:{}")
            .setArguments(request().withHeader("Authorization", "Bearer super-secret-token"));

        // when
        Object[] displayed = logEntry.getArguments();

        // then - opt-in only, so nothing is masked with the flag off
        assertThat(displayed[0].toString(), containsString("super-secret-token"));
    }
}
