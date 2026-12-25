package org.mockserver.netty.http3;

import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.Http3ErrorCode;
import io.netty.handler.codec.http3.Http3Headers;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.model.HttpRequest;
import org.mockserver.netty.MockServer;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.emptyArray;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.http3.Http3TestServer.startWithHttp3;

/**
 * HTTP/3 meets an {@code expect} header and refuses a {@code :method} that is not a token, as HTTP/1.1 and HTTP/2 do.
 * Needs the QUIC native library.
 */
@SuppressWarnings("deprecation") // NioEventLoopGroup deprecation in Netty 4.2
public class Http3RequestHeaderParityIntegrationTest {

    private static final int MAX_REQUEST_BODY_SIZE = 1024;

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private NioEventLoopGroup clientGroup;
    private Http3TestClient client;

    @BeforeClass
    public static void startServer() {
        Assume.assumeTrue("native QUIC transport not available on this platform -- skipping HTTP/3 test", Http3Server.isQuicAvailable());
        mockServer = startWithHttp3(configuration()
            .logLevel("WARN")
            .http3MaxIdleTimeout(30000L)
            .attemptToProxyIfNoMatchingExpectation(false)
            .maxRequestBodySize(MAX_REQUEST_BODY_SIZE));
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
    }

    @AfterClass
    public static void stopServer() {
        if (mockServer != null) {
            mockServer.stop();
        }
    }

    @Before
    public void connect() throws Exception {
        mockServerClient.reset();
        mockServerClient.when(request().withPath("/upload")).respond(response("uploaded"));
        mockServerClient.when(request().withPath("/after")).respond(response("after"));
        clientGroup = new NioEventLoopGroup(1);
        client = Http3TestClient.open(clientGroup, mockServer);
    }

    @After
    public void disconnect() {
        if (client != null) {
            client.close();
        }
        if (clientGroup != null) {
            clientGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void shouldSendContinueBeforeTheBodyOfARequestExpectingIt() throws Exception {
        Http3TestClient.Exchange exchange = client.start(upload().add("expect", "100-continue").addInt("content-length", 5));

        assertThat("the interim response, before any body is sent", exchange.status(), is(100));
        exchange.data("hello".getBytes(StandardCharsets.UTF_8)).end();
        assertThat(exchange.finalStatus(), is(200));
        assertThat(exchange.body(), is("uploaded"));

        HttpRequest[] recorded = mockServerClient.retrieveRecordedRequests(request().withPath("/upload"));
        assertThat(recorded, arrayWithSize(1));
        assertThat(recorded[0].getBodyAsString(), is("hello"));
        assertThat("met, so not passed on, as on HTTP/1.1 and HTTP/2", recorded[0].containsHeader("expect"), is(false));
    }

    @Test
    public void shouldRefuseARequestExpectingContinueWithABodyOverMaxRequestBodySize() throws Exception {
        Http3TestClient.Exchange exchange = client.start(upload().add("expect", "100-continue").addInt("content-length", 2 * MAX_REQUEST_BODY_SIZE));
        sendRegardless(exchange, MAX_REQUEST_BODY_SIZE, false);

        assertThat(exchange.status(), is(413));
        sendRegardless(exchange, MAX_REQUEST_BODY_SIZE, true);
        assertRefusedThenConnectionStillAnswers();
    }

    @Test
    public void shouldRefuseARequestWithAnUnsupportedExpectation() throws Exception {
        Http3TestClient.Exchange exchange = client.start(upload().add("expect", "foo").addInt("content-length", 10));
        sendRegardless(exchange, 5, false);

        assertThat(exchange.status(), is(417));
        sendRegardless(exchange, 5, true);
        assertRefusedThenConnectionStillAnswers();
    }

    @Test
    public void shouldResetTheStreamOfARequestWhoseMethodIsNotAToken() throws Exception {
        Http3TestClient.Exchange exchange = client.start(new DefaultHttp3Headers().method("G ET").path("/upload").scheme("https").authority("localhost").addInt("content-length", 10));
        sendRegardless(exchange, 5, false);

        assertThat(exchange.resetErrorCode(), is((long) Http3ErrorCode.H3_MESSAGE_ERROR.code()));
        sendRegardless(exchange, 5, true);
        assertRefusedThenConnectionStillAnswers();
    }

    /**
     * Sends body bytes on a refused request's stream; once the server's STOP_SENDING arrives the client may fail the
     * write itself, which is fine, as the server must ignore whatever does arrive.
     */
    private static void sendRegardless(Http3TestClient.Exchange exchange, int length, boolean end) {
        try {
            exchange.data(new byte[length]);
            if (end) {
                exchange.end();
            }
        } catch (Exception stoppedByTheServer) {
            // the stream was already stopped
        }
    }

    private void assertRefusedThenConnectionStillAnswers() throws Exception {
        Http3TestClient.Exchange after = client.send(new DefaultHttp3Headers().method("GET").path("/after").scheme("https").authority("localhost"));
        assertThat(after.status(), is(200));
        assertThat("the refused request was not processed", mockServerClient.retrieveRecordedRequests(request().withPath("/upload")), emptyArray());
    }

    private static Http3Headers upload() {
        return new DefaultHttp3Headers().method("POST").path("/upload").scheme("https").authority("localhost");
    }
}
