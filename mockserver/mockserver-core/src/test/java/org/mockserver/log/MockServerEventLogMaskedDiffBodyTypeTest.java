package org.mockserver.log;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchType;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.MediaType;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationSequence;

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
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.ParameterBody.params;
import static org.mockserver.verify.VerificationTimes.atLeast;

/**
 * A failed verification's closest-match diff gives the reason the real match failed for, with a configured body field's
 * value never shown.
 */
@RunWith(Parameterized.class)
public class MockServerEventLogMaskedDiffBodyTypeTest {

    private static final String PASSWORD = "VPW12345";
    private static final String RECORDED_BODY = "{\"password\":\"" + PASSWORD + "\",\"age\":\"old\",\"extra\":1}";
    private static final Scheduler scheduler = new Scheduler(configuration(), new MockServerLogger());

    @Parameterized.Parameters(name = "redactSecretsInLog: {0}")
    public static Collection<Object[]> redactSecretsInLog() {
        return Arrays.asList(new Object[]{false}, new Object[]{true});
    }

    private final boolean redactSecretsInLog;
    private MockServerEventLog mockServerEventLog;

    public MockServerEventLogMaskedDiffBodyTypeTest(boolean redactSecretsInLog) {
        this.redactSecretsInLog = redactSecretsInLog;
    }

    @Before
    public void createEventLog() {
        Configuration configuration = configuration().redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields("password");
        mockServerEventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerLogger.class), scheduler, true);
    }

    @After
    public void stopEventLog() {
        mockServerEventLog.stop();
    }

    @AfterClass
    public static void stopScheduler() {
        scheduler.shutdown();
    }

    @Test
    public void shouldGiveTheSchemaReasonForAJsonSchemaBody() {
        record(request("/login").withMethod("POST").withBody(json(RECORDED_BODY)));

        String failure = verify(Verification.verification().withRequest(request("/login").withMethod("POST")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\"},\"age\":{\"type\":\"integer\"}}}"))).withTimes(atLeast(1)));

        assertThat(failure, allOf(
            containsString("json schema match failed"),
            containsString("$.age: expected an integer, found \"old\""),
            containsString("\"password\":{\"type\":\"string\"}"),
            not(containsString("exact string match failed")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldMaskOnlyTheValueKeywordsOfASchemaForAConfiguredField() {
        record(request("/login").withMethod("POST").withBody(json(RECORDED_BODY)));

        String failure = verify(Verification.verification().withRequest(request("/login").withMethod("POST")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\",\"const\":\"" + PASSWORD + "\",\"pattern\":\"^" + PASSWORD + "$\",\"enum\":[\"" + PASSWORD + "\"]},\"age\":{\"type\":\"integer\"}}}"))).withTimes(atLeast(1)));

        assertThat(failure, allOf(
            containsString("json schema match failed"),
            containsString("$.age: expected an integer, found \"old\""),
            not(containsString("$.password")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldGiveTheJsonReasonForAJsonBodyThatAllowsExtraFields() {
        record(request("/login").withMethod("POST").withBody(json(RECORDED_BODY)));

        String failure = verify(Verification.verification().withRequest(request("/login").withMethod("POST")
            .withBody(json("{\"password\":\"" + PASSWORD + "\",\"age\":5}", MatchType.ONLY_MATCHING_FIELDS))).withTimes(atLeast(1)));

        assertThat(failure, allOf(
            containsString("json match failed"),
            containsString("age"),
            not(containsString("exact string match failed")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldGiveTheSchemaReasonInASequenceDiff() {
        record(request("/login").withMethod("POST").withBody(json(RECORDED_BODY)));

        String failure = verify(new VerificationSequence().withRequests(request("/login").withMethod("POST")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"password\":{\"type\":\"string\"},\"age\":{\"type\":\"integer\"}}}"))));

        assertThat(failure, allOf(
            containsString("json schema match failed"),
            containsString("$.age: expected an integer, found \"old\""),
            not(containsString("exact string match failed")),
            not(containsString(PASSWORD))
        ));
    }

    @Test
    public void shouldShowTheDifferenceOfAParametersBodyAgainstAForm() {
        record(request("/login").withMethod("POST")
            .withHeader("Content-Type", MediaType.APPLICATION_FORM_URLENCODED.toString())
            .withBody("password=" + PASSWORD + "&name=alice"));

        String failure = verify(Verification.verification().withRequest(request("/login").withMethod("POST")
            .withBody(params(param("password", PASSWORD), param("name", "bob")))).withTimes(atLeast(1)));

        assertThat(failure, allOf(
            containsString("name"),
            not(containsString("could not be checked for credentials")),
            not(containsString("could not be parsed for field redaction")),
            not(containsString(PASSWORD))
        ));
    }

    private void record(HttpRequest request) {
        mockServerEventLog.add(new LogEntry().setHttpRequest(request).setType(RECEIVED_REQUEST));
    }

    private String verify(Verification verification) {
        CompletableFuture<String> result = new CompletableFuture<>();
        mockServerEventLog.verify(verification, result::complete);
        return join(result);
    }

    private String verify(VerificationSequence verificationSequence) {
        CompletableFuture<String> result = new CompletableFuture<>();
        mockServerEventLog.verify(verificationSequence, result::complete);
        return join(result);
    }

    private static String join(CompletableFuture<String> result) {
        try {
            return result.get(10, SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
