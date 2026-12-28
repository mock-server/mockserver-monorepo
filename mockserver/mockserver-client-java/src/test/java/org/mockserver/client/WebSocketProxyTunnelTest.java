package org.mockserver.client;

import io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException;
import io.netty.handler.proxy.ProxyConnectException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.ClientConfiguration;
import org.mockserver.proxyconfiguration.ProxyConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.ClientConfiguration.clientConfiguration;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.proxyconfiguration.ProxyConfiguration.proxyConfiguration;

/**
 * The callback and breakpoint WebSockets go through the proxy the client's HTTP requests go through, by a tunnel:
 * {@code CONNECT} for an HTTP or HTTPS proxy and SOCKS5 for a SOCKS proxy. The proxy here is a socket that records
 * what each connection sends first and then refuses it, so a registration fails fast, having shown what it sent.
 */
public class WebSocketProxyTunnelTest {

    private static final String USERNAME = "proxy-user";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final ClientConfiguration REGISTRATION_TIMES_OUT = clientConfiguration().maxFutureTimeoutInMillis(2000L);

    private RecordingProxy proxy;
    private MockServerClient client;
    private int serverPort;

    @Before
    public void startProxy() throws IOException {
        proxy = new RecordingProxy();
        serverPort = portNothingListensOn();
    }

    @After
    public void stop() throws IOException {
        if (client != null) {
            client.stop();
        }
        proxy.close();
    }

    @Test
    public void shouldOpenTheCallbackWebSocketWithConnectThroughAnHttpProxy() throws InterruptedException {
        client = new MockServerClient(REGISTRATION_TIMES_OUT, "localhost", serverPort)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port(), USERNAME, PASSWORD));

        ClientException notRegistered = assertThrows(ClientException.class, () -> client.when(request("/called-back")).respond(request -> response()));

        assertRefusedWith407(notRegistered);
        String connect = proxy.firstReceived();
        assertThat(connect, startsWith("CONNECT localhost:" + serverPort + " HTTP/1.1\r\n"));
        assertThat(connect.toLowerCase(), containsString("proxy-authorization: basic " + basic(USERNAME, PASSWORD).toLowerCase()));
    }

    @Test
    public void shouldOpenTheBreakpointWebSocketWithConnectThroughAnHttpProxy() throws InterruptedException {
        client = new MockServerClient(REGISTRATION_TIMES_OUT, "localhost", serverPort)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port()));

        ClientException notRegistered = assertThrows(ClientException.class, () -> client.addBreakpoint(request("/paused"), request -> request));

        assertRefusedWith407(notRegistered);
        String connect = proxy.firstReceived();
        assertThat(connect, startsWith("CONNECT localhost:" + serverPort + " HTTP/1.1\r\n"));
        assertThat(connect.toLowerCase().contains("proxy-authorization"), is(false));
    }

    @Test
    public void shouldOpenTheCallbackWebSocketThroughASocksProxy() throws InterruptedException {
        client = new MockServerClient(REGISTRATION_TIMES_OUT, "localhost", serverPort)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "127.0.0.1:" + proxy.port()));

        ClientException notRegistered = assertThrows(ClientException.class, () -> client.when(request("/called-back")).respond(request -> response()));

        assertThat(causes(notRegistered), hasItem(instanceOf(ProxyConnectException.class)));
        byte[] greeting = proxy.firstReceived().getBytes(StandardCharsets.ISO_8859_1);
        // SOCKS version 5, one method offered: no authentication
        assertThat(greeting[0], is((byte) 0x05));
        assertThat(greeting[1], is((byte) 0x01));
        assertThat(greeting[2], is((byte) 0x00));
    }

    @Test
    public void shouldOfferUsernameAndPasswordToASocksProxyWithCredentials() throws InterruptedException {
        client = new MockServerClient(REGISTRATION_TIMES_OUT, "localhost", serverPort)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "127.0.0.1:" + proxy.port(), USERNAME, PASSWORD));

        ClientException notRegistered = assertThrows(ClientException.class, () -> client.when(request("/called-back")).respond(request -> response()));

        assertThat(causes(notRegistered), hasItem(instanceOf(ProxyConnectException.class)));
        byte[] greeting = proxy.firstReceived().getBytes(StandardCharsets.ISO_8859_1);
        assertThat(greeting[0], is((byte) 0x05));
        List<Byte> methods = new ArrayList<>();
        for (int i = 2; i < 2 + greeting[1] && i < greeting.length; i++) {
            methods.add(greeting[i]);
        }
        // 0x02: username and password
        assertThat(methods, hasItem((byte) 0x02));
    }

    @Test
    public void shouldOpenTheCallbackWebSocketWithConnectThroughAnHttpsProxyOverTls() throws InterruptedException {
        client = new MockServerClient(REGISTRATION_TIMES_OUT, "localhost", serverPort)
            .withSecure(true)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.HTTPS, "127.0.0.1:" + proxy.port()));

        ClientException notRegistered = assertThrows(ClientException.class, () -> client.when(request("/called-back")).respond(request -> response()));

        assertRefusedWith407(notRegistered);
        assertThat(proxy.firstReceived(), startsWith("CONNECT localhost:" + serverPort + " HTTP/1.1\r\n"));
    }

    @Test
    public void shouldTunnelThroughTheProxyTheHttpRequestsUse() {
        ProxyConfiguration http = proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port());
        ProxyConfiguration https = proxyConfiguration(ProxyConfiguration.Type.HTTPS, "127.0.0.1:" + proxy.port());
        ProxyConfiguration socks = proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "127.0.0.1:" + proxy.port());

        assertThat(proxyFor(null, false), nullValue());
        assertThat(proxyFor(http, false), sameInstance(http));
        assertThat(proxyFor(http, true), nullValue());
        assertThat(proxyFor(https, true), sameInstance(https));
        assertThat(proxyFor(https, false), nullValue());
        assertThat(proxyFor(socks, false), sameInstance(socks));
        assertThat(proxyFor(socks, true), sameInstance(socks));
    }

    @Test
    public void shouldConnectDirectlyWhenMockServersHostIsOnNoProxyHosts() throws InterruptedException {
        client = new MockServerClient(clientConfiguration(configuration().noProxyHosts("localhost")).maxFutureTimeoutInMillis(500L), "localhost", serverPort)
            .withProxyConfiguration(proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port()));

        assertThat(client.webSocketProxyConfiguration(), nullValue());
        assertThrows(ClientException.class, () -> client.when(request("/called-back")).respond(request -> response()));
        assertThat(proxy.received.poll(200, TimeUnit.MILLISECONDS), nullValue());
    }

    private ProxyConfiguration proxyFor(ProxyConfiguration proxyConfiguration, boolean secure) {
        MockServerClient mockServerClient = new MockServerClient("localhost", serverPort).withSecure(secure);
        try {
            if (proxyConfiguration != null) {
                mockServerClient.withProxyConfiguration(proxyConfiguration);
            }
            return mockServerClient.webSocketProxyConfiguration();
        } finally {
            mockServerClient.stop();
        }
    }

    /**
     * The registration failed because the proxy refused the tunnel, which fails it at once, not because it timed out.
     */
    private static void assertRefusedWith407(ClientException notRegistered) {
        HttpProxyConnectException refused = causes(notRegistered).stream()
            .filter(HttpProxyConnectException.class::isInstance)
            .map(HttpProxyConnectException.class::cast)
            .findFirst()
            .orElseThrow(() -> new AssertionError("expected the proxy's refusal in the cause chain of " + notRegistered));
        assertThat(refused.getMessage(), containsString("407"));
    }

    private static List<Throwable> causes(Throwable throwable) {
        List<Throwable> causes = new ArrayList<>();
        for (Throwable cause = throwable; cause != null && !causes.contains(cause); cause = cause.getCause()) {
            causes.add(cause);
        }
        return causes;
    }

    private static String basic(String username, String password) {
        return Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static int portNothingListensOn() throws IOException {
        try (ServerSocket released = new ServerSocket()) {
            released.bind(new InetSocketAddress("127.0.0.1", 0));
            return released.getLocalPort();
        }
    }

    /**
     * Records the first bytes of each connection (an HTTP request's head, or a SOCKS greeting), answers an HTTP
     * request with {@code 407}, and closes the connection.
     */
    private static final class RecordingProxy implements AutoCloseable {

        private final ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final Thread acceptor;

        private RecordingProxy() throws IOException {
            acceptor = new Thread(this::accept, "recording-proxy");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        String firstReceived() throws InterruptedException {
            String first = received.poll(10, TimeUnit.SECONDS);
            assertThat("the proxy received a connection", first, notNullValue());
            return first;
        }

        private void accept() {
            while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept()) {
                    socket.setSoTimeout(5000);
                    String head = readHead(socket.getInputStream());
                    received.add(head);
                    if (!isSocksGreeting(head)) {
                        socket.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\ncontent-length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                    }
                } catch (IOException closedOrTimedOut) {
                    // the next connection is accepted, until the socket is closed
                }
            }
        }

        private static String readHead(InputStream inputStream) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int read;
            while ((read = inputStream.read(buffer)) > 0) {
                head.write(buffer, 0, read);
                String soFar = head.toString(StandardCharsets.ISO_8859_1);
                if (isSocksGreeting(soFar) || soFar.contains("\r\n\r\n")) {
                    break;
                }
            }
            return head.toString(StandardCharsets.ISO_8859_1);
        }

        private static boolean isSocksGreeting(String received) {
            return !received.isEmpty() && received.charAt(0) == 0x05;
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
        }
    }
}
