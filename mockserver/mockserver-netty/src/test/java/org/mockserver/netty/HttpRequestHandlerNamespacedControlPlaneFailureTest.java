package org.mockserver.netty;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.configuration.Configuration;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.responsewriter.ControlPlaneFailureResponse.UNEXPECTED_FAILURE_MESSAGE;

/**
 * A PUT of expectations by a caller {@code controlPlaneNamespaceMapping} binds to a namespace, or under
 * {@code maxExpectationsPerNamespace}, still adds each expectation through {@link HttpState#add(Expectation...)}, so a
 * fault there is answered as on the unrestricted path: a client error is a {@code 400} carrying its message, anything
 * else a {@code 500} with a generic message, and the places the batch held are released.
 */
public class HttpRequestHandlerNamespacedControlPlaneFailureTest {

    private static final String PAYMENTS_EXPECTATION_JSON = "{\"id\":\"p-1\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/some_path\"},\"httpResponse\":{\"statusCode\":200}}";

    private final List<LogEntry> logged = new CopyOnWriteArrayList<>();
    private volatile RuntimeException fault;
    private EmbeddedChannel embeddedChannel;
    private HttpState httpState;

    @After
    public void closeChannel() {
        if (embeddedChannel != null) {
            embeddedChannel.finishAndReleaseAll();
        }
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void shouldAnswerAnUnexpectedFailureOfABoundCallersPutWithAServerErrorAndAGenericMessage() {
        // given
        startBoundToPayments();
        RuntimeException nullPointer = new NullPointerException("internal detail of the fault");
        fault = nullPointer;

        // when
        HttpResponse response = putExpectation(PAYMENTS_EXPECTATION_JSON);

        // then
        assertThat(response.getStatusCode(), is(500));
        assertThat(response.getBodyAsString(), not(containsString("internal detail of the fault")));
        List<LogEntry> errors = errorsFor(nullPointer);
        assertThat(errors, hasSize(1));
        assertThat(response.getBodyAsString(), is(UNEXPECTED_FAILURE_MESSAGE + errors.get(0).getCorrelationId()));
    }

    @Test
    public void shouldAnswerAnUnsupportedOperationOfABoundCallersPutAsABadRequestWithItsMessage() {
        // given
        startBoundToPayments();
        fault = new UnsupportedOperationException("expectation type not supported here");

        // when
        HttpResponse response = putExpectation(PAYMENTS_EXPECTATION_JSON);

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("expectation type not supported here"));
    }

    @Test
    public void shouldAnswerAnUnexpectedFailureOfAPutUnderANamespaceQuotaWithAServerErrorAndReleaseItsPlaces() {
        // given - the only place in the namespace is held for the batch when the add fails
        start(configuration().maxExpectationsPerNamespace(1), null);
        fault = new NullPointerException("internal detail of the fault");

        // when
        HttpResponse failed = putExpectation(PAYMENTS_EXPECTATION_JSON);

        // then
        assertThat(failed.getStatusCode(), is(500));
        assertThat(failed.getBodyAsString(), startsWith(UNEXPECTED_FAILURE_MESSAGE));

        // and - the place is free again, and taken by the next add
        fault = null;
        assertThat(putExpectation(PAYMENTS_EXPECTATION_JSON).getStatusCode(), is(201));
        assertThat(putExpectation(PAYMENTS_EXPECTATION_JSON.replace("p-1", "p-2")).getStatusCode(), is(400));
    }

    private void startBoundToPayments() {
        start(configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"))), Set.of("team-a"));
    }

    private void start(Configuration configuration, Set<String> callerScopes) {
        MockServerLogger logger = new MockServerLogger(HttpRequestHandlerNamespacedControlPlaneFailureTest.class) {
            @Override
            public void logEvent(LogEntry logEntry) {
                logged.add(logEntry);
            }
        };
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true)) {
            @Override
            public List<Expectation> add(Expectation... expectations) {
                RuntimeException injected = fault;
                if (injected != null) {
                    throw injected;
                }
                return super.add(expectations);
            }
        };
        if (callerScopes != null) {
            httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
                @Override
                public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                    return true;
                }

                @Override
                public AuthenticationResult authenticate(HttpRequest request) {
                    return AuthenticationResult.authenticated("caller", "verified-test", Map.of(), callerScopes);
                }
            });
        }
    }

    // a fresh connection per request, as a failure answered 500 closes the one it arrived on
    private HttpResponse putExpectation(String body) {
        if (embeddedChannel != null) {
            embeddedChannel.finishAndReleaseAll();
        }
        LifeCycle server = mock(MockServer.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        embeddedChannel = new EmbeddedChannel(new HttpRequestHandler(configuration(), server, httpState, null));
        embeddedChannel.writeInbound(request("/mockserver/expectation").withMethod("PUT").withBody(body));
        return embeddedChannel.readOutbound();
    }

    private List<LogEntry> errorsFor(Throwable thrown) {
        return logged.stream()
            .filter(entry -> entry.getLogLevel() == Level.ERROR && entry.getThrowable() == thrown)
            .collect(Collectors.toList());
    }
}
