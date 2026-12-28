package org.mockserver.closurecallback.websocketclient;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException;
import io.netty.handler.proxy.ProxyConnectException;
import io.netty.handler.proxy.ProxyHandler;
import io.netty.handler.proxy.Socks5ProxyHandler;
import io.netty.resolver.NoopAddressResolverGroup;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.proxyconfiguration.ProxyConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;
import static org.mockserver.proxyconfiguration.ProxyConfiguration.proxyConfiguration;

/**
 * A callback WebSocket opened through a proxy goes through a tunnel: {@code CONNECT} for an HTTP proxy and SOCKS5 for a
 * SOCKS proxy, naming MockServer by host name so the proxy resolves it. The proxy here is a socket that plays both the
 * proxy and, once a tunnel is open, MockServer's end of the WebSocket upgrade.
 */
public class WebSocketClientThroughProxyTest {

    private static final String USERNAME = "proxy-user";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private FakeProxy proxy;
    private WebSocketClient<?> client;
    private int serverPort;

    @Before
    public void startProxy() throws IOException {
        serverPort = portNothingListensOn();
    }

    @After
    public void stop() throws IOException {
        if (client != null) {
            client.stopClient();
        }
        if (proxy != null) {
            proxy.close();
        }
    }

    @Test
    public void shouldRegisterThroughAConnectTunnelWithTheProxyCredentials() throws Exception {
        proxy = new FakeProxy(FakeProxy.Answer.TUNNEL_AND_UPGRADE);

        Future<String> registration = register(proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port(), USERNAME, PASSWORD));

        assertThat(registration.get(10, TimeUnit.SECONDS), is("client-id"));
        String connect = proxy.nextReceived();
        assertThat(connect, startsWith("CONNECT localhost:" + serverPort + " HTTP/1.1\r\n"));
        assertThat(connect.toLowerCase(), containsString("proxy-authorization: basic " + basic(USERNAME, PASSWORD).toLowerCase()));
        String upgrade = proxy.nextReceived();
        assertThat(upgrade, startsWith("GET /_mockserver_callback_websocket HTTP/1.1\r\n"));
        assertThat(upgrade.toLowerCase(), not(containsString("proxy-authorization")));
    }

    @Test
    public void shouldFailTheRegistrationWhenTheProxyRefusesTheTunnel() throws Exception {
        proxy = new FakeProxy(FakeProxy.Answer.REFUSE_407);

        Future<String> registration = register(proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:" + proxy.port()));

        ExecutionException notRegistered = assertThrows(ExecutionException.class, () -> registration.get(10, TimeUnit.SECONDS));
        HttpProxyConnectException refused = causes(notRegistered).stream()
            .filter(HttpProxyConnectException.class::isInstance)
            .map(HttpProxyConnectException.class::cast)
            .findFirst()
            .orElseThrow(() -> new AssertionError("expected the proxy's refusal in the cause chain of " + notRegistered));
        assertThat(refused.getMessage(), containsString("407"));
        String connect = proxy.nextReceived();
        assertThat(connect, startsWith("CONNECT localhost:" + serverPort + " HTTP/1.1\r\n"));
        assertThat(connect.toLowerCase(), not(containsString("proxy-authorization")));
    }

    @Test
    public void shouldFailTheRegistrationWhenTheSocksProxyClosesTheConnection() throws Exception {
        proxy = new FakeProxy(FakeProxy.Answer.CLOSE);

        Future<String> registration = register(proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "127.0.0.1:" + proxy.port()));

        ExecutionException notRegistered = assertThrows(ExecutionException.class, () -> registration.get(10, TimeUnit.SECONDS));
        assertThat(causes(notRegistered), hasItem(instanceOf(ProxyConnectException.class)));
        byte[] greeting = proxy.nextReceived().getBytes(StandardCharsets.ISO_8859_1);
        // SOCKS version 5, one method offered: no authentication
        assertThat(greeting[0], is((byte) 0x05));
        assertThat(greeting[1], is((byte) 0x01));
        assertThat(greeting[2], is((byte) 0x00));
    }

    @Test
    public void shouldRegisterThroughASocksTunnelNamingTheServerByHostName() throws Exception {
        proxy = new FakeProxy(FakeProxy.Answer.SOCKS_TUNNEL_AND_UPGRADE);

        Future<String> registration = register(proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "127.0.0.1:" + proxy.port()));

        assertThat(registration.get(10, TimeUnit.SECONDS), is("client-id"));
        proxy.nextReceived();
        byte[] connect = proxy.nextReceived().getBytes(StandardCharsets.ISO_8859_1);
        // SOCKS version 5, CONNECT, reserved, address type domain name
        assertThat(connect[0], is((byte) 0x05));
        assertThat(connect[1], is((byte) 0x01));
        assertThat(connect[3], is((byte) 0x03));
        int domainLength = connect[4];
        assertThat(new String(connect, 5, domainLength, StandardCharsets.US_ASCII), is("localhost"));
        assertThat(((connect[5 + domainLength] & 0xFF) << 8) | (connect[6 + domainLength] & 0xFF), is(serverPort));
        assertThat(proxy.nextReceived(), startsWith("GET /_mockserver_callback_websocket HTTP/1.1\r\n"));
    }

    @Test
    public void shouldConnectToTheServerDirectlyAndAddNoTunnelWithoutAProxy() {
        Bootstrap bootstrap = new Bootstrap();
        InetSocketAddress serverAddress = new InetSocketAddress("localhost", serverPort);
        EmbeddedChannel channel = new EmbeddedChannel(false, false);

        assertThat(WebSocketProxyTunnel.connectAddress(bootstrap, serverAddress, null), sameInstance(serverAddress));
        assertThat(bootstrap.config().resolver(), not(sameInstance(NoopAddressResolverGroup.INSTANCE)));
        WebSocketProxyTunnel.addTunnelHandler(channel.pipeline(), null, new MockServerLogger());
        assertThat(channel.pipeline().get(ProxyHandler.class), nullValue());
    }

    @Test
    public void shouldLeaveTheServerNameForTheProxyToResolve() {
        Bootstrap bootstrap = new Bootstrap();
        ProxyConfiguration proxyConfiguration = proxyConfiguration(ProxyConfiguration.Type.HTTP, "127.0.0.1:1090");

        InetSocketAddress byName = WebSocketProxyTunnel.connectAddress(bootstrap, new InetSocketAddress("localhost", serverPort), proxyConfiguration);
        InetSocketAddress byIp = WebSocketProxyTunnel.connectAddress(new Bootstrap(), new InetSocketAddress("127.0.0.1", serverPort), proxyConfiguration);

        assertThat(byName.isUnresolved(), is(true));
        assertThat(byName.getHostString(), is("localhost"));
        assertThat(byName.getPort(), is(serverPort));
        assertThat(bootstrap.config().resolver(), sameInstance(NoopAddressResolverGroup.INSTANCE));
        assertThat(byIp.isUnresolved(), is(false));
    }

    @Test
    public void shouldAddTheTunnelHandlerFirstWithTheProxyLookedUp() {
        EmbeddedChannel http = new EmbeddedChannel(false, false);
        EmbeddedChannel socks = new EmbeddedChannel(false, false);
        http.pipeline().addLast("after-the-tunnel", new ChannelInboundHandlerAdapter());

        WebSocketProxyTunnel.addTunnelHandler(http.pipeline(), proxyConfiguration(ProxyConfiguration.Type.HTTP, "localhost:1090", USERNAME, PASSWORD), new MockServerLogger());
        WebSocketProxyTunnel.addTunnelHandler(socks.pipeline(), proxyConfiguration(ProxyConfiguration.Type.SOCKS5, "localhost:1090"), new MockServerLogger());

        ChannelHandler httpTunnel = http.pipeline().first();
        assertThat(httpTunnel, instanceOf(ProxyHandler.class));
        assertThat(httpTunnel, not(instanceOf(Socks5ProxyHandler.class)));
        assertThat(((InetSocketAddress) ((ProxyHandler) httpTunnel).proxyAddress()).isUnresolved(), is(false));
        assertThat(socks.pipeline().first(), instanceOf(Socks5ProxyHandler.class));
        assertThat(((InetSocketAddress) ((ProxyHandler) socks.pipeline().first()).proxyAddress()).isUnresolved(), is(false));
    }

    private Future<String> register(ProxyConfiguration proxyConfiguration) {
        client = new WebSocketClient<>(new NioEventLoopGroup(1), "client-id", new MockServerLogger(), () -> null)
            .withProxyConfiguration(proxyConfiguration);
        return client.registerExpectationCallback(request -> null, null, new InetSocketAddress("localhost", serverPort), "", false);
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
     * Records the first bytes of each connection (an HTTP request's head, or a SOCKS greeting) and answers as told.
     */
    private static final class FakeProxy implements AutoCloseable {

        enum Answer {
            TUNNEL_AND_UPGRADE,
            REFUSE_407,
            CLOSE,
            SOCKS_TUNNEL_AND_UPGRADE
        }

        private static final Pattern WEBSOCKET_KEY = Pattern.compile("(?im)^sec-websocket-key:\\s*(\\S+)\\s*$");

        private final ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final Answer answer;

        private FakeProxy(Answer answer) throws IOException {
            this.answer = answer;
            Thread acceptor = new Thread(this::accept, "fake-proxy");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        String nextReceived() throws InterruptedException {
            String next = received.poll(10, TimeUnit.SECONDS);
            assertThat("the proxy received a connection", next, notNullValue());
            return next;
        }

        private void accept() {
            while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept()) {
                    socket.setSoTimeout(5000);
                    InputStream in = socket.getInputStream();
                    OutputStream out = socket.getOutputStream();
                    received.add(readHead(in));
                    if (answer == Answer.REFUSE_407) {
                        write(out, "HTTP/1.1 407 Proxy Authentication Required\r\ncontent-length: 0\r\n\r\n");
                    } else if (answer == Answer.TUNNEL_AND_UPGRADE || answer == Answer.SOCKS_TUNNEL_AND_UPGRADE) {
                        if (answer == Answer.TUNNEL_AND_UPGRADE) {
                            write(out, "HTTP/1.1 200 Connection established\r\n\r\n");
                        } else {
                            // no authentication, then a CONNECT whose bound address is 0.0.0.0:0
                            out.write(new byte[]{0x05, 0x00});
                            received.add(readSocksConnect(in));
                            out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                            out.flush();
                        }
                        String upgrade = readHead(in);
                        received.add(upgrade);
                        write(out, "HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nconnection: upgrade\r\nsec-websocket-accept: " + accept(upgrade) + "\r\n\r\n");
                        // hold the tunnel open until the client closes it
                        in.transferTo(OutputStream.nullOutputStream());
                    }
                } catch (Exception closedOrTimedOut) {
                    // the next connection is accepted, until the socket is closed
                }
            }
        }

        private static String accept(String upgrade) throws Exception {
            Matcher key = WEBSOCKET_KEY.matcher(upgrade);
            if (!key.find()) {
                throw new IllegalStateException("no Sec-WebSocket-Key in " + upgrade);
            }
            byte[] sha1 = MessageDigest.getInstance("SHA-1").digest((key.group(1) + WEBSOCKET_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(sha1);
        }

        private static void write(OutputStream out, String response) throws IOException {
            out.write(response.getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        private static String readHead(InputStream inputStream) throws IOException {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int read;
            while ((read = inputStream.read()) >= 0) {
                head.write(read);
                String soFar = head.toString(StandardCharsets.ISO_8859_1);
                if (isSocksGreeting(soFar) ? soFar.length() >= 2 && soFar.length() >= 2 + soFar.charAt(1) : soFar.endsWith("\r\n\r\n")) {
                    break;
                }
            }
            return head.toString(StandardCharsets.ISO_8859_1);
        }

        private static String readSocksConnect(InputStream inputStream) throws IOException {
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            byte[] fixed = inputStream.readNBytes(4);
            request.write(fixed);
            int addressLength;
            if (fixed.length < 4 || fixed[3] == 0x01) {
                addressLength = 4;
            } else if (fixed[3] == 0x04) {
                addressLength = 16;
            } else {
                int domainLength = inputStream.read();
                request.write(domainLength);
                addressLength = domainLength;
            }
            request.write(inputStream.readNBytes(addressLength + 2));
            return request.toString(StandardCharsets.ISO_8859_1);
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
