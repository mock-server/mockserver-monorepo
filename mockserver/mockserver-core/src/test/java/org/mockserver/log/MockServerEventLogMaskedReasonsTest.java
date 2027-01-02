package org.mockserver.log;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.verify.Verification;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.verify.VerificationTimes.atLeast;

/**
 * A failed verification's reasons come from the real match, so a schema constraint on a masked field is checked
 * against the real value, never against the placeholder, while the value itself is never shown.
 */
@RunWith(Parameterized.class)
public class MockServerEventLogMaskedReasonsTest {

    private static final Scheduler scheduler = new Scheduler(configuration(), new MockServerLogger());

    @Parameterized.Parameters(name = "redactSecretsInLog: {0}")
    public static Collection<Object[]> redactSecretsInLog() {
        return Arrays.asList(new Object[]{false}, new Object[]{true});
    }

    private final boolean redactSecretsInLog;
    private MockServerEventLog mockServerEventLog;

    public MockServerEventLogMaskedReasonsTest(boolean redactSecretsInLog) {
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @After
    public void stopEventLog() {
        if (mockServerEventLog != null) {
            mockServerEventLog.stop();
        }
    }

    @AfterClass
    public static void stopScheduler() {
        scheduler.shutdown();
    }

    @Test
    public void shouldNotReportATypeProblemOnAMaskedArrayOrObject() {
        eventLog("password,secret");
        record(request("/login").withMethod("POST").withBody(json("{\"user\":{\"password\":[\"S1-first\",\"S2-second\"]},\"secret\":{\"inner\":\"S3-third\"},\"n\":1}")));

        String failure = verify("{\"type\":\"object\",\"properties\":{"
            + "\"user\":{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"array\"}}},"
            + "\"secret\":{\"type\":\"object\"},"
            + "\"n\":{\"type\":\"string\"}}}");

        assertThat(failure, allOf(
            containsString("1 error:"),
            containsString("$.n: expected a string, found 1"),
            not(containsString("$.secret")),
            not(containsString("$.user.password")),
            not(containsString("S1-first")),
            not(containsString("S2-second")),
            not(containsString("S3-third"))
        ));
    }

    @Test
    public void shouldNotReportAFormatOrLengthProblemTheRealValuesDoNotHave() {
        eventLog("password,code");
        String code = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        record(request("/login").withMethod("POST").withBody(json("{\"password\":\"someone@example.com\",\"code\":\"" + code + "\",\"age\":\"old\"}")));

        String failure = verify("{\"type\":\"object\",\"properties\":{"
            + "\"password\":{\"type\":\"string\",\"format\":\"email\"},"
            + "\"code\":{\"type\":\"string\",\"minLength\":20},"
            + "\"age\":{\"type\":\"integer\"}}}");

        assertThat(failure, allOf(
            containsString("1 error:"),
            containsString("$.age: expected an integer, found \"old\""),
            not(containsString("is not a valid email address")),
            not(containsString("must be at least 20 characters")),
            not(containsString("someone@example.com")),
            not(containsString(code))
        ));
    }

    @Test
    public void shouldReportALengthProblemOnACopiedCredentialWithoutItsCount() {
        eventLog("password");
        String password = "Pw12345678";
        record(request("/login").withMethod("POST").withBody(json("{\"password\":\"" + password + "\",\"note\":\"" + password + " copied\"}")));

        String failure = verify("{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\",\"maxLength\":2}}}");

        assertThat(failure, allOf(
            containsString("1 error:"),
            containsString("$.note: differs (value masked)"),
            not(containsString("found 21")),
            not(containsString("found 17")),
            not(containsString(password))
        ));
    }

    private void eventLog(String bodyFields) {
        Configuration configuration = configuration().redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields(bodyFields);
        mockServerEventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler, true);
    }

    private void record(HttpRequest request) {
        mockServerEventLog.add(new LogEntry().setHttpRequest(request).setType(RECEIVED_REQUEST));
    }

    private String verify(String schema) {
        CompletableFuture<String> result = new CompletableFuture<>();
        mockServerEventLog.verify(Verification.verification().withRequest(request("/login").withMethod("POST").withBody(jsonSchema(schema))).withTimes(atLeast(1)), result::complete);
        try {
            return result.get(10, SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
