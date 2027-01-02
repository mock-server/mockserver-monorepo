package org.mockserver.async;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.Headers;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * Tests for {@link AsyncApiControlPlaneRegistry} — the SPI holder in core
 * that delegates to the optional mockserver-async implementation.
 */
public class AsyncApiControlPlaneRegistryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @After
    public void tearDown() {
        // Restore singleton to unregistered state for test isolation.
        // In production, register() is called once at startup and never cleared.
        AsyncApiControlPlaneRegistry.getInstance().register(null);
    }

    @Test
    public void shouldReturnNotAvailableWhenNoImplRegistered() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();
        assertThat(registry.isAvailable(), is(false));

        JsonNode loadResult = registry.load("{\"test\":true}");
        assertThat(loadResult.get("error").asText(), containsString("not available"));

        JsonNode statusResult = registry.status();
        assertThat(statusResult.get("error").asText(), containsString("not available"));

        String verifyResult = registry.verify("{\"channel\":\"test\"}");
        assertThat(verifyResult, is(notNullValue()));
        assertThat(verifyResult, containsString("not available"));
    }

    @Test
    public void shouldDelegateWhenImplRegistered() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();

        // Register a simple stub implementation
        registry.register(new AsyncApiControlPlane() {
            @Override
            public JsonNode load(String requestBody) {
                return MAPPER.createObjectNode().put("loaded", true);
            }

            @Override
            public JsonNode status() {
                return MAPPER.createObjectNode().put("status", "ok");
            }

            @Override
            public void reset() {
                // no-op
            }

            @Override
            public String verify(String verificationJson) {
                // Simulate: pass when channel is "ok", fail otherwise
                return verificationJson.contains("\"ok\"") ? null : "verification failed";
            }

            @Override
            public String generateHttpExpectations(String requestBody) {
                return "[{\"httpRequest\":{\"path\":\"/" + requestBody + "\"}}]";
            }
        });

        assertThat(registry.isAvailable(), is(true));

        JsonNode loadResult = registry.load("{}");
        assertThat(loadResult.get("loaded").asBoolean(), is(true));

        JsonNode statusResult = registry.status();
        assertThat(statusResult.get("status").asText(), is("ok"));

        // Verify delegates correctly
        assertThat(registry.verify("{\"channel\":\"ok\"}"), is(nullValue()));
        assertThat(registry.verify("{\"channel\":\"fail\"}"), is("verification failed"));

        // generateHttpExpectations delegates correctly
        assertThat(registry.generateHttpExpectations("channel"), is("[{\"httpRequest\":{\"path\":\"/channel\"}}]"));
    }

    /**
     * The not-available message IS the user experience of an opt-in feature: a caller who asked for
     * AsyncAPI mocking without the module needs to learn how to get it, not merely that they lack it.
     * Naming the missing module alone leaves them to guess the coordinates and, in a container, where
     * to put the jar. Pinned here because nothing else would fail if the actionable half were edited
     * away, leaving a message that is still technically true and no longer useful.
     */
    @Test
    public void notAvailableMessageTellsTheUserHowToEnableIt() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();

        String message = registry.verify("{}");

        assertThat("must name the artifact to add, not just the module that is missing",
            message, containsString("mockserver-async"));
        assertThat("must name the group so the coordinates are complete",
            message, containsString("org.mock-server"));
        assertThat("must say where the version comes from, or the user has to guess it",
            message, containsString("mockserver-bom"));
        assertThat("must tell a container user where to put the jar - /libs is already on the "
                + "classpath in every image variant",
            message, containsString("/libs"));
    }

    /**
     * Four entry points report the same absence, and a caller who hits any one of them needs the
     * same instructions. They are only as consistent as the single constant behind them, so pin
     * that they stay identical rather than trusting that a later edit touches all four.
     */
    @Test
    public void everyEntryPointReportsTheSameNotAvailableMessage() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();
        String expected = registry.verify("{}");

        assertThat(registry.load("{}").get("error").asText(), is(expected));
        assertThat(registry.status().get("error").asText(), is(expected));
        try {
            registry.generateHttpExpectations("{}");
            throw new AssertionError("expected IllegalStateException when no implementation registered");
        } catch (IllegalStateException e) {
            assertThat(e.getMessage(), is(expected));
        }
    }

    /**
     * A load can wait for its brokers, for example while a Kafka broker is asked which topics it has, so it must not
     * hold the event-loop thread that received it: the next request on that thread is answered meanwhile.
     */
    @Test(timeout = 60_000)
    public void shouldAnswerTheNextRequestOnTheSameEventLoopWhileAnAsyncApiLoadWaits() throws Exception {
        assertTheNextRequestOnTheSameEventLoopIsAnsweredWhileALoadWaits("/mockserver/asyncapi", "/mockserver/asyncapi");
    }

    /**
     * The bare {@code /asyncapi} alias is the same route, so its load must not hold the event loop either.
     */
    @Test(timeout = 60_000)
    public void shouldAnswerTheNextRequestOnTheSameEventLoopWhileAnAsyncApiLoadThroughTheBareAliasWaits() throws Exception {
        assertTheNextRequestOnTheSameEventLoopIsAnsweredWhileALoadWaits("/asyncapi", "/asyncapi");
    }

    private void assertTheNextRequestOnTheSameEventLoopIsAnsweredWhileALoadWaits(String loadPath, String statusPath) throws Exception {
        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch finishLoad = new CountDownLatch(1);
        AsyncApiControlPlaneRegistry.getInstance().register(new AsyncApiControlPlane() {
            @Override
            public JsonNode load(String requestBody) {
                loading.countDown();
                try {
                    finishLoad.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return MAPPER.createObjectNode().put("loaded", true);
            }

            @Override
            public JsonNode status() {
                return MAPPER.createObjectNode().put("loaded", false);
            }

            @Override
            public void reset() {
            }

            @Override
            public String verify(String verificationJson) {
                return null;
            }

            @Override
            public String generateHttpExpectations(String requestBody) {
                return "[]";
            }
        });
        Configuration configuration = configuration();
        MockServerLogger mockServerLogger = new MockServerLogger(configuration, AsyncApiControlPlaneRegistryTest.class);
        Scheduler scheduler = new Scheduler(configuration, mockServerLogger);
        HttpState httpState = new HttpState(configuration, mockServerLogger, scheduler);
        ExecutorService eventLoop = Executors.newSingleThreadExecutor();
        try {
            RecordingResponseWriter loadResponse = new RecordingResponseWriter();
            Future<Boolean> loadHandled = eventLoop.submit(() -> httpState.handle(
                request(loadPath).withMethod("PUT").withBody("{\"spec\":{}}"), loadResponse, false));
            assertThat("the load reached the control plane", loading.await(10, TimeUnit.SECONDS), is(true));

            RecordingResponseWriter statusResponse = new RecordingResponseWriter();
            eventLoop.submit(() -> httpState.handle(request(statusPath).withMethod("GET"), statusResponse, false));
            HttpResponse status = statusResponse.response.get(5, TimeUnit.SECONDS);
            assertThat(status.getStatusCode(), is(200));
            assertThat("the load is still waiting", loadResponse.response.isDone(), is(false));
            assertThat(loadHandled.get(5, TimeUnit.SECONDS), is(true));

            finishLoad.countDown();
            HttpResponse loaded = loadResponse.response.get(10, TimeUnit.SECONDS);
            assertThat(loaded.getStatusCode(), is(201));
            assertThat(MAPPER.readTree(loaded.getBodyAsString()).get("loaded").asBoolean(), is(true));
        } finally {
            finishLoad.countDown();
            eventLoop.shutdownNow();
            httpState.stop();
            scheduler.shutdown();
        }
    }

    /**
     * The bare {@code /asyncapi} alias loads on the scheduler, as {@code /mockserver/asyncapi} does, and answers each
     * outcome with the same status, body and CORS headers.
     */
    @Test(timeout = 60_000)
    public void shouldLoadThroughTheBareAliasOffTheEventLoopAndAnswerAsTheMainPathDoes() throws Exception {
        List<Thread> loadThreads = new CopyOnWriteArrayList<>();
        AsyncApiControlPlaneRegistry.getInstance().register(new AsyncApiControlPlane() {
            @Override
            public JsonNode load(String requestBody) {
                loadThreads.add(Thread.currentThread());
                if (requestBody.contains("invalid")) {
                    throw new IllegalArgumentException("no channels");
                }
                if (requestBody.contains("broken")) {
                    throw new IllegalStateException("broker gone");
                }
                return MAPPER.createObjectNode().put("loaded", true);
            }

            @Override
            public JsonNode status() {
                return MAPPER.createObjectNode().put("loaded", false);
            }

            @Override
            public void reset() {
            }

            @Override
            public String verify(String verificationJson) {
                return null;
            }

            @Override
            public String generateHttpExpectations(String requestBody) {
                return "[]";
            }
        });
        Configuration configuration = configuration();
        MockServerLogger mockServerLogger = new MockServerLogger(configuration, AsyncApiControlPlaneRegistryTest.class);
        Scheduler scheduler = new Scheduler(configuration, mockServerLogger);
        HttpState httpState = new HttpState(configuration, mockServerLogger, scheduler);
        ExecutorService eventLoop = Executors.newSingleThreadExecutor();
        try {
            Thread eventLoopThread = eventLoop.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            Map<String, Integer> expectedStatus = new LinkedHashMap<>();
            expectedStatus.put("{\"spec\":{}}", 201);
            expectedStatus.put("{\"spec\":\"invalid\"}", 400);
            expectedStatus.put("{\"spec\":\"broken\"}", 500);
            expectedStatus.put("", 400);

            for (Map.Entry<String, Integer> outcome : expectedStatus.entrySet()) {
                loadThreads.clear();
                HttpResponse main = putThroughTheEventLoop(httpState, eventLoop, "/mockserver/asyncapi", outcome.getKey());
                HttpResponse alias = putThroughTheEventLoop(httpState, eventLoop, "/asyncapi", outcome.getKey());

                assertThat("status for body " + outcome.getKey(), alias.getStatusCode(), is(outcome.getValue()));
                assertThat("status for body " + outcome.getKey(), main.getStatusCode(), is(outcome.getValue()));
                assertThat("body for body " + outcome.getKey(), withoutCorrelationId(alias.getBodyAsString()), is(withoutCorrelationId(main.getBodyAsString())));
                assertThat("headers for body " + outcome.getKey(), withoutDeprecationNotice(alias), is(main.getHeaders()));
                assertThat(alias.getFirstHeader("deprecated"), containsString("use \"/mockserver/asyncapi\" instead"));
                assertThat(alias.getFirstHeader("Access-Control-Allow-Origin"), is("http://localhost:3000"));
                for (Thread loadThread : loadThreads) {
                    assertThat("each load runs off the event loop", loadThread, is(not(eventLoopThread)));
                }
                assertThat("both paths reached the control plane", loadThreads, hasSize(outcome.getKey().isEmpty() ? 0 : 2));
            }

            AsyncApiControlPlaneRegistry.getInstance().register(null);
            HttpResponse main = putThroughTheEventLoop(httpState, eventLoop, "/mockserver/asyncapi", "{\"spec\":{}}");
            HttpResponse alias = putThroughTheEventLoop(httpState, eventLoop, "/asyncapi", "{\"spec\":{}}");
            assertThat(alias.getStatusCode(), is(501));
            assertThat(alias.getBodyAsString(), is(main.getBodyAsString()));
            assertThat(withoutDeprecationNotice(alias), is(main.getHeaders()));
        } finally {
            eventLoop.shutdownNow();
            httpState.stop();
            scheduler.shutdown();
        }
    }

    // each unexpected failure is logged under its own correlation id
    private static String withoutCorrelationId(String body) {
        return body.replaceAll("correlation id: [0-9a-f-]{36}", "correlation id: <id>")
            .replaceAll("(\"correlationId\"\\s*:\\s*\")[0-9a-f-]{36}\"", "$1<id>\"");
    }

    // the alias's only extra header is the notice that names the main path
    private static Headers withoutDeprecationNotice(HttpResponse response) {
        return response.clone().removeHeader("deprecated").getHeaders();
    }

    private static HttpResponse putThroughTheEventLoop(HttpState httpState, ExecutorService eventLoop, String path, String body) throws Exception {
        HttpRequest put = request(path).withMethod("PUT")
            .withHeader("Origin", "http://localhost:3000")
            .withHeader("Host", "localhost:1080")
            .withBody(body);
        RecordingResponseWriter responseWriter = new RecordingResponseWriter();
        assertThat(eventLoop.submit(() -> httpState.handle(put, responseWriter, false)).get(5, TimeUnit.SECONDS), is(true));
        return responseWriter.response.get(10, TimeUnit.SECONDS);
    }

    private static class RecordingResponseWriter extends ResponseWriter {
        final CompletableFuture<HttpResponse> response = new CompletableFuture<>();

        RecordingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response.complete(response);
        }
    }

    @Test(expected = IllegalStateException.class)
    public void shouldThrowGeneratingHttpExpectationsWhenNoImpl() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();
        registry.generateHttpExpectations("{}");
    }

    @Test
    public void shouldResetSafelyWhenNoImpl() {
        AsyncApiControlPlaneRegistry registry = new AsyncApiControlPlaneRegistry();
        // Should not throw
        registry.reset();
    }
}
