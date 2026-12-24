package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.RequestDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.AnyOfRequestDefinition.requestAnyOf;
import static org.mockserver.model.BinaryRequestDefinition.binaryRequest;
import static org.mockserver.model.ConditionalRequestDefinition.requestIf;
import static org.mockserver.model.DnsRequestDefinition.dnsRequest;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.OpenAPIDefinition.openAPI;

/**
 * A matcher asked to take an expectation whose request matcher cannot be built must throw and stay exactly as it
 * was, for every matcher type whose build can fail, and a concurrent match must never see it half-changed.
 */
public class RejectedMatcherUpdateTest {

    private static final String PETSTORE = "org/mockserver/openapi/openapi_petstore_example.json";
    private static final String UNREADABLE_SPEC = "file:/does/not/exist/openapi-" + RejectedMatcherUpdateTest.class.getSimpleName() + ".json";
    private static final HttpRequest LIST_PETS = request("/v1/pets").withMethod("GET");

    private final Configuration configuration = configuration();
    private final MatcherBuilder matcherBuilder = new MatcherBuilder(configuration, new MockServerLogger());

    private static Expectation expectation(RequestDefinition requestDefinition, String body) {
        return new Expectation(requestDefinition).withId("one").thenRespond(response().withBody(body));
    }

    private static List<Expectation[]> existingAndRejected() {
        List<Expectation[]> cases = new ArrayList<>();
        cases.add(new Expectation[]{
            expectation(openAPI(PETSTORE, "listPets"), "original"),
            expectation(openAPI(UNREADABLE_SPEC, "listPets"), "replacement")
        });
        cases.add(new Expectation[]{
            expectation(requestAnyOf(openAPI(PETSTORE, "listPets"), request("/other")), "original"),
            expectation(requestAnyOf(request("/other"), openAPI(UNREADABLE_SPEC, "listPets")), "replacement")
        });
        cases.add(new Expectation[]{
            expectation(requestIf(request().withMethod("GET"), openAPI(PETSTORE, "listPets")), "original"),
            expectation(requestIf(request().withMethod("GET"), openAPI(UNREADABLE_SPEC, "listPets")), "replacement")
        });
        return cases;
    }

    @Test
    public void rejectedUpdateLeavesEveryMatcherTypeAsItWas() {
        for (Expectation[] existingAndRejected : existingAndRejected()) {
            Expectation existing = existingAndRejected[0];
            Expectation rejected = existingAndRejected[1];
            HttpRequestMatcher matcher = matcherBuilder.transformsToMatcher(existing);
            List<HttpRequest> requestsBefore = matcher.getHttpRequests();
            assertThat(existing.getHttpRequest().getClass().getSimpleName(), matcher.matches(null, LIST_PETS), is(true));

            assertThrows(IllegalArgumentException.class, () -> matcher.prepareUpdate(rejected));
            assertThrows(IllegalArgumentException.class, () -> matcher.update(rejected));
            // the same rejected expectation must not pass as "unchanged" on a second attempt
            assertThrows(IllegalArgumentException.class, () -> matcher.update(rejected));

            assertThat(matcher.getExpectation(), sameInstance(existing));
            assertThat(matcher.getHttpRequests(), is(requestsBefore));
            assertThat(existing.getHttpRequest().getClass().getSimpleName(), matcher.matches(null, LIST_PETS), is(true));
            assertThat(matcher.matches(null, request("/not-in-spec").withMethod("GET")), is(false));
        }
    }

    @Test
    public void preparedUpdateChangesNothingUntilItIsApplied() {
        Expectation existing = expectation(openAPI(PETSTORE, "listPets"), "original");
        Expectation replacement = expectation(openAPI(PETSTORE, "showPetById"), "replacement");
        HttpRequestMatcher matcher = matcherBuilder.transformsToMatcher(existing);

        Runnable applyUpdate = matcher.prepareUpdate(replacement);

        assertThat(matcher.getExpectation(), sameInstance(existing));
        assertThat(matcher.matches(null, LIST_PETS), is(true));
        assertThat(matcher.matches(null, request("/v1/pets/1").withMethod("GET").withHeader("X-Request-ID", "6fa2c1d8-4c1e-4b9a-9d0e-3f1f1a2b3c4d")), is(false));

        applyUpdate.run();

        assertThat(matcher.getExpectation(), sameInstance(replacement));
        assertThat(matcher.matches(null, LIST_PETS), is(false));
        assertThat(matcher.matches(null, request("/v1/pets/1").withMethod("GET").withHeader("X-Request-ID", "6fa2c1d8-4c1e-4b9a-9d0e-3f1f1a2b3c4d")), is(true));
        assertThat(matcher.prepareUpdate(replacement), is((Runnable) null));
    }

    @Test
    public void concurrentMatchNeverSeesARejectedUpdate() throws InterruptedException {
        HttpRequestMatcher matcher = matcherBuilder.transformsToMatcher(expectation(openAPI(PETSTORE, "listPets"), "original"));
        Expectation rejected = expectation(openAPI(UNREADABLE_SPEC, "listPets"), "replacement");
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicInteger misses = new AtomicInteger();
        AtomicInteger matchesRun = new AtomicInteger();
        CountDownLatch readersStarted = new CountDownLatch(2);
        List<Thread> readers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread reader = new Thread(() -> {
                readersStarted.countDown();
                while (!stop.get()) {
                    if (!matcher.matches(null, LIST_PETS) || !"original".equals(matcher.getExpectation().getHttpResponse().getBodyAsString())) {
                        misses.incrementAndGet();
                    }
                    matchesRun.incrementAndGet();
                }
            });
            reader.setDaemon(true);
            reader.start();
            readers.add(reader);
        }
        readersStarted.await();
        try {
            for (int i = 0; i < 100; i++) {
                assertThrows(IllegalArgumentException.class, () -> matcher.update(rejected));
            }
        } finally {
            stop.set(true);
            for (Thread reader : readers) {
                reader.join(10_000);
            }
        }
        assertThat("matches run: " + matchesRun.get(), misses.get(), is(0));
    }

    @Test
    public void inPlaceUpdateIsOnlyOfferedToTheMatcherClassBuiltForTheDefinition() {
        List<RequestDefinition> definitions = List.of(
            request("/a"),
            openAPI(PETSTORE, "listPets"),
            binaryRequest(new byte[]{1, 2}),
            dnsRequest("example.com"),
            requestIf(request("/a"), request("/b")),
            requestAnyOf(request("/a"), request("/b"))
        );
        List<String> mismatches = new ArrayList<>();
        for (RequestDefinition built : definitions) {
            HttpRequestMatcher matcher = matcherBuilder.transformsToMatcher(new Expectation(built));
            for (RequestDefinition candidate : definitions) {
                boolean expected = candidate == built;
                if (MatcherBuilder.canUpdateInPlace(matcher, candidate) != expected) {
                    mismatches.add(matcher.getClass().getSimpleName() + " for " + candidate.getClass().getSimpleName());
                }
            }
        }
        assertThat(mismatches, is(empty()));
    }
}
