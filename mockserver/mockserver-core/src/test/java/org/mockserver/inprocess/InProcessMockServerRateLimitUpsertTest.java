package org.mockserver.inprocess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.RateLimit;
import org.mockserver.model.RequestDefinition;
import org.mockserver.ratelimit.RateLimitRegistry;
import org.mockserver.serialization.ExpectationSerializer;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.UPDATED_EXPECTATION;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.RateLimit.rateLimit;

/**
 * An upsert by id that changes only an expectation's {@code rateLimit} must replace the stored expectation: the new
 * limit is enforced and retrieve returns it. The limits live in the JVM-wide {@link RateLimitRegistry}, which a reset
 * clears, so this class is registered in the sequential Surefire phase (see mockserver-core/pom.xml).
 */
public class InProcessMockServerRateLimitUpsertTest {

    private static final String ID = "rate-limit-upsert";
    private static final String PATH = "/rate-limit-upsert";

    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger());
    private InProcessMockServer mockServer;

    @Before
    public void start() {
        RateLimitRegistry.getInstance().reset();
        mockServer = new InProcessMockServer(configuration().logLevel(Level.INFO));
    }

    @After
    public void close() {
        if (mockServer != null) {
            mockServer.close();
        }
        RateLimitRegistry.getInstance().reset();
    }

    @Test
    public void shouldApplyUpsertThatChangesOnlyTheRateLimit() {
        mockServer.upsert(expectation(perMinute("upsert-change", 1)));

        mockServer.upsert(expectation(perMinute("upsert-change", 3)));

        assertThat(statusCodes(4), is("200,200,200,429"));
        assertThat(retrievedRateLimit().getLimit(), is(3));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatAddsARateLimit() {
        mockServer.upsert(expectation(null));

        mockServer.upsert(expectation(perMinute("upsert-add", 1)));

        assertThat(statusCodes(2), is("200,429"));
        assertThat(retrievedRateLimit().getLimit(), is(1));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldApplyUpsertThatRemovesTheRateLimit() {
        mockServer.upsert(expectation(perMinute("upsert-remove", 1)));

        mockServer.upsert(expectation(null));

        assertThat(statusCodes(2), is("200,200"));
        assertThat(retrievedRateLimit(), is(nullValue()));
        assertThat(updatedLogEntries(), is(1L));
    }

    @Test
    public void shouldTreatAnIdenticalReUpsertAsANoOp() {
        mockServer.upsert(expectation(perMinute("upsert-identical", 1)));

        mockServer.upsert(expectation(perMinute("upsert-identical", 1)));

        assertThat(updatedLogEntries(), is(0L));
        assertThat(statusCodes(2), is("200,429"));
    }

    private static Expectation expectation(RateLimit rateLimit) {
        return new Expectation(request(PATH))
            .withId(ID)
            .thenRespond(response("within the limit"))
            .withRateLimit(rateLimit);
    }

    private static RateLimit perMinute(String name, int limit) {
        return rateLimit()
            .withName(name)
            .withAlgorithm(RateLimit.Algorithm.FIXED_WINDOW)
            .withLimit(limit)
            .withWindowMillis(60_000L);
    }

    private String statusCodes(int requests) {
        StringBuilder statusCodes = new StringBuilder();
        for (int i = 0; i < requests; i++) {
            HttpResponse response = mockServer.handle(request(PATH));
            statusCodes.append(i == 0 ? "" : ",").append(response.getStatusCode());
        }
        return statusCodes.toString();
    }

    private RateLimit retrievedRateLimit() {
        HttpResponse retrieved = mockServer.getHttpState().retrieve(request("/mockserver/retrieve")
            .withMethod("PUT")
            .withQueryStringParameter("type", "active_expectations"));
        Expectation[] expectations = expectationSerializer.deserializeArray(retrieved.getBodyAsString(), false);
        assertThat(expectations.length, is(1));
        return expectations[0].getRateLimit();
    }

    private long updatedLogEntries() {
        CompletableFuture<List<LogEntry>> entries = new CompletableFuture<>();
        mockServer.getHttpState().getMockServerLog().retrieveMessageLogEntries((RequestDefinition) null, entries::complete);
        try {
            return entries.get(60, SECONDS).stream().filter(entry -> entry.getType() == UPDATED_EXPECTATION).count();
        } catch (Exception e) {
            throw new AssertionError("log retrieval did not complete", e);
        }
    }
}
