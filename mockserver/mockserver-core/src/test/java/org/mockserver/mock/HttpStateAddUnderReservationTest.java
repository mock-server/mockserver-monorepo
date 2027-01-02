package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A PUT of expectations adds each one through {@link HttpState#add(Expectation...)}, which takes the batch's namespace
 * quota reservation for the length of that PUT only: the reservation still refuses an id another namespace stores
 * after the bound caller's pre-check, a failure part-way through a batch keeps what was added and frees the other
 * places it held, and a later add on the same thread is not held to the finished PUT's reservation.
 */
public class HttpStateAddUnderReservationTest {

    private static final Map<String, Set<String>> MAPPING = Map.of("scope:team-a", Set.of("payments"));

    private final AtomicReference<HttpResponse> written = new AtomicReference<>();
    private final ResponseWriter responseWriter = new ResponseWriter(configuration(), new MockServerLogger()) {
        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            written.set(response);
        }
    };
    private HttpState httpState;

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void anIdAnotherNamespaceStoresAfterTheCheckIsStillRefusedThroughAdd() {
        // given - while the bound caller's PUT is adding, another thread stores its id in a namespace it may not use
        start(configuration().controlPlaneNamespaceMapping(MAPPING), Set.of("team-a"), expectation -> {
            if ("x-1".equals(expectation.getId()) && "payments".equals(expectation.getNamespace())) {
                runOnAnotherThread(() -> httpState.getRequestMatchers().add(
                    new Expectation(request("/x")).withId("x-1").withNamespace("search").thenRespond(response("x")), Cause.API));
            }
        });

        // when
        HttpResponse response = put("x-1");

        // then
        assertThat(response.getStatusCode(), is(403));
        assertThat(response.getBodyAsString(), containsString("fix: use one of the namespaces these credentials are mapped to, or ask an administrator"));
        assertThat(httpState.getRequestMatchers().storedExpectation("x-1").getNamespace(), is("search"));
    }

    @Test
    public void aBoundReservationDoesNotReachALaterAddOnTheSameThread() {
        // given
        AtomicReference<String> failOnId = new AtomicReference<>();
        start(configuration().controlPlaneNamespaceMapping(MAPPING), Set.of("team-a"), failingOn(failOnId));
        httpState.add(new Expectation(request("/s")).withId("s-1").withNamespace("search").thenRespond(response("s")));
        failOnId.set("p-1");
        assertThrows(NullPointerException.class, () -> put("p-1"));
        failOnId.set(null);
        assertThat(put("p-2").getStatusCode(), is(201));

        // when - an in-process caller, which no mapping binds, replaces the other namespace's id on this thread
        httpState.add(new Expectation(request("/s2")).withId("s-1").withNamespace("search").thenRespond(response("s2")));

        // then
        assertThat(storedIds(), contains("p-2", "s-1"));
    }

    @Test
    public void aBatchThatFailsPartWayKeepsWhatItAddedAndFreesTheRestOfItsPlaces() {
        failurePartWayThroughABatch(configuration().maxExpectationsPerNamespace(3), null);
    }

    @Test
    public void aBoundCallersBatchThatFailsPartWayKeepsWhatItAddedAndFreesTheRestOfItsPlaces() {
        failurePartWayThroughABatch(configuration().maxExpectationsPerNamespace(3).controlPlaneNamespaceMapping(MAPPING), Set.of("team-a"));
    }

    private void failurePartWayThroughABatch(Configuration configuration, Set<String> callerScopes) {
        // given
        AtomicReference<String> failOnId = new AtomicReference<>("p-2");
        start(configuration, callerScopes, failingOn(failOnId));

        // when
        assertThrows(NullPointerException.class, () -> put("p-1", "p-2", "p-3"));

        // then - p-1 was added
        assertThat(storedIds(), contains("p-1"));

        // and - with 1 of 3 places taken, failed adds of a new id hold no place
        failOnId.set("p-9");
        for (int i = 0; i < 20; i++) {
            assertThrows(NullPointerException.class, () -> put("p-9"));
        }

        // and - the places held for p-2, p-3 and every p-9 are free again
        failOnId.set(null);
        assertThat(put("p-4", "p-5").getStatusCode(), is(201));
        assertThat(assertThrows(IllegalArgumentException.class, () -> put("p-6")).getMessage(), containsString("has 3 of its 3 places taken"));
    }

    private void start(Configuration configuration, Set<String> callerScopes, Consumer<Expectation> beforeEachAdd) {
        MockServerLogger logger = new MockServerLogger(configuration, HttpStateAddUnderReservationTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true)) {
            @Override
            public List<Expectation> add(Expectation... expectations) {
                for (Expectation expectation : expectations) {
                    beforeEachAdd.accept(expectation);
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

    private static Consumer<Expectation> failingOn(AtomicReference<String> failOnId) {
        return expectation -> {
            if (expectation.getId().equals(failOnId.get())) {
                throw new NullPointerException("injected fault");
            }
        };
    }

    private static void runOnAnotherThread(Runnable runnable) {
        Thread thread = new Thread(runnable);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private HttpResponse put(String... ids) {
        written.set(null);
        String body = Arrays.stream(ids)
            .map(id -> "{\"id\":\"" + id + "\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/" + id + "\"},\"httpResponse\":{}}")
            .collect(Collectors.joining(",", "[", "]"));
        httpState.handle(request("/mockserver/expectation").withMethod("PUT").withBody(body), responseWriter, false);
        return written.get();
    }

    private List<String> storedIds() {
        return httpState.getRequestMatchers().retrieveActiveExpectations(null).stream()
            .map(Expectation::getId)
            .sorted()
            .collect(Collectors.toList());
    }
}
