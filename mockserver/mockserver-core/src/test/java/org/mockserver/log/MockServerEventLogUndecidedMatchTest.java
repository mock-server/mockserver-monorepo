package org.mockserver.log;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.AllOfBody;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.Not;
import org.mockserver.model.RegexBody;
import org.mockserver.model.RequestDefinition;
import org.mockserver.model.ResponseMatchingBody;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationSequence;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXPECTATION_RESPONSE;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.NottableString.not;
import static org.mockserver.verify.Verification.verification;
import static org.mockserver.verify.VerificationTimes.exactly;

/**
 * Retrieval and verification do not count a recorded request whose match could not be decided,
 * because its regex passed the matching timeout, even when the filter is negated.
 */
public class MockServerEventLogUndecidedMatchTest {

    // a plain linear regex over this many characters takes well over a millisecond, and does not match
    private static final String LONG_NON_MATCHING_PATH = "/" + "a".repeat(1 << 24) + "0";
    private static final String LONG_NON_MATCHING_BODY = LONG_NON_MATCHING_PATH.substring(1);
    private static final RequestDefinition NEGATED_FILTER = request().withPath(not("/([a-z]+)"));
    private static final HttpResponse NEGATED_RESPONSE_FILTER = response().withBody(new ResponseMatchingBody(Not.not(AllOfBody.allOf(RegexBody.regex("([a-z]+)")))));

    private Scheduler scheduler;
    private MockServerEventLog mockServerEventLog;

    @After
    public void stop() {
        if (mockServerEventLog != null) {
            mockServerEventLog.stop();
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    @Test
    public void shouldNotRetrieveOrCountANegatedMatchThatPassesTheTimeout() throws Exception {
        eventLogWithRegexTimeout(1L);

        assertThat("a negated filter that passes the timeout retrieves nothing", retrieveRequests(NEGATED_FILTER), is(empty()));
        assertThat("verification does not count it", verify(verification().withRequest(NEGATED_FILTER).withTimes(exactly(0))), is(""));
    }

    @Test
    public void shouldRetrieveANegatedMatchWithNoTimeout() throws Exception {
        eventLogWithRegexTimeout(0L);

        assertThat("control: with no timeout the negated filter retrieves the request", retrieveRequests(NEGATED_FILTER), hasSize(1));
        assertThat(verify(verification().withRequest(NEGATED_FILTER).withTimes(exactly(1))), is(""));
    }

    @Test
    public void shouldNotCountANegatedResponseMatchThatPassesTheTimeout() throws Exception {
        eventLogWithRegexTimeout(1L);
        mockServerEventLog.add(new LogEntry().setType(EXPECTATION_RESPONSE).setHttpRequest(request("/x")).setHttpResponse(response().withBody(LONG_NON_MATCHING_BODY)));

        assertThat("response verification does not count it", verify(verification().withResponse(NEGATED_RESPONSE_FILTER).withTimes(exactly(0))), is(""));
        assertThat("sequence verification does not count it", verify(new VerificationSequence().withResponses(NEGATED_RESPONSE_FILTER)), is(org.hamcrest.Matchers.not("")));
    }

    @Test
    public void shouldCountANegatedResponseMatchWithNoTimeout() throws Exception {
        eventLogWithRegexTimeout(0L);
        mockServerEventLog.add(new LogEntry().setType(EXPECTATION_RESPONSE).setHttpRequest(request("/x")).setHttpResponse(response().withBody(LONG_NON_MATCHING_BODY)));

        assertThat("control: with no timeout response verification counts it", verify(verification().withResponse(NEGATED_RESPONSE_FILTER).withTimes(exactly(1))), is(""));
        assertThat("control: with no timeout sequence verification counts it", verify(new VerificationSequence().withResponses(NEGATED_RESPONSE_FILTER)), is(""));
    }

    private void eventLogWithRegexTimeout(long regexMatchingTimeoutMillis) {
        Configuration configuration = configuration().regexMatchingTimeoutMillis(regexMatchingTimeoutMillis);
        scheduler = new Scheduler(configuration, new MockServerLogger());
        mockServerEventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, MockServerEventLogUndecidedMatchTest.class), scheduler, false);
        mockServerEventLog.add(new LogEntry().setType(RECEIVED_REQUEST).setHttpRequest(request(LONG_NON_MATCHING_PATH)));
    }

    private List<RequestDefinition> retrieveRequests(RequestDefinition requestDefinition) throws Exception {
        CompletableFuture<List<RequestDefinition>> result = new CompletableFuture<>();
        mockServerEventLog.retrieveRequests(requestDefinition, result::complete);
        return result.get(60, SECONDS);
    }

    private String verify(Verification verification) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        mockServerEventLog.verify(verification, result::complete);
        return result.get(60, SECONDS);
    }

    private String verify(VerificationSequence verificationSequence) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        mockServerEventLog.verify(verificationSequence, result::complete);
        return result.get(60, SECONDS);
    }
}
