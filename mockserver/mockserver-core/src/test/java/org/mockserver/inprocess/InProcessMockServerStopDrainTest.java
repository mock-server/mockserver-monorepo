package org.mockserver.inprocess;

import org.junit.Test;
import org.mockserver.echo.http.EchoServer;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Delay.milliseconds;
import static org.mockserver.model.HttpForward.forward;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * As the Netty server's stop does, close() waits for the requests still being handled, so a forward still in flight
 * is recorded in the persisted recorded-expectations file.
 */
public class InProcessMockServerStopDrainTest {

    @Test
    public void shouldRecordAForwardStillInFlightWhenClosed() throws Exception {
        Path recorded = Files.createTempFile("in-process-recorded-expectations", ".json");
        EchoServer echoServer = new EchoServer(false);
        try {
            InProcessMockServer server = new InProcessMockServer(configuration()
                .persistRecordedExpectations(true)
                .persistedRecordedExpectationsPath(recorded.toString())
                .stopDrainMillis(30_000L));
            CompletableFuture<HttpResponse> response;
            try {
                server.upsert(new Expectation(request().withPath("/in-flight-forward"))
                    .thenForward(forward().withHost("127.0.0.1").withPort(echoServer.getPort()).withDelay(milliseconds(1_000))));

                // when - closed while the forward is still waiting out its delay
                response = server.handleAsync(request().withPath("/in-flight-forward"));
            } finally {
                server.close();
            }

            // then - close waited for it, and the stop's final write recorded it
            assertThat(response.get(5, SECONDS).getStatusCode(), is(200));
            assertThat(new String(Files.readAllBytes(recorded), UTF_8), containsString("/in-flight-forward"));
        } finally {
            echoServer.stop();
            Files.deleteIfExists(recorded);
        }
    }

    @Test
    public void shouldNotWaitForTheRequestWhoseOwnResponseCallbackCloses() throws Exception {
        InProcessMockServer server = new InProcessMockServer(configuration().stopDrainMillis(60_000L));
        CountDownLatch closed = new CountDownLatch(1);
        try {
            server.upsert(new Expectation(request().withPath("/delayed")).thenRespond(response().withDelay(milliseconds(500))));

            // when - a callback on the response closes the server
            server.handleAsync(request().withPath("/delayed")).thenRun(() -> {
                server.close();
                closed.countDown();
            });

            // then - the drain is not waiting for the very request whose callback is closing it
            assertThat(closed.await(20, SECONDS), is(true));
        } finally {
            server.close();
        }
    }
}
