package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.JsonSchemaBody;
import org.mockserver.model.ParameterStyle;
import org.mockserver.scheduler.Scheduler;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.RateLimit.rateLimit;

/**
 * An upsert by id replaces the stored expectation only when the new one is not equal to it, so every part of an
 * expectation that changes what is served must take part in equality.
 */
public class RequestMatchersUpsertEqualityTest {

    private final RequestMatchers requestMatchers = new RequestMatchers(configuration(), new MockServerLogger(), mock(Scheduler.class), mock(WebSocketClientRegistry.class));

    @Test
    public void shouldReplaceExpectationWhenOnlyTheRateLimitChanges() {
        requestMatchers.add(new Expectation(request("/a")).withId("a").thenRespond(response("a"))
            .withRateLimit(rateLimit().withName("a").withLimit(1).withWindowMillis(60_000L)), API);

        requestMatchers.add(new Expectation(request("/a")).withId("a").thenRespond(response("a"))
            .withRateLimit(rateLimit().withName("a").withLimit(5).withWindowMillis(60_000L)), API);

        assertThat(requestMatchers.firstMatchingExpectation(request("/a")).getRateLimit().getLimit(), is(5));
        assertThat(onlyActiveExpectation().getRateLimit().getLimit(), is(5));
    }

    @Test
    public void shouldReplaceExpectationWhenOnlyTheJsonSchemaParameterStylesChange() {
        requestMatchers.add(new Expectation(request("/b").withBody(schemaBody(ParameterStyle.FORM))).withId("b").thenRespond(response("b")), API);

        requestMatchers.add(new Expectation(request("/b").withBody(schemaBody(ParameterStyle.PIPE_DELIMITED))).withId("b").thenRespond(response("b")), API);

        JsonSchemaBody stored = (JsonSchemaBody) ((HttpRequest) onlyActiveExpectation().getHttpRequest()).getBody();
        assertThat(stored.getParameterStyles(), is(Map.of("ids", ParameterStyle.PIPE_DELIMITED)));
    }

    private static JsonSchemaBody schemaBody(ParameterStyle style) {
        return jsonSchema("{\"type\":\"object\"}").withParameterStyles(Collections.singletonMap("ids", style));
    }

    private Expectation onlyActiveExpectation() {
        List<Expectation> active = requestMatchers.retrieveActiveExpectations(null);
        assertThat(active.size(), is(1));
        return active.get(0);
    }
}
