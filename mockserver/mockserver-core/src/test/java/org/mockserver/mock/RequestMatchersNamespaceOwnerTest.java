package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.scheduler.Scheduler;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A reservation that may replace only its own namespaces' expectations re-checks each id under the store's monitor, so
 * an expectation another namespace stores after the caller's earlier check cannot be taken over. Instance
 * configuration only, so it runs in parallel.
 */
public class RequestMatchersNamespaceOwnerTest {

    private static RequestMatchers store(Configuration configuration) {
        return new RequestMatchers(configuration, new MockServerLogger(), mock(Scheduler.class), mock(WebSocketClientRegistry.class));
    }

    private static Expectation in(String namespace, String id) {
        return new Expectation(request("/" + namespace)).withId(id).withNamespace(namespace).thenRespond(response(namespace));
    }

    private static Predicate<String> only(String namespace) {
        return namespace::equals;
    }

    @Test
    public void anIdStoredInAnotherNamespaceAfterTheCheckIsRefusedAndKept() {
        for (int quota : new int[]{0, 5}) {
            RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(quota));
            Expectation payments = in("payments", "shared-id");

            try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(List.of(payments), only("payments"))) {
                // another namespace stores the id after the reservation was taken
                requestMatchers.add(in("search", "shared-id"), API);

                assertThrows(RequestMatchers.ExpectationIdTakenException.class, () -> reservation.add(payments, API));
            }

            assertThat(requestMatchers.storedExpectation("shared-id").getNamespace(), is("search"));
        }
    }

    @Test
    public void aGlobalExpectationIsNotReplaceableAndAnOwnOneIs() {
        RequestMatchers requestMatchers = store(configuration());
        requestMatchers.add(in(null, "global-id"), API);
        requestMatchers.add(in("payments", "own-id"), API);

        try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(List.of(), only("payments"))) {
            assertThrows(RequestMatchers.ExpectationIdTakenException.class, () -> reservation.add(in("payments", "global-id"), API));
            reservation.add(in("payments", "own-id"), API);
        }

        assertThat(requestMatchers.storedExpectation("global-id").getNamespace(), nullValue());
        assertThat(requestMatchers.storedExpectation("own-id").getNamespace(), is("payments"));
    }

    @Test
    public void withoutAnOwnerTheSharedEmptyReservationIsUsedAsBefore() {
        RequestMatchers requestMatchers = store(configuration());

        assertThat(requestMatchers.reserveNamespaceQuota(List.of(in("payments", "a"))) == requestMatchers.reserveNamespaceQuota(List.of(in("search", "b")), null), is(true));
    }

    @Test
    public void twoNamespacesRacingForOneIdNeverBothWin() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 200; round++) {
                RequestMatchers requestMatchers = store(configuration());
                String id = "raced-" + round;
                CountDownLatch start = new CountDownLatch(1);
                Future<Boolean> payments = executor.submit(() -> addAs(requestMatchers, start, "payments", id));
                Future<Boolean> search = executor.submit(() -> addAs(requestMatchers, start, "search", id));
                start.countDown();
                boolean paymentsWon = payments.get(30, TimeUnit.SECONDS);
                boolean searchWon = search.get(30, TimeUnit.SECONDS);

                assertThat("round " + round, paymentsWon != searchWon, is(true));
                assertThat("round " + round, requestMatchers.storedExpectation(id).getNamespace(), is(paymentsWon ? "payments" : "search"));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static boolean addAs(RequestMatchers requestMatchers, CountDownLatch start, String namespace, String id) throws InterruptedException {
        Expectation expectation = in(namespace, id);
        start.await();
        try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(List.of(expectation), only(namespace))) {
            reservation.add(expectation, API);
            return true;
        } catch (RequestMatchers.ExpectationIdTakenException taken) {
            return false;
        }
    }
}
