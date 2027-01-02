package org.mockserver.netty.integration;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket.Frame;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket.Response;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.CALLBACK_PATH;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReplyOfLength;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.correlationId;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.CLOSE;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.TEXT;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A request waiting on an object callback is answered as soon as the callback client it waits on is gone, however
 * its callback WebSocket closed: 502 CALLBACK_FAILED for a response callback, a forward callback or its response override.
 */
public class CallbackClientGoneIntegrationTest {

    private static final int LIMIT = 64 * 1024;

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;

    private final List<Socket> opened = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration().logLevel("WARN").startupWarmup(false).maxControlPlaneWebSocketMessageSize(LIMIT).maxFutureTimeoutInMillis(120_000L), 0);
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    @After
    public void closeSockets() throws IOException {
        for (Socket socket : opened) {
            socket.close();
        }
    }

    @Test
    public void shouldAnswerAWaitingResponseCallbackWith502WhenItsClientClosesTheCallbackWebSocket() throws Exception {
        String clientId = UUID.randomUUID().toString();
        RawWebSocket callbackClient = registered(clientId);
        mockServerClient.upsert(new Expectation(request().withPath("/response-" + clientId)).thenRespond(new HttpObjectCallback().withClientId(clientId)));

        CompletableFuture<Integer> status = send("/response-" + clientId);
        assertThat(callbackClient.read().opcode(), is(TEXT));
        callbackClient.sendClose(1000, "done");

        assertThat(status.get(30, TimeUnit.SECONDS), is(502));
    }

    @Test
    public void shouldAnswerAWaitingResponseCallbackWith502WhenItsCallbackWebSocketIsClosedWith1009() throws Exception {
        String clientId = UUID.randomUUID().toString();
        RawWebSocket callbackClient = registered(clientId);
        mockServerClient.upsert(new Expectation(request().withPath("/over-" + clientId)).thenRespond(new HttpObjectCallback().withClientId(clientId)));

        CompletableFuture<Integer> status = send("/over-" + clientId);
        Frame callbackRequest = callbackClient.read();
        callbackClient.send(true, TEXT, callbackReplyOfLength(correlationId(callbackRequest.text()), LIMIT + 1));
        Frame close = callbackClient.read();
        while (close != null && close.opcode() == TEXT) {
            close = callbackClient.read();
        }
        assertThat(close != null && close.opcode() == CLOSE, is(true));

        assertThat(status.get(30, TimeUnit.SECONDS), is(502));
    }

    @Test
    public void shouldAnswerAWaitingForwardCallbackWith502WhenItsClientClosesTheCallbackWebSocket() throws Exception {
        String clientId = UUID.randomUUID().toString();
        RawWebSocket callbackClient = registered(clientId);
        mockServerClient.upsert(new Expectation(request().withPath("/forward-" + clientId)).thenForward(new HttpObjectCallback().withClientId(clientId)));

        CompletableFuture<Integer> status = send("/forward-" + clientId);
        assertThat(callbackClient.read().opcode(), is(TEXT));
        callbackClient.sendClose(1000, "done");

        assertThat(status.get(30, TimeUnit.SECONDS), is(502));
    }

    @Test
    public void shouldAnswerAWaitingResponseOverrideWith502WhenItsClientClosesTheCallbackWebSocket() throws Exception {
        String clientId = UUID.randomUUID().toString();
        RawWebSocket callbackClient = registered(clientId);
        mockServerClient.when(request().withPath("/upstream-" + clientId)).respond(response().withStatusCode(200));
        mockServerClient.upsert(new Expectation(request().withPath("/override-" + clientId)).thenForward(new HttpObjectCallback().withClientId(clientId).withResponseCallback(true)));

        CompletableFuture<Integer> status = send("/override-" + clientId);
        Frame forwardRequest = callbackClient.read();
        callbackClient.send(true, TEXT, forwardTo("/upstream-" + clientId, correlationId(forwardRequest.text())).getBytes(StandardCharsets.UTF_8));
        // the forwarded request and its response, sent for the client to override
        assertThat(callbackClient.read().opcode(), is(TEXT));
        callbackClient.sendClose(1000, "done");

        assertThat(status.get(30, TimeUnit.SECONDS), is(502));
    }

    private static String forwardTo(String path, String correlationId) {
        return "{\"type\":\"org.mockserver.model.HttpRequest\",\"value\":\"{\\\"path\\\":\\\"" + path + "\\\","
            + "\\\"headers\\\":{\\\"Host\\\":[\\\"127.0.0.1:" + mockServer.getLocalPort() + "\\\"],"
            + "\\\"WebSocketCorrelationId\\\":[\\\"" + correlationId + "\\\"]}}\"}";
    }

    private RawWebSocket registered(String clientId) throws Exception {
        Socket socket = RawWebSocket.connect(mockServer.getLocalPort());
        opened.add(socket);
        Response response = RawWebSocket.upgrade(socket, "127.0.0.1:" + mockServer.getLocalPort(), CALLBACK_PATH, "X-CLIENT-REGISTRATION-ID: " + clientId);
        assertThat(response.toString(), response.status, is(101));
        RawWebSocket webSocket = new RawWebSocket(socket, true);
        // the registration message carrying the client id
        webSocket.read();
        return webSocket;
    }

    private CompletableFuture<Integer> send(String path) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mockServer.getLocalPort() + path).openConnection();
                connection.setReadTimeout(60_000);
                return connection.getResponseCode();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }
}
