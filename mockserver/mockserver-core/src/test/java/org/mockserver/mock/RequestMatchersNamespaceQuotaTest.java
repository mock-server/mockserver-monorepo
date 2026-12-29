package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * {@code maxExpectationsPerNamespace}: a full namespace refuses another expectation, naming the property, instead of
 * evicting other namespaces' expectations from the shared queue. Instance configuration only, so it runs in parallel.
 */
public class RequestMatchersNamespaceQuotaTest {

    private static RequestMatchers store(Configuration configuration) {
        return new RequestMatchers(configuration, new MockServerLogger(), mock(Scheduler.class), mock(WebSocketClientRegistry.class));
    }

    private static Expectation in(String namespace, String id) {
        return new Expectation(request("/" + id)).withId(id).withNamespace(namespace).thenRespond(response(id));
    }

    @Test
    public void withoutALimitANamespaceHoldsAsManyAsTheQueue() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(0));

        for (int i = 0; i < 20; i++) {
            requestMatchers.add(in("payments", "p-" + i), API);
        }

        assertThat(requestMatchers.size(), is(20));
    }

    @Test
    public void aFullNamespaceRefusesAnotherExpectationNamingTheProperty() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(2));
        requestMatchers.add(in("payments", "p-1"), API);
        requestMatchers.add(in("payments", "p-2"), API);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(in("payments", "p-3"), API));

        assertThat(refused.getMessage(), containsString("maxExpectationsPerNamespace"));
        assertThat(refused.getMessage(), containsString("\"payments\""));
        assertThat(requestMatchers.size(), is(2));
    }

    @Test
    public void aFullNamespaceLeavesOtherNamespacesAndGlobalExpectationsFree() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(1));
        requestMatchers.add(in("payments", "p-1"), API);

        requestMatchers.add(in("search", "s-1"), API);
        requestMatchers.add(in(null, "g-1"), API);
        requestMatchers.add(in(null, "g-2"), API);

        assertThat(requestMatchers.size(), is(4));
    }

    @Test
    public void replacingAnExpectationInItsOwnNamespaceDoesNotCountAgain() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(1));
        requestMatchers.add(in("payments", "p-1"), API);

        requestMatchers.add(new Expectation(request("/changed")).withId("p-1").withNamespace("payments").thenRespond(response("changed")), API);

        assertThat(requestMatchers.size(), is(1));
        assertThat(requestMatchers.storedExpectation("p-1").getHttpRequest().toString(), containsString("/changed"));
    }

    @Test
    public void movingAnExpectationIntoAFullNamespaceIsRefused() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(1));
        requestMatchers.add(in("payments", "p-1"), API);
        requestMatchers.add(in("search", "s-1"), API);

        assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(in("payments", "s-1"), API));

        assertThat(requestMatchers.storedExpectation("s-1").getNamespace(), is("search"));
    }

    @Test
    public void anExhaustedExpectationDoesNotTakeAPlace() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(1));
        Expectation once = new Expectation(request("/once"), Times.once(), TimeToLive.unlimited(), 0).withId("p-once").withNamespace("payments").thenRespond(response("x"));
        requestMatchers.add(once, API);
        assertThat(requestMatchers.storedExpectation("p-once").consumeMatch(), is(true));

        requestMatchers.add(in("payments", "p-2"), API);

        assertThat(requestMatchers.storedExpectation("p-2").getNamespace(), is("payments"));
    }

    @Test
    public void aBatchThatWouldFillANamespaceIsRefusedWhole() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(2));
        requestMatchers.add(in("payments", "p-1"), API);

        assertThrows(IllegalArgumentException.class, () -> requestMatchers.reserveNamespaceQuota(List.of(in("payments", "p-2"), in("payments", "p-3"))));
        try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(List.of(in("payments", "p-1"), in("payments", "p-2"), in("search", "s-1")))) {
            reservation.add(in("payments", "p-1"), API);
            reservation.add(in("payments", "p-2"), API);
            reservation.add(in("search", "s-1"), API);
        }

        assertThat(requestMatchers.size(), is(3));
    }

    @Test
    public void aReservationHoldsItsPlacesAgainstOtherAddsUntilItIsClosed() {
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(2));

        try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(List.of(in("payments", "p-1"), in("payments", "p-2")))) {
            assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(in("payments", "other"), API));
            assertThrows(IllegalArgumentException.class, () -> requestMatchers.reserveNamespaceQuota(List.of(in("payments", "other"))));
            reservation.add(in("payments", "p-1"), API);
        }

        // the place p-2 never took is free again
        requestMatchers.add(in("payments", "other"), API);
        assertThat(requestMatchers.size(), is(2));
    }

    @Test
    public void parallelBatchesNeverAdmitMoreThanTheLimit() throws Exception {
        int quota = 10;
        int batches = 16;
        int batchSize = 3;
        RequestMatchers requestMatchers = store(configuration().maxExpectationsPerNamespace(quota));
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(8);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger admittedBatches = new java.util.concurrent.atomic.AtomicInteger();
        try {
            List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int b = 0; b < batches; b++) {
                int batch = b;
                futures.add(executor.submit(() -> {
                    List<Expectation> expectations = new java.util.ArrayList<>();
                    for (int i = 0; i < batchSize; i++) {
                        expectations.add(in("payments", "b" + batch + "-" + i));
                    }
                    start.await();
                    try (RequestMatchers.NamespaceQuotaReservation reservation = requestMatchers.reserveNamespaceQuota(expectations)) {
                        for (Expectation expectation : expectations) {
                            reservation.add(expectation, API);
                        }
                        admittedBatches.incrementAndGet();
                    } catch (IllegalArgumentException full) {
                        // refused whole
                    }
                    // single adds racing the batches must not slip past the limit either
                    try {
                        requestMatchers.add(in("payments", "single-" + batch), API);
                    } catch (IllegalArgumentException full) {
                        // refused
                    }
                    return null;
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(requestMatchers.size() <= quota, is(true));
        assertThat("every admitted batch was added whole", requestMatchers.size() >= admittedBatches.get() * batchSize, is(true));
        for (int b = 0; b < batches; b++) {
            int batch = b;
            long added = requestMatchers.retrieveActiveExpectations(null).stream().filter(expectation -> expectation.getId().startsWith("b" + batch + "-")).count();
            assertThat("batch " + b + " was added whole or not at all", added == 0 || added == batchSize, is(true));
        }
    }

    @Test
    public void putExpectationRefusesAnOverQuotaBatchBeforeAddingAny() {
        Configuration configuration = configuration().maxExpectationsPerNamespace(1);
        MockServerLogger logger = new MockServerLogger(configuration, RequestMatchersNamespaceQuotaTest.class);
        HttpState httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        try {
            ResponseWriter responseWriter = new ResponseWriter(configuration, logger) {
                @Override
                public void sendResponse(HttpRequest request, HttpResponse response) {
                }
            };
            HttpRequest batch = request("/mockserver/expectation").withMethod("PUT").withBody("[" +
                "{\"id\":\"p-1\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/1\"},\"httpResponse\":{}}," +
                "{\"id\":\"p-2\",\"namespace\":\"payments\",\"httpRequest\":{\"path\":\"/2\"},\"httpResponse\":{}}]");

            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> httpState.handle(batch, responseWriter, false));

            assertThat(refused.getMessage(), containsString("maxExpectationsPerNamespace"));
            assertThat(httpState.getRequestMatchers().size(), is(0));
        } finally {
            httpState.stop();
        }
    }
}
