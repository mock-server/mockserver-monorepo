package org.mockserver.netty;

import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.netty.integration.proxy.websocket.RawWebSocket;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.CALLBACK_PATH;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.DASHBOARD_PATH;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReplyBodyLength;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.callbackReplyOfLength;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.correlationId;
import static org.mockserver.netty.integration.ControlPlaneWebSocketMessages.dashboardFilterOfLength;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.CONTINUATION;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.PING;
import static org.mockserver.netty.integration.proxy.websocket.RawWebSocket.TEXT;

/**
 * Under the smallest direct-memory limit MockServer sets (64 MiB), a message as large as the default limit of each
 * control-plane WebSocket (maxControlPlaneWebSocketMessageSize for the callback WebSocket, 1 MiB for the
 * dashboard's) must still be read, in one frame or, on the callback WebSocket, in small fragments. Runs in a fresh JVM because Netty reads its direct-memory limit once.
 */
public class ControlPlaneWebSocketDirectMemoryIntegrationTest {

    static final long SIXTY_FOUR_MIB = 64L * 1024 * 1024;
    static final int DASHBOARD_LIMIT = 1024 * 1024;

    @Test
    public void shouldReadAFrameAsLargeAsTheDefaultLimitOfEachControlPlaneWebSocketUnderTheSmallestDefaultDirectMemoryLimit() throws Exception {
        List<String> command = Arrays.asList(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-Xmx1g",
            "-Dio.netty.maxDirectMemory=" + SIXTY_FOUR_MIB,
            "-Dmockserver.logLevel=WARN",
            "-cp", System.getProperty("java.class.path"),
            Probe.class.getName()
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream in = process.getInputStream()) {
            in.transferTo(output);
        }
        assertThat(process.waitFor(120, TimeUnit.SECONDS), is(true));
        String text = output.toString(StandardCharsets.UTF_8);

        assertThat(text, containsString("callback: status=201 whole=true"));
        assertThat(text, containsString("callback in fragments: status=201 whole=true"));
        assertThat(text, containsString("dashboard: PONG fin \"still open\""));
    }

    /**
     * Sends each control-plane WebSocket one frame as large as its default limit and prints what came back.
     */
    public static class Probe {

        // small enough that a message at the limit has more fragments than Netty's default component limit
        static final int FRAGMENT_BYTES = 4 * 1024;

        public static void main(String[] arguments) throws Exception {
            MockServer mockServer = new MockServer(0);
            int port = mockServer.getLocalPort();
            try {
                System.out.println("netty maxDirectMemory=" + io.netty.util.internal.PlatformDependent.maxDirectMemory());
                System.out.println(callback(port, "callback", 0));
                System.out.println(callback(port, "callback in fragments", FRAGMENT_BYTES));
                System.out.println(dashboard(port));
            } catch (Throwable throwable) {
                System.out.println("probe failed: " + throwable);
            } finally {
                mockServer.stop();
                System.exit(0);
            }
        }

        /**
         * @param fragmentBytes the size of each fragment of the reply, or 0 to send it in one frame
         */
        private static String callback(int port, String label, int fragmentBytes) throws Exception {
            int limit = ConfigurationProperties.maxControlPlaneWebSocketMessageSize();
            String clientId = UUID.randomUUID().toString();
            try (Socket socket = RawWebSocket.connect(port)) {
                RawWebSocket.upgrade(socket, "127.0.0.1:" + port, CALLBACK_PATH, "X-CLIENT-REGISTRATION-ID: " + clientId);
                RawWebSocket callbackClient = new RawWebSocket(socket, true);
                callbackClient.read();
                String path = "/largest-callback-reply/" + clientId;
                new MockServerClient("127.0.0.1", port).upsert(new Expectation(request().withPath(path))
                    .thenRespond(new HttpObjectCallback().withClientId(clientId)));
                CompletableFuture<int[]> response = CompletableFuture.supplyAsync(() -> statusAndBodyLength(port, path));
                String correlationId = correlationId(callbackClient.read().text());
                byte[] reply = callbackReplyOfLength(correlationId, limit);
                if (fragmentBytes == 0) {
                    callbackClient.send(true, TEXT, reply);
                } else {
                    for (int start = 0; start < reply.length; start += fragmentBytes) {
                        int end = Math.min(reply.length, start + fragmentBytes);
                        callbackClient.send(end == reply.length, start == 0 ? TEXT : CONTINUATION, Arrays.copyOfRange(reply, start, end));
                    }
                }
                int[] statusAndBodyLength = response.get(60, TimeUnit.SECONDS);
                return label + ": status=" + statusAndBodyLength[0] + " whole=" + (statusAndBodyLength[1] == callbackReplyBodyLength(correlationId, limit));
            }
        }

        private static String dashboard(int port) throws Exception {
            try (Socket socket = RawWebSocket.connect(port)) {
                RawWebSocket.upgrade(socket, "127.0.0.1:" + port, DASHBOARD_PATH);
                RawWebSocket dashboard = new RawWebSocket(socket, true);
                dashboard.send(true, TEXT, dashboardFilterOfLength(DASHBOARD_LIMIT));
                dashboard.send(true, PING, "still open".getBytes(StandardCharsets.UTF_8));
                RawWebSocket.Frame frame = dashboard.read();
                while (frame != null && frame.opcode() == TEXT) {
                    frame = dashboard.read();
                }
                return "dashboard: " + frame;
            }
        }

        private static int[] statusAndBodyLength(int port, String path) {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
                connection.setReadTimeout(60_000);
                int status = connection.getResponseCode();
                int length = connection.getInputStream().readAllBytes().length;
                connection.disconnect();
                return new int[]{status, length};
            } catch (Exception e) {
                System.out.println("request failed: " + e);
                return new int[]{-1, -1};
            }
        }
    }
}
