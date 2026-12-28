package org.mockserver.netty.integration.proxy.http;

import io.netty.handler.proxy.HttpProxyHandler.HttpProxyConnectException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.client.ClientException;
import org.mockserver.client.MockServerClient;
import org.mockserver.integration.ClientAndServer;
import org.slf4j.event.Level;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.ClientConfiguration.clientConfiguration;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.integration.ClientAndServer.startClientAndServer;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.proxyconfiguration.ProxyConfiguration.Type.HTTP;
import static org.mockserver.proxyconfiguration.ProxyConfiguration.proxyConfiguration;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A client configured with a proxy opens its callback WebSocket through that proxy with {@code CONNECT}, as its HTTP
 * requests go through it. The client is pointed at a port nothing listens on, so it reaches MockServer only through
 * the proxy, a MockServer requiring proxy authentication: a tunnel to a loopback destination is served by that
 * MockServer itself, so the client's requests, its stop included, reach that MockServer. A wrong proxy password
 * shows the {@code CONNECT} the proxy refused.
 */
public class CallbackWebSocketThroughProxyIntegrationTest {

    private static final String USERNAME = "proxy-user";
    private static final String PASSWORD = UUID.randomUUID().toString();

    private ClientAndServer proxy;
    private int portNothingListensOn;
    private MockServerClient client;

    @Before
    public void startProxy() throws IOException {
        proxy = startClientAndServer(configuration()
            .logLevel(Level.INFO)
            .proxyAuthenticationUsername(USERNAME)
            .proxyAuthenticationPassword(PASSWORD));
        try (ServerSocket released = new ServerSocket()) {
            released.bind(new InetSocketAddress("127.0.0.1", 0));
            portNothingListensOn = released.getLocalPort();
        }
    }

    @After
    public void stopClientAndProxy() {
        if (client != null) {
            client.stop();
        }
        stopQuietly(proxy);
    }

    @Test
    public void shouldRegisterTheCallbackWebSocketThroughTheProxy() throws Exception {
        // given
        client = clientThroughProxy(PASSWORD);

        // when
        client.when(request().withPath("/called-back")).respond(request -> response().withBody("called back"));

        // then
        HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build().send(
            java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + proxy.getLocalPort() + "/called-back")).timeout(Duration.ofSeconds(30)).build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertThat(response.statusCode(), is(200));
        assertThat(response.body(), is("called back"));
    }

    @Test
    public void shouldSendTheCallbackWebSocketsConnectToTheProxy() {
        // given
        client = clientThroughProxy("wrong-" + PASSWORD);

        // when
        ClientException notRegistered = assertThrows(ClientException.class, () -> client.when(request().withPath("/called-back")).respond(request -> response()));

        // then
        assertThat(refusedWith407(notRegistered), is(true));
        Pattern refusedConnect = Pattern.compile("(?s).*proxy authentication failed.*\"method\"\\s*:\\s*\"CONNECT\".*\"path\"\\s*:\\s*\"localhost:" + portNothingListensOn + "\".*");
        String[] entries = proxy.retrieveLogMessagesArray(null);
        assertThat("one log entry is the refused CONNECT: " + Arrays.toString(entries), Arrays.stream(entries).anyMatch(entry -> refusedConnect.matcher(entry).matches()), is(true));
    }

    /**
     * The registration failed because the proxy refused the tunnel, which fails it at once, not because it timed out.
     */
    private static boolean refusedWith407(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof HttpProxyConnectException && String.valueOf(cause.getMessage()).contains("407")) {
                return true;
            }
        }
        return false;
    }

    private MockServerClient clientThroughProxy(String password) {
        return new MockServerClient(clientConfiguration().maxFutureTimeoutInMillis(10_000L), "localhost", portNothingListensOn)
            .withProxyConfiguration(proxyConfiguration(HTTP, "127.0.0.1:" + proxy.getLocalPort(), USERNAME, password));
    }
}
