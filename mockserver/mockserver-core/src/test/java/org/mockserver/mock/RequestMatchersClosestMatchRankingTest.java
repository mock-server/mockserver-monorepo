package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Under fail-fast each candidate stops at its first difference, so candidates that fail the same field first tie; the
 * 404 hint must name the one with the fewest differences overall, not the first in serving order.
 */
public class RequestMatchersClosestMatchRankingTest {

    private final HttpRequest request = request().withMethod("POST").withPath("/tie")
        .withHeader("X-Tenant", "actual")
        .withQueryStringParameter("page", "1")
        .withBody("actual body");

    private RequestMatchers requestMatchers(Configuration configuration) {
        RequestMatchers requestMatchers = new RequestMatchers(configuration, new MockServerLogger(), mock(Scheduler.class), mock(WebSocketClientRegistry.class));
        // first in serving order: fails the body, the header and the query parameter
        requestMatchers.add(new Expectation(request().withMethod("POST").withPath("/tie")
            .withHeader("X-Tenant", "other")
            .withQueryStringParameter("page", "2")
            .withBody("first body")).withId("three-differences").thenRespond(response()), API);
        // fails only the body
        requestMatchers.add(new Expectation(request().withMethod("POST").withPath("/tie")
            .withBody("second body")).withId("one-difference").thenRespond(response()), API);
        return requestMatchers;
    }

    @Test
    public void shouldNameTheTiedCandidateWithFewestDifferencesUnderFailFast() {
        RequestMatchers requestMatchers = requestMatchers(configuration().matchersFailFast(true));

        RequestMatchers.ClosestMatchHint cold = requestMatchers.findClosestMatchHint(request.clone());
        RequestMatchers.ClosestMatchHint warm = requestMatchers.findClosestMatchHint(request.clone());

        assertThat(cold.getExpectationId(), is("one-difference"));
        assertThat(cold.getField(), is(MatchDifference.Field.BODY));
        assertThat("a memo replay ranks the same way", warm.getExpectationId(), is("one-difference"));
        assertThat(requestMatchers.closestMatchMemoHitsForTesting(), is(1L));
    }

    @Test
    public void shouldNameTheSameCandidateWithoutFailFast() {
        RequestMatchers requestMatchers = requestMatchers(configuration().matchersFailFast(false));

        assertThat(requestMatchers.findClosestMatchHint(request.clone()).getExpectationId(), is("one-difference"));
    }

    @Test
    public void shouldKeepServingOrderWhenTiedCandidatesDifferEqually() {
        RequestMatchers requestMatchers = new RequestMatchers(configuration().matchersFailFast(true), new MockServerLogger(), mock(Scheduler.class), mock(WebSocketClientRegistry.class));
        requestMatchers.add(new Expectation(request().withMethod("POST").withPath("/tie").withBody("first body")).withId("first").thenRespond(response()), API);
        requestMatchers.add(new Expectation(request().withMethod("POST").withPath("/tie").withBody("second body")).withId("second").thenRespond(response()), API);

        assertThat(requestMatchers.findClosestMatchHint(request.clone()).getExpectationId(), is("first"));
    }
}
