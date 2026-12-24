package org.mockserver.mock;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.ArgumentCaptor;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.state.ExpectationEntry;
import org.mockserver.state.InMemoryStateBackend;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.OpenAPIDefinition.openAPI;

/**
 * An upsert that reuses the id of an existing expectation, and whose new request matcher is rejected while it is
 * built, must leave the existing expectation exactly as it was: still stored, still matching, still served, and
 * held by the same matcher instance. Run with no backend, the in-memory backend and a clustered backend.
 */
@RunWith(Parameterized.class)
public class RequestMatchersRejectedUpsertTest {

    private static final String PETSTORE = "org/mockserver/openapi/openapi_petstore_example.json";
    private static final String UNREADABLE_SPEC = "file:/does/not/exist/openapi-" + RequestMatchersRejectedUpsertTest.class.getSimpleName() + ".json";

    @Parameterized.Parameters(name = "backend={0}")
    public static Object[] data() {
        return new Object[]{"none", "in-memory", "clustered"};
    }

    private final String backend;
    private final InMemoryStateBackend stateBackend;
    private final Scheduler scheduler = mock(Scheduler.class);
    private Runnable queuedRemoval;
    private final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final RequestMatchers requestMatchers;

    public RequestMatchersRejectedUpsertTest(String backend) {
        this.backend = backend;
        Configuration configuration = configuration();
        MockServerLogger warningCapturingLogger = new MockServerLogger() {
            @Override
            public void logEvent(org.mockserver.log.model.LogEntry logEntry) {
                if (logEntry.getLogLevel() == org.slf4j.event.Level.WARN) {
                    warnings.add(logEntry.getMessage());
                }
            }
        };
        this.requestMatchers = new RequestMatchers(configuration, warningCapturingLogger, scheduler, mock(WebSocketClientRegistry.class));
        if (backend.equals("none")) {
            this.stateBackend = null;
        } else if (backend.equals("in-memory")) {
            this.stateBackend = new InMemoryStateBackend(100);
        } else {
            this.stateBackend = new InMemoryStateBackend(100) {
                @Override
                public boolean isClustered() {
                    return true;
                }
            };
        }
        if (stateBackend != null) {
            requestMatchers.setStateBackend(stateBackend);
        }
    }

    private static Expectation openApiExpectation(String spec, String body) {
        return new Expectation(openAPI(spec, "listPets")).withId("one").thenRespond(response().withBody(body));
    }

    private void assertExistingKept(Expectation existing, HttpRequestMatcher matcherBefore) {
        List<Expectation> active = requestMatchers.retrieveActiveExpectations(null);
        assertThat(active, contains(existing));
        assertThat(requestMatchers.httpRequestMatchers.getByKey("one").orElse(null), sameInstance(matcherBefore));
        assertThat(matcherBefore.getExpectation(), sameInstance(existing));
        if (stateBackend != null) {
            assertThat(stateBackend.expectations().get("one").map(entry -> entry.getValue().getExpectation()).orElse(null), is(existing));
        }
    }

    @Test
    public void rejectedOpenApiUpsertKeepsExistingOpenApiExpectation() {
        Expectation existing = openApiExpectation(PETSTORE, "original");
        requestMatchers.add(existing, API);
        HttpRequestMatcher matcherBefore = requestMatchers.httpRequestMatchers.getByKey("one").orElseThrow();
        Expectation served = requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET"));
        assertThat(served, is(existing));

        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
            () -> requestMatchers.add(openApiExpectation(UNREADABLE_SPEC, "replacement"), API));

        assertThat(rejected.getMessage(), containsString("Unable to load API spec"));
        assertExistingKept(existing, matcherBefore);
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(existing));
        assertThat(requestMatchers.firstMatchingExpectation(request("/other").withMethod("GET")), nullValue());
    }

    @Test
    public void rejectedOpenApiUpsertCanBeRetriedOnceTheSpecIsFixed() {
        Expectation existing = openApiExpectation(PETSTORE, "original");
        requestMatchers.add(existing, API);
        assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(openApiExpectation(UNREADABLE_SPEC, "replacement"), API));
        // the same rejected definition is rejected again, not silently accepted as "unchanged"
        assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(openApiExpectation(UNREADABLE_SPEC, "replacement"), API));

        Expectation fixed = new Expectation(openAPI(PETSTORE, "showPetById")).withId("one").thenRespond(response().withBody("fixed"));
        requestMatchers.add(fixed, API);

        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets/1").withMethod("GET").withHeader("X-Request-ID", "6fa2c1d8-4c1e-4b9a-9d0e-3f1f1a2b3c4d")), is(fixed));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), nullValue());
    }

    @Test
    public void rejectedUpsertToAnotherRequestDefinitionTypeKeepsExistingExpectation() {
        Expectation existing = new Expectation(request("/a")).withId("one").thenRespond(response().withBody("original"));
        requestMatchers.add(existing, API);
        HttpRequestMatcher matcherBefore = requestMatchers.httpRequestMatchers.getByKey("one").orElseThrow();

        assertThrows(IllegalArgumentException.class, () -> requestMatchers.add(openApiExpectation(UNREADABLE_SPEC, "replacement"), API));

        assertExistingKept(existing, matcherBefore);
        assertThat(requestMatchers.firstMatchingExpectation(request("/a")), is(existing));
        assertThat(requestMatchers.firstMatchingExpectation(request("/other")), nullValue());
    }

    @Test
    public void upsertToAnotherRequestDefinitionTypeServesOnlyTheNewDefinition() {
        Expectation existing = new Expectation(request("/a")).withId("one").thenRespond(response().withBody("original"));
        requestMatchers.add(existing, API);
        Expectation openApi = openApiExpectation(PETSTORE, "replacement");

        requestMatchers.add(openApi, API);

        assertThat(requestMatchers.retrieveActiveExpectations(null), contains(openApi));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(openApi));
        assertThat(requestMatchers.firstMatchingExpectation(request("/a")), nullValue());
        assertThat(requestMatchers.firstMatchingExpectation(request("/other")), nullValue());

        Expectation backToHttp = new Expectation(request("/b")).withId("one").thenRespond(response().withBody("b"));
        requestMatchers.update(new Expectation[]{backToHttp}, API);

        assertThat(requestMatchers.retrieveActiveExpectations(null), contains(backToHttp));
        assertThat(requestMatchers.firstMatchingExpectation(request("/b")), is(backToHttp));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), nullValue());
        if (stateBackend != null) {
            assertThat(stateBackend.expectations().get("one").map(entry -> entry.getValue().getExpectation()).orElse(null), is(backToHttp));
        }
    }

    @Test
    public void rejectedEntryOfABatchKeepsItsExistingExpectationAndTheRestAreApplied() {
        Expectation first = openApiExpectation(PETSTORE, "original");
        Expectation second = new Expectation(request("/two")).withId("two").thenRespond(response().withBody("two"));
        requestMatchers.update(new Expectation[]{first, second}, API);
        HttpRequestMatcher firstMatcher = requestMatchers.httpRequestMatchers.getByKey("one").orElseThrow();

        Expectation secondChanged = new Expectation(request("/two-changed")).withId("two").thenRespond(response().withBody("two-changed"));
        Expectation rejected = openApiExpectation(UNREADABLE_SPEC, "replacement");
        Expectation added = new Expectation(request("/three")).withId("three").thenRespond(response().withBody("three"));
        // a reload of the same source: "one" is not dropped as missing from it, though its new version was rejected
        List<Expectation> unbuildable = requestMatchers.update(new Expectation[]{secondChanged, rejected, added}, API);

        assertThat(unbuildable, contains(sameInstance(rejected)));
        assertThat(requestMatchers.retrieveActiveExpectations(null), containsInAnyOrder(first, secondChanged, added));
        assertThat(requestMatchers.httpRequestMatchers.getByKey("one").orElse(null), sameInstance(firstMatcher));
        assertThat(firstMatcher.getExpectation(), sameInstance(first));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(first));
        assertThat(requestMatchers.firstMatchingExpectation(request("/two")), nullValue());
        assertThat(requestMatchers.firstMatchingExpectation(request("/two-changed")), is(secondChanged));
        assertThat(requestMatchers.firstMatchingExpectation(request("/three")), is(added));
        if (stateBackend != null) {
            assertThat(backendExpectation("one"), is(first));
            assertThat(backendExpectation("two"), is(secondChanged));
            assertThat(backendExpectation("three"), is(added));
        }
    }

    @Test
    public void rejectedNewEntryOfABatchAppliedAfterAnUpsertIsNotAdded() {
        Expectation existing = new Expectation(request("/two")).withId("two").thenRespond(response().withBody("two"));
        requestMatchers.add(existing, API);
        Expectation changedExisting = new Expectation(request("/two-changed")).withId("two").thenRespond(response().withBody("two-changed"));
        Expectation newIdWithUnreadableSpec = new Expectation(openAPI(UNREADABLE_SPEC, "listPets")).withId("new").thenRespond(response().withBody("new"));

        List<Expectation> unbuildable = requestMatchers.update(new Expectation[]{changedExisting, newIdWithUnreadableSpec}, API);

        assertThat(unbuildable, contains(sameInstance(newIdWithUnreadableSpec)));
        assertThat(requestMatchers.retrieveActiveExpectations(null), contains(changedExisting));
        assertThat(requestMatchers.httpRequestMatchers.getByKey("new").isPresent(), is(false));
        assertThat(requestMatchers.httpRequestMatchers.size(), is(1));
        assertThat(requestMatchers.firstMatchingExpectation(request("/two-changed")), is(changedExisting));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), nullValue());
        if (stateBackend != null) {
            assertThat(backendExpectation("two"), is(changedExisting));
            assertThat(stateBackend.expectations().get("new").isPresent(), is(false));
            assertThat(stateBackend.expectations().size(), is(1));
        }
    }

    @Test
    public void reclaimQueuedForAReplacedMatcherKeepsTheReplacement() {
        // a lazy removal is queued for an exhausted matcher, then a type-changing upsert with a new priority replaces it
        HttpRequestMatcher exhausted = exhaustAndQueueReclaim();
        Expectation replacement = new Expectation(openAPI(PETSTORE, "listPets"), Times.unlimited(), TimeToLive.unlimited(), 5).withId("one").thenRespond(response().withBody("replacement"));
        requestMatchers.add(replacement, API);
        assertThat(requestMatchers.httpRequestMatchers.getByKey("one").orElse(null), not(sameInstance(exhausted)));

        queuedRemoval.run();

        assertThat(requestMatchers.retrieveActiveExpectations(null), contains(replacement));
        assertThat(requestMatchers.httpRequestMatchers.size(), is(1));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(replacement));
        if (stateBackend != null) {
            assertThat(backendExpectation("one"), is(replacement));
        }
    }

    @Test
    public void reclaimQueuedForAMatcherReArmedInPlaceKeepsIt() {
        HttpRequestMatcher exhausted = exhaustAndQueueReclaim();
        Expectation reArmed = new Expectation(request("/a")).withId("one").thenRespond(response().withBody("re-armed"));
        requestMatchers.add(reArmed, API);
        assertThat(requestMatchers.httpRequestMatchers.getByKey("one").orElse(null), sameInstance(exhausted));

        queuedRemoval.run();

        assertThat(requestMatchers.retrieveActiveExpectations(null), contains(reArmed));
        assertThat(requestMatchers.firstMatchingExpectation(request("/a")), is(reArmed));
        if (stateBackend != null) {
            assertThat(backendExpectation("one"), is(reArmed));
        }
    }

    private HttpRequestMatcher exhaustAndQueueReclaim() {
        Expectation once = new Expectation(request("/a"), Times.once(), TimeToLive.unlimited(), 0).withId("one").thenRespond(response().withBody("once"));
        requestMatchers.add(once, API);
        HttpRequestMatcher matcher = requestMatchers.httpRequestMatchers.getByKey("one").orElseThrow();
        assertThat(requestMatchers.firstMatchingExpectation(request("/a")), is(once));
        matcher.setResponseInProgress(false);
        // the next scan finds the matcher used up (fleet-wide, when clustered) and queues its removal on the mock scheduler
        assertThat(requestMatchers.firstMatchingExpectation(request("/a")), nullValue());
        ArgumentCaptor<Runnable> queued = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).submit(queued.capture());
        queuedRemoval = queued.getValue();
        return matcher;
    }

    private Expectation backendExpectation(String id) {
        return stateBackend.expectations().get(id).map(entry -> entry.getValue().getExpectation()).orElse(null);
    }

    @Test
    public void remoteUpdateWhoseMatcherIsRejectedKeepsTheLocalExpectation() {
        org.junit.Assume.assumeTrue("only the clustered backend reconciles remote writes", backend.equals("clustered"));
        Expectation existing = openApiExpectation(PETSTORE, "original");
        requestMatchers.add(existing, API);
        HttpRequestMatcher matcherBefore = requestMatchers.httpRequestMatchers.getByKey("one").orElseThrow();
        Expectation other = new Expectation(request("/other")).withId("other").thenRespond(response().withBody("other"));

        // a peer's write this node cannot build a matcher for, then a peer's write it can
        stateBackend.expectations().put("one", new ExpectationEntry(openApiExpectation(UNREADABLE_SPEC, "replacement").withCreated(existing.getCreated())));
        stateBackend.expectations().put("other", new ExpectationEntry(other));
        requestMatchers.reconcileFromBackend();

        assertThat(requestMatchers.httpRequestMatchers.getByKey("one").orElse(null), sameInstance(matcherBefore));
        assertThat(matcherBefore.getExpectation(), sameInstance(existing));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(existing));
        assertThat(requestMatchers.firstMatchingExpectation(request("/other")), is(other));
    }

    @Test
    public void remoteAddWhoseMatcherIsRejectedDoesNotStopLaterReconciles() {
        org.junit.Assume.assumeTrue("only the clustered backend reconciles remote writes", backend.equals("clustered"));
        Expectation other = new Expectation(request("/other")).withId("other").thenRespond(response().withBody("other"));

        // a peer adds an expectation this node cannot build a matcher for, and one it can
        stateBackend.expectations().put("bad", new ExpectationEntry(new Expectation(openAPI(UNREADABLE_SPEC, "listPets")).withId("bad").thenRespond(response().withBody("bad"))));
        stateBackend.expectations().put("other", new ExpectationEntry(other));
        requestMatchers.reconcileFromBackend();

        assertThat(requestMatchers.httpRequestMatchers.getByKey("bad").isPresent(), is(false));
        assertThat(requestMatchers.firstMatchingExpectation(request("/other")), is(other));
        assertThat(skippedBadWarnings(), is(1L));

        // later peer writes are still picked up, without rebuilding (and warning about) "bad" again
        Expectation later = new Expectation(request("/later")).withId("later").thenRespond(response().withBody("later"));
        stateBackend.expectations().put("later", new ExpectationEntry(later));
        requestMatchers.reconcileFromBackend();
        assertThat(requestMatchers.firstMatchingExpectation(request("/later")), is(later));
        assertThat(skippedBadWarnings(), is(1L));

        // and once a peer writes a version of "bad" this node can build, it is served
        Expectation fixed = new Expectation(openAPI(PETSTORE, "listPets")).withId("bad").thenRespond(response().withBody("fixed"));
        stateBackend.expectations().put("bad", new ExpectationEntry(fixed));
        requestMatchers.reconcileFromBackend();
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(fixed));
        assertThat(stateBackend.expectations().size(), is(3));
    }

    @Test
    public void peerVersionThatCouldNotBeBuiltIsRetriedAfterItsBackoffAndWarnedAboutOnce() throws Exception {
        org.junit.Assume.assumeTrue("only the clustered backend reconciles remote writes", backend.equals("clustered"));
        requestMatchers.unbuildablePeerRetryMillis = 0;
        java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("peerSpecReadableLater");
        java.nio.file.Path addSpec = directory.resolve("add.json");
        java.nio.file.Path updateSpec = directory.resolve("update.json");
        Expectation local = new Expectation(request("/local")).withId("updated").thenRespond(response().withBody("local"));
        requestMatchers.add(local, API);
        Expectation added = new Expectation(openAPI("file:" + addSpec, "listPets")).withId("bad").thenRespond(response().withBody("added"));
        Expectation updated = new Expectation(openAPI("file:" + updateSpec, "showPetById")).withId("updated").thenRespond(response().withBody("updated")).withCreated(local.getCreated());
        stateBackend.expectations().put("bad", new ExpectationEntry(added));
        stateBackend.expectations().put("updated", new ExpectationEntry(updated));

        // the specs can't be read yet: retried on each reconcile once the (zero) backoff passes, warned about once
        requestMatchers.reconcileFromBackend();
        requestMatchers.reconcileFromBackend();
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), nullValue());
        assertThat(requestMatchers.firstMatchingExpectation(request("/local")), is(local));
        assertThat(skippedBadWarnings(), is(1L));
        assertThat(warnings.stream().filter(message -> message.startsWith("kept the previous version of expectation") && message.contains("updated")).count(), is(1L));

        // the specs become readable, with no new write from the peer
        try (java.io.InputStream petstore = RequestMatchersRejectedUpsertTest.class.getClassLoader().getResourceAsStream(PETSTORE)) {
            java.nio.file.Files.copy(petstore, addSpec);
        }
        try (java.io.InputStream petstore = RequestMatchersRejectedUpsertTest.class.getClassLoader().getResourceAsStream(PETSTORE)) {
            java.nio.file.Files.copy(petstore, updateSpec);
        }
        requestMatchers.reconcileFromBackend();

        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(added));
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets/1").withMethod("GET").withHeader("X-Request-ID", "6fa2c1d8-4c1e-4b9a-9d0e-3f1f1a2b3c4d")), is(updated));
        assertThat(requestMatchers.firstMatchingExpectation(request("/local")), nullValue());
        java.nio.file.Files.delete(addSpec);
        java.nio.file.Files.delete(updateSpec);
        java.nio.file.Files.delete(directory);
    }

    @Test
    public void peerVersionThatCouldNotBeBuiltIsNotRebuiltBeforeItsBackoffUnlessThePeerWritesItAgain() throws Exception {
        org.junit.Assume.assumeTrue("only the clustered backend reconciles remote writes", backend.equals("clustered"));
        java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("peerSpecBackoff");
        java.nio.file.Path spec = directory.resolve("spec.json");
        Expectation added = new Expectation(openAPI("file:" + spec, "listPets")).withId("bad").thenRespond(response().withBody("added"));
        stateBackend.expectations().put("bad", new ExpectationEntry(added));
        requestMatchers.reconcileFromBackend();
        try (java.io.InputStream petstore = RequestMatchersRejectedUpsertTest.class.getClassLoader().getResourceAsStream(PETSTORE)) {
            java.nio.file.Files.copy(petstore, spec);
        }

        // within the (10 second) backoff the same version is not rebuilt
        requestMatchers.reconcileFromBackend();
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), nullValue());

        // the same expectation written again is a new version, so it is built straight away
        stateBackend.expectations().put("bad", new ExpectationEntry(added));
        requestMatchers.reconcileFromBackend();
        assertThat(requestMatchers.firstMatchingExpectation(request("/v1/pets").withMethod("GET")), is(added));
        assertThat(skippedBadWarnings(), is(1L));
        java.nio.file.Files.delete(spec);
        java.nio.file.Files.delete(directory);
    }

    private long skippedBadWarnings() {
        return warnings.stream().filter(message -> message.startsWith("skipped expectation") && message.contains("bad")).count();
    }
}
