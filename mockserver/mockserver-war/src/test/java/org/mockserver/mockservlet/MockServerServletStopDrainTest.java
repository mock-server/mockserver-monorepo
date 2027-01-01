package org.mockserver.mockservlet;

import org.junit.Test;
import org.mockserver.echo.http.EchoServer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * As the Netty server's stop does, destroy() waits for the requests still being served, so a forward still in flight
 * is recorded in the persisted recorded-expectations file, even when the container stops the servlet without waiting.
 */
public class MockServerServletStopDrainTest {

    @Test
    public void shouldRecordAForwardStillInFlightWhenDestroyed() throws Exception {
        Path recorded = Files.createTempFile("war-recorded-expectations", ".json");
        EchoServer echoServer = new EchoServer(false);
        MockServerServlet servlet = new MockServerServlet(configuration()
            .persistRecordedExpectations(true)
            .persistedRecordedExpectationsPath(recorded.toString())
            .stopDrainMillis(30_000L));
        MockHttpServletResponse forwarded = new MockHttpServletResponse();
        boolean destroyed = false;
        // built here, so the serving thread's first step is service(), which counts the request before it can park
        MockHttpServletRequest inFlight = request("GET", "/in-flight-forward", "");
        Thread serving = new Thread(() -> servlet.service(inFlight, forwarded), "serving");
        try {
            MockHttpServletResponse created = new MockHttpServletResponse();
            servlet.service(request("PUT", "/mockserver/expectation",
                "{ \"httpRequest\": { \"path\": \"/in-flight-forward\" }, \"httpForward\": { \"host\": \"127.0.0.1\", \"port\": " + echoServer.getPort()
                    + ", \"delay\": { \"timeUnit\": \"MILLISECONDS\", \"value\": 1000 } } }"), created);
            assertThat(created.getStatus(), is(201));

            // when - destroyed while the forward is still waiting out its delay
            serving.start();
            awaitParked(serving);
            servlet.destroy();
            destroyed = true;
            serving.join(TimeUnit.SECONDS.toMillis(30));

            // then - destroy waited for it, and the stop's final write recorded it
            assertThat(serving.isAlive(), is(false));
            assertThat(forwarded.getStatus(), is(200));
            assertThat(new String(Files.readAllBytes(recorded), UTF_8), containsString("/in-flight-forward"));
        } finally {
            serving.join(TimeUnit.SECONDS.toMillis(30));
            if (!destroyed) {
                servlet.destroy();
            }
            echoServer.stop();
            Files.deleteIfExists(recorded);
        }
    }

    private static void awaitParked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError(thread.getName() + " never parked, it is " + thread.getState());
            }
            Thread.onSpinWait();
        }
    }

    private static MockHttpServletRequest request(String method, String path, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContent(body.getBytes(UTF_8));
        return request;
    }
}
