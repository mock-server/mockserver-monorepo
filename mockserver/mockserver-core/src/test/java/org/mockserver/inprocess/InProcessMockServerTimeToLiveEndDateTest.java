package org.mockserver.inprocess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.state.ExpectationEntry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * The server writes an expectation's absolute expiry ({@code timeToLive.endDate}) when it returns expectations, and
 * reads it back, so retrieving an expectation and sending it again keeps its original expiry rather than restarting it.
 */
public class InProcessMockServerTimeToLiveEndDateTest {

    private static final long ONE_HOUR = TimeUnit.HOURS.toMillis(1);

    private InProcessMockServer mockServer;

    @Before
    public void start() {
        mockServer = new InProcessMockServer(configuration());
    }

    @After
    public void close() {
        if (mockServer != null) {
            mockServer.close();
        }
    }

    @Test
    public void shouldReturnTheExpiryTheServerComputedFromTheDuration() {
        long before = System.currentTimeMillis();
        put(expectation(null));
        long after = System.currentTimeMillis();

        assertThat(retrievedEndDate(), allOf(greaterThanOrEqualTo(before + ONE_HOUR), lessThanOrEqualTo(after + ONE_HOUR)));
    }

    @Test
    public void shouldKeepTheOriginalExpiryWhenARetrievedExpectationIsSentAgain() {
        put(expectation(null));
        JsonNode retrieved = retrieved();
        long originalEndDate = retrieved.get("timeToLive").get("endDate").asLong();

        mockServer.reset();
        put(retrieved.toString());

        assertThat(retrievedEndDate(), is(originalEndDate));
    }

    @Test
    public void shouldLetEndDateWinOverTheDuration() {
        long endDate = System.currentTimeMillis() + 10 * ONE_HOUR;

        put(expectation(endDate));

        assertThat(retrievedEndDate(), is(endDate));
        assertThat(retrieved().get("timeToLive").get("timeToLive").asLong(), is(1L));
    }

    @Test
    public void shouldNotMatchAnExpectationWhoseEndDateHasPassed() {
        put(expectation(System.currentTimeMillis() - 1000));

        assertThat(mockServer.handle(request("/ttl")).getStatusCode(), is(404));
    }

    @Test
    public void shouldKeepTheStoredExpiryWhenAnUnchangedExpectationIsSentAgainWithoutEndDate() {
        long endDate = System.currentTimeMillis() + 10 * ONE_HOUR;
        put(expectation(endDate));

        put(expectation(null));

        assertThat(retrievedEndDate(), is(endDate));
        assertThat(mockServer.handle(request("/ttl")).getStatusCode(), is(200));
    }

    @Test
    public void shouldChangeTheExpiryWhenAnExpectationIsSentAgainWithANewEndDate() {
        long endDate = System.currentTimeMillis() + 10 * ONE_HOUR;
        put(expectation(endDate));

        put(expectation(endDate + ONE_HOUR));

        assertThat(retrievedEndDate(), is(endDate + ONE_HOUR));
    }

    @Test
    public void shouldStartAFreshExpiryWhenAnUpsertChangesAnotherFieldWithoutEndDate() {
        long endDate = System.currentTimeMillis() + 10 * ONE_HOUR;
        put(expectation(endDate));

        long before = System.currentTimeMillis();
        put(expectation(null, 202));
        long after = System.currentTimeMillis();

        assertThat(retrievedEndDate(), allOf(not(endDate), greaterThanOrEqualTo(before + ONE_HOUR), lessThanOrEqualTo(after + ONE_HOUR)));
        assertThat(mockServer.handle(request("/ttl")).getStatusCode(), is(202));
    }

    @Test
    public void shouldCarryTheStoredExpiryThroughTheStateBackendEntry() throws Exception {
        put(expectation(null));
        Expectation stored = mockServer.getHttpState().getRequestMatchers().retrieveActiveExpectations(null).get(0);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ExpectationEntry(stored));
        }
        ExpectationEntry copy;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (ExpectationEntry) in.readObject();
        }

        assertThat(copy.getExpectation().getTimeToLive().isEndDateFixed(), is(true));
        assertThat(copy.getExpectation().getTimeToLive().getEndDate(), is(retrievedEndDate()));
    }

    private static String expectation(Long endDate) {
        return expectation(endDate, 200);
    }

    private static String expectation(Long endDate, int statusCode) {
        return "{" +
            "\"id\": \"ttl-end-date\"," +
            "\"httpRequest\": {\"path\": \"/ttl\"}," +
            "\"httpResponse\": {\"statusCode\": " + statusCode + "}," +
            "\"timeToLive\": {\"timeUnit\": \"HOURS\", \"timeToLive\": 1" + (endDate != null ? ", \"endDate\": " + endDate : "") + "}" +
            "}";
    }

    private void put(String json) {
        assertThat(mockServer.handle(request("/mockserver/expectation").withMethod("PUT").withBody(json)).getStatusCode(), is(201));
    }

    private long retrievedEndDate() {
        JsonNode endDate = retrieved().get("timeToLive").get("endDate");
        assertThat("timeToLive.endDate is returned", endDate != null && endDate.isIntegralNumber(), is(true));
        return endDate.asLong();
    }

    private JsonNode retrieved() {
        HttpRequest retrieve = request("/mockserver/retrieve").withMethod("PUT").withQueryStringParameter("type", "active_expectations");
        try {
            ArrayNode expectations = (ArrayNode) ObjectMapperFactory.createObjectMapper().readTree(mockServer.handle(retrieve).getBodyAsString());
            assertThat(expectations.size(), is(1));
            return (ObjectNode) expectations.get(0);
        } catch (Exception e) {
            throw new AssertionError("retrieve did not return a JSON array", e);
        }
    }
}
