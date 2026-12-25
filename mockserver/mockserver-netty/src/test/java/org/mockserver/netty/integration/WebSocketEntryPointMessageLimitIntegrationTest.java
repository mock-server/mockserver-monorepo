package org.mockserver.netty.integration;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket.Response;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocketUpstream;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpWebSocketResponse.webSocketResponse;
import static org.mockserver.model.WebSocketMessage.webSocketMessage;
import static org.mockserver.model.WebSocketMessageMatcher.webSocketMessageMatcher;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.CONTINUATION;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.TEXT;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * Every WebSocket MockServer accepts bounds what a client sends it: a frame over the limit, and on the endpoints
 * that join fragments a message over the limit, closes the WebSocket with 1009. Mocked and proxied WebSockets are
 * limited by maxRequestBodySize, the callback and dashboard WebSockets by maxControlPlaneWebSocketMessageSize.
 */
@RunWith(Parameterized.class)
public class WebSocketEntryPointMessageLimitIntegrationTest {

    private static final int LIMIT = 100 * 1024;
    private static final String MOCKED_PATH = "/entry-point-limit/mocked";

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static RawWebSocketUpstream upstream;

    private final List<Socket> opened = new CopyOnWriteArrayList<>();

    @Parameterized.Parameter(0)
    public String entryPoint;

    @Parameterized.Parameter(1)
    public String path;

    @Parameterized.Parameter(2)
    public boolean joinsFragments;

    @Parameterized.Parameter(3)
    public boolean controlPlane;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> entryPoints() {
        return Arrays.asList(new Object[][]{
            {"mocked", MOCKED_PATH, true, false},
            {"proxied", "/entry-point-limit/proxied", false, false},
            {"callback", "/_mockserver_callback_websocket", true, true},
            {"dashboard", "/_mockserver_ui_websocket", true, true},
        });
    }

    @BeforeClass
    public static void startServers() throws Exception {
        upstream = new RawWebSocketUpstream(false);
        mockServer = new MockServer(configuration()
            .logLevel("WARN")
            .startupWarmup(false)
            .attemptToProxyIfNoMatchingExpectation(true)
            .maxRequestBodySize(LIMIT)
            .maxControlPlaneWebSocketMessageSize(LIMIT), 0);
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
        mockServerClient
            .when(request().withPath(MOCKED_PATH))
            .respondWithWebSocket(webSocketResponse().withCloseConnection(false)
                .withMatcher(webSocketMessageMatcher().withTextRegex("a+").withResponse(webSocketMessage("matched a+"))));
    }

    @AfterClass
    public static void stopServers() throws IOException {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
        if (upstream != null) {
            upstream.close();
        }
    }

    @After
    public void closeSockets() throws IOException {
        for (Socket socket : opened) {
            socket.close();
        }
    }

    private RawWebSocket upgraded() throws Exception {
        Socket socket = RawWebSocket.connect(mockServer.getLocalPort());
        opened.add(socket);
        String host = "proxied".equals(entryPoint) ? upstream.authority() : "127.0.0.1:" + mockServer.getLocalPort();
        Response response = RawWebSocket.upgrade(socket, host, path);
        assertThat(response.toString(), response.status, is(101));
        RawWebSocket client = new RawWebSocket(socket, true);
        if ("callback".equals(entryPoint)) {
            // the registration message the server sends first
            assertThat(client.read().opcode(), is(TEXT));
        }
        return client;
    }

    @Test
    public void shouldCloseWith1009AFrameOverTheLimitBeforeItsPayloadArrives() throws Exception {
        try (RawWebSocket client = upgraded()) {
            sendFrameHeaderOnly(client.socket(), LIMIT + 1);

            assertThat(nextFrameOtherThanText(client).describe(), is("CLOSE fin 1009 \"Max frame length of " + LIMIT + " has been exceeded.\""));
            assertThat(client.read(), is(nullValue()));
        }
        assertServerStillAnswers();
    }

    @Test
    public void shouldCloseWith1009AFragmentedMessageOverTheLimit() throws Exception {
        Assume.assumeTrue(entryPoint + " relays each frame as it is, so only its frames are limited", joinsFragments);
        try (RawWebSocket client = upgraded()) {
            client.send(false, TEXT, "a".repeat(60 * 1024).getBytes(StandardCharsets.UTF_8));
            client.send(true, CONTINUATION, "a".repeat(60 * 1024).getBytes(StandardCharsets.UTF_8));

            assertThat(nextFrameOtherThanText(client).describe(), is("CLOSE fin 1009 \"Max message length of " + LIMIT + " has been exceeded.\""));
            assertThat(client.read(), is(nullValue()));
        }
        assertServerStillAnswers();
    }

    @Test
    public void shouldNotNameTheControlPlaneLimitWhenAMockedOrProxiedWebSocketIsClosedForAnOverLimitFrame() throws Exception {
        Assume.assumeTrue(!controlPlane);
        int before = occurrences(mockServerClient.retrieveLogMessages(null), "maxControlPlaneWebSocketMessageSize");
        try (RawWebSocket client = upgraded()) {
            sendFrameHeaderOnly(client.socket(), LIMIT + 1);
            assertThat(nextFrameOtherThanText(client).closeCode(), is(1009));
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            assertThat(occurrences(mockServerClient.retrieveLogMessages(null), "maxControlPlaneWebSocketMessageSize"), is(before));
            Thread.sleep(100);
        }
    }

    @Test
    public void shouldLogAWarningWhenAControlPlaneWebSocketIsClosedForAnOverLimitFrame() throws Exception {
        Assume.assumeTrue(controlPlane);
        try (RawWebSocket client = upgraded()) {
            sendFrameHeaderOnly(client.socket(), LIMIT + 1);
            assertThat(nextFrameOtherThanText(client).closeCode(), is(1009));
        }
        assertThat(awaitLogContaining(entryPoint + " web socket closed with 1009"), containsString("maxControlPlaneWebSocketMessageSize"));
    }

    @Test
    public void shouldLogAWarningWhenAControlPlaneWebSocketIsClosedForAnOverLimitMessage() throws Exception {
        Assume.assumeTrue(controlPlane);
        try (RawWebSocket client = upgraded()) {
            client.send(false, TEXT, "a".repeat(60 * 1024).getBytes(StandardCharsets.UTF_8));
            client.send(true, CONTINUATION, "a".repeat(60 * 1024).getBytes(StandardCharsets.UTF_8));
            assertThat(nextFrameOtherThanText(client).closeCode(), is(1009));
        }
        assertThat(awaitLogContaining(entryPoint + " web socket closed with 1009"), containsString("maxControlPlaneWebSocketMessageSize"));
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

    /** The dashboard pushes updates on its own, so they are skipped. */
    private static RawWebSocket.Frame nextFrameOtherThanText(RawWebSocket client) throws IOException {
        RawWebSocket.Frame frame = client.read();
        while (frame != null && frame.opcode() == TEXT) {
            frame = client.read();
        }
        assertThat("connection ended without a close frame", frame != null, is(true));
        return frame;
    }

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int index = text.indexOf(part); index >= 0; index = text.indexOf(part, index + part.length())) {
            count++;
        }
        return count;
    }

    private void assertServerStillAnswers() {
        assertThat(mockServerClient.hasStarted(), is(true));
    }

    private String awaitLogContaining(String text) throws InterruptedException {
        String logs = "";
        for (int attempt = 0; attempt < 50; attempt++) {
            logs = mockServerClient.retrieveLogMessages(null);
            if (logs.contains(text)) {
                return logs;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no log entry containing \"" + text + "\" in:\n" + logs);
    }
}
