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
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.CALLBACK_PATH;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.DASHBOARD_PATH;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReply;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReplyBodyLength;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReplyOfLength;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.correlationId;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.dashboardFilterOfLength;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.BINARY;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.CLOSE;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.CONTINUATION;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.PING;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.PONG;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.TEXT;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * The callback and dashboard WebSockets at their default limits (maxControlPlaneWebSocketMessageSize for the callback
 * WebSocket, 1 MiB for the dashboard's): a message a client sends in fragments is joined before it is read, one as
 * large as the limit is read, a frame over the limit closes the WebSocket with 1009, a binary frame, which neither
 * reads, closes it with 1003, and a client that goes part way through a message is not logged as a fault.
 */
public class ControlPlaneWebSocketMessageIntegrationTest {

    private static final int DEFAULT_LIMIT = 16 * 1024 * 1024;
    private static final int DASHBOARD_LIMIT = 1024 * 1024;

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;

    private final List<Socket> opened = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration().logLevel("WARN").startupWarmup(false), 0);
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

    private RawWebSocket upgraded(String path, String... headers) throws Exception {
        Socket socket = RawWebSocket.connect(mockServer.getLocalPort());
        opened.add(socket);
        Response response = RawWebSocket.upgrade(socket, "127.0.0.1:" + mockServer.getLocalPort(), path, headers);
        assertThat(response.toString(), response.status, is(101));
        return new RawWebSocket(socket, true);
    }

    @Test
    public void shouldJoinACallbackReplySentInFragments() throws Exception {
        String clientId = UUID.randomUUID().toString();
        try (RawWebSocket callbackClient = upgraded(CALLBACK_PATH, "X-CLIENT-REGISTRATION-ID: " + clientId)) {
            assertThat(callbackClient.read().text(), containsString(clientId));
            mockServerClient.upsert(new Expectation(request().withPath("/fragmented-callback-reply"))
                .thenRespond(new HttpObjectCallback().withClientId(clientId)));

            CompletableFuture<String> httpResponse = CompletableFuture.supplyAsync(() -> get("/fragmented-callback-reply"));
            Frame callbackRequest = callbackClient.read();
            String correlationId = correlationId(callbackRequest.text());
            assertThat(callbackRequest.text(), correlationId, not(nullValue()));

            String reply = callbackReply(correlationId, "joined reply");
            int middle = reply.length() / 2;
            callbackClient.send(false, TEXT, reply.substring(0, middle).getBytes(StandardCharsets.UTF_8));
            callbackClient.send(true, CONTINUATION, reply.substring(middle).getBytes(StandardCharsets.UTF_8));

            assertThat(httpResponse.get(15, TimeUnit.SECONDS), is("201 joined reply"));
        }
    }

    @Test
    public void shouldJoinACallbackReplyAsLargeAsTheDefaultLimitSentInFragments() throws Exception {
        String clientId = UUID.randomUUID().toString();
        try (RawWebSocket callbackClient = upgraded(CALLBACK_PATH, "X-CLIENT-REGISTRATION-ID: " + clientId)) {
            assertThat(callbackClient.read().text(), containsString(clientId));
            mockServerClient.upsert(new Expectation(request().withPath("/largest-callback-reply"))
                .thenRespond(new HttpObjectCallback().withClientId(clientId)));

            CompletableFuture<String> httpResponse = CompletableFuture.supplyAsync(() -> statusAndBodyLength("/largest-callback-reply"));
            String correlationId = correlationId(callbackClient.read().text());
            byte[] reply = callbackReplyOfLength(correlationId, DEFAULT_LIMIT);
            int quarter = reply.length / 4;
            for (int part = 0; part < 4; part++) {
                int end = part == 3 ? reply.length : (part + 1) * quarter;
                callbackClient.send(part == 3, part == 0 ? TEXT : CONTINUATION, Arrays.copyOfRange(reply, part * quarter, end));
            }

            assertThat(httpResponse.get(30, TimeUnit.SECONDS), is("201 " + callbackReplyBodyLength(correlationId, DEFAULT_LIMIT)));
        }
    }

    @Test
    public void shouldJoinADashboardFilterAsLargeAsItsLimitSentInFragments() throws Exception {
        try (RawWebSocket dashboard = upgraded(DASHBOARD_PATH)) {
            byte[] filter = dashboardFilterOfLength(DASHBOARD_LIMIT);
            int middle = filter.length / 2;
            dashboard.send(false, TEXT, Arrays.copyOfRange(filter, 0, middle));
            dashboard.send(true, CONTINUATION, Arrays.copyOfRange(filter, middle, filter.length));
            dashboard.send(true, PING, "still open".getBytes(StandardCharsets.UTF_8));

            assertThat(String.valueOf(nextFrameOtherThanText(dashboard)), is("PONG fin \"still open\""));
        }
    }

    @Test
    public void shouldNotLogAFaultWhenACallbackClientClosesPartWayThroughAMessage() throws Exception {
        try (RawWebSocket callbackClient = upgraded(CALLBACK_PATH)) {
            assertThat(callbackClient.read().opcode(), is(TEXT));
            callbackClient.send(false, TEXT, "{\"type\":".getBytes(StandardCharsets.UTF_8));
        }
        assertNoFaultLogged();
    }

    @Test
    public void shouldNotLogAFaultWhenADashboardClosesPartWayThroughAMessage() throws Exception {
        try (RawWebSocket dashboard = upgraded(DASHBOARD_PATH)) {
            dashboard.send(false, TEXT, "{\"path\":".getBytes(StandardCharsets.UTF_8));
        }
        assertNoFaultLogged();
    }

    @Test
    public void shouldJoinADashboardFilterSentInFragments() throws Exception {
        try (RawWebSocket dashboard = upgraded(DASHBOARD_PATH)) {
            dashboard.send(false, TEXT, "{\"path\":".getBytes(StandardCharsets.UTF_8));
            dashboard.send(true, CONTINUATION, "\"/some/path\"}".getBytes(StandardCharsets.UTF_8));
            dashboard.send(true, PING, "still open".getBytes(StandardCharsets.UTF_8));

            Frame frame = dashboard.read();
            while (frame != null && frame.opcode() == TEXT) {
                assertThat(frame.text(), not(containsString("\"error\"")));
                frame = dashboard.read();
            }
            assertThat(String.valueOf(frame), is("PONG fin \"still open\""));
        }
    }

    @Test
    public void shouldCloseTheCallbackWebSocketWith1009AFrameOverTheDefaultLimit() throws Exception {
        try (RawWebSocket callbackClient = upgraded(CALLBACK_PATH)) {
            assertThat(callbackClient.read().opcode(), is(TEXT));
            sendFrameHeaderOnly(callbackClient.socket(), 16L * 1024 * 1024 + 1);

            assertThat(callbackClient.read().describe(), is("CLOSE fin 1009 \"Max frame length of 16777216 has been exceeded.\""));
            assertThat(callbackClient.read(), is(nullValue()));
        }
    }

    @Test
    public void shouldCloseTheDashboardWebSocketWith1009AFrameOverTheDefaultLimit() throws Exception {
        try (RawWebSocket dashboard = upgraded(DASHBOARD_PATH)) {
            sendFrameHeaderOnly(dashboard.socket(), DASHBOARD_LIMIT + 1L);

            assertThat(String.valueOf(nextFrameOtherThanText(dashboard)), is("CLOSE fin 1009 \"Max frame length of 1048576 has been exceeded.\""));
            assertThat(dashboard.read(), is(nullValue()));
        }
    }

    @Test
    public void shouldCloseTheCallbackWebSocketWith1003ABinaryFrame() throws Exception {
        try (RawWebSocket callbackClient = upgraded(CALLBACK_PATH)) {
            assertThat(callbackClient.read().opcode(), is(TEXT));
            callbackClient.send(true, BINARY, new byte[]{1, 2, 3});

            Frame frame = callbackClient.read();
            assertThat(String.valueOf(frame), frame != null && frame.opcode() == CLOSE, is(true));
            assertThat(frame.closeCode(), is(1003));
        }
    }

    @Test
    public void shouldAnswerAPongOnTheDashboardWebSocketWithoutClosingIt() throws Exception {
        try (RawWebSocket dashboard = upgraded(DASHBOARD_PATH)) {
            dashboard.send(true, PONG, new byte[0]);
            dashboard.send(true, PING, "still open".getBytes(StandardCharsets.UTF_8));

            Frame frame = dashboard.read();
            while (frame != null && frame.opcode() == TEXT) {
                frame = dashboard.read();
            }
            assertThat(String.valueOf(frame), is("PONG fin \"still open\""));
        }
    }

    /** The dashboard pushes updates on its own, so they are skipped. */
    private static Frame nextFrameOtherThanText(RawWebSocket client) throws IOException {
        Frame frame = client.read();
        while (frame != null && frame.opcode() == TEXT) {
            frame = client.read();
        }
        return frame;
    }

    private static void assertNoFaultLogged() throws InterruptedException {
        for (int attempt = 0; attempt < 20; attempt++) {
            String logs = mockServerClient.retrieveLogMessages(null);
            assertThat(logs, not(containsString("PrematureChannelClosureException")));
            assertThat(logs, not(containsString("web socket server caught")));
            Thread.sleep(100);
        }
    }

    private static String statusAndBodyLength(String path) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mockServer.getLocalPort() + path).openConnection();
            connection.setReadTimeout(30_000);
            int status = connection.getResponseCode();
            int length = connection.getInputStream().readAllBytes().length;
            connection.disconnect();
            return status + " " + length;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String get(String path) {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mockServer.getLocalPort() + path).openConnection();
            connection.setReadTimeout(15_000);
            int status = connection.getResponseCode();
            String body = new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            connection.disconnect();
            return status + " " + body;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** A frame header declaring {@code length} bytes, masked as a client's must be, with none of its payload. */
    private static void sendFrameHeaderOnly(Socket socket, long length) throws IOException {
        byte[] header = new byte[14];
        header[0] = (byte) (0x80 | TEXT);
        header[1] = (byte) (0x80 | 127);
        for (int i = 0; i < 8; i++) {
            header[2 + i] = (byte) (length >> (56 - 8 * i));
        }
        OutputStream out = socket.getOutputStream();
        out.write(header);
        out.flush();
    }
}
