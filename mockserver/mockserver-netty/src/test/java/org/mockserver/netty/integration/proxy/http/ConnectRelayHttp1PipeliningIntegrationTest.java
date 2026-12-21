package org.mockserver.netty.integration.proxy.http;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.MockServerCaTrustTestSupport;
import org.mockserver.netty.integration.PipelinedHttp1Client;
import org.mockserver.netty.integration.PipelinedHttp1Client.Response;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyArray;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.integration.PipelinedHttp1Client.get;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequest;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequestWithBody;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * Requests pipelined on an HTTP/1.1 CONNECT or SOCKS5 tunnel are answered as on a direct connection: in the order they were sent,
 * including a response the tunnel's client leg writes itself (a {@code 100 Continue}, or a {@code 417} or {@code 413}
 * for an {@code Expect} header), which must not overtake an earlier request's response still on its way.
 */
public class ConnectRelayHttp1PipeliningIntegrationTest {

    private static final int MAX_REQUEST_BODY_SIZE = 1024;

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static int port;

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration()
            .logLevel("WARN")
            .proxySetup(false)
            .attemptToProxyIfNoMatchingExpectation(false)
            .maxRequestBodySize(MAX_REQUEST_BODY_SIZE), 0);
        port = mockServer.getLocalPort();
        mockServerClient = new MockServerClient("127.0.0.1", port);
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    @Before
    public void resetExpectations() {
        mockServerClient.reset();
        // delayed, so a request pipelined after it is still waiting when it arrives
        mockServerClient.when(request().withPath("/first")).respond(response("first").withDelay(TimeUnit.MILLISECONDS, 300));
        mockServerClient.when(request().withPath("/second")).respond(response("second").withDelay(TimeUnit.MILLISECONDS, 100));
        mockServerClient.when(request().withPath("/upload")).respond(response("uploaded"));
        mockServerClient.when(request().withPath("/fast")).respond(response("fast"));
    }

    @Test
    public void shouldAnswerAnEarlierPipelinedRequestBeforeClosingOnAnUnsupportedExpectation() throws Exception {
        try (PipelinedHttp1Client client = tunnel()) {
            assertAnsweredThenRejected(client, 417, rawRequest("POST", "/upload", "Expect: foo", "Content-Length: 5"));
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldAnswerAnEarlierPipelinedRequestBeforeClosingOnATooLargeRequestExpectingContinue() throws Exception {
        try (PipelinedHttp1Client client = tunnel()) {
            assertAnsweredThenRejected(client, 413, rawRequest("POST", "/upload", "Expect: 100-continue", "Content-Length: " + 2 * MAX_REQUEST_BODY_SIZE));
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldAnswerAnEarlierPipelinedRequestBeforeClosingOnAnUnsupportedExpectationOverTls() throws Exception {
        try (PipelinedHttp1Client plain = tunnel(); PipelinedHttp1Client client = plain.startTls(MockServerCaTrustTestSupport.caTrustingSslContext())) {
            assertAnsweredThenRejected(client, 417, rawRequest("POST", "/upload", "Expect: foo", "Content-Length: 5"));
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldContinueAPipelinedRequestOnlyAfterAnsweringTheOneBeforeIt() throws Exception {
        try (PipelinedHttp1Client client = tunnel()) {
            client.pipeline(get("/first"), rawRequest("POST", "/upload", "Expect: 100-continue", "Content-Length: 5"));

            assertThat(client.readResponse().body(), is("first"));
            assertThat(client.readResponse().status, is(100));
            client.pipeline("hello", get("/fast"));
            assertThat(client.readResponse().body(), is("uploaded"));
            assertThat(client.readResponse().body(), is("fast"));
            assertThat("kept open", client.isClosedByServer(200), is(false));
        }
    }

    @Test
    public void shouldAnswerThreePipelinedRequestsInOrder() throws Exception {
        try (PipelinedHttp1Client client = tunnel()) {
            client.pipeline(get("/first"), get("/second"), get("/fast"));

            assertThat(bodies(client.readResponses(false, false, false)), is(List.of("first", "second", "fast")));
            assertThat("kept open", client.isClosedByServer(200), is(false));
        }
    }

    @Test
    public void shouldAnswerThreePipelinedRequestsInOrderOverTls() throws Exception {
        try (PipelinedHttp1Client plain = tunnel(); PipelinedHttp1Client client = plain.startTls(MockServerCaTrustTestSupport.caTrustingSslContext())) {
            client.pipeline(get("/first"), get("/second"), get("/fast"));

            assertThat(bodies(client.readResponses(false, false, false)), is(List.of("first", "second", "fast")));
        }
    }

    @Test
    public void shouldNotProcessARequestSentAfterTheBodyOfARequestWithAnUnsupportedExpectation() throws Exception {
        try (PipelinedHttp1Client client = tunnel()) {
            client.pipeline(rawRequestWithBody("POST", "/upload", "hello", "Expect: foo"), get("/fast"));

            assertRejectedThenNothingProcessed(client);
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldAnswerAnEarlierPipelinedRequestBeforeClosingOnAnUnsupportedExpectationThroughSocks5() throws Exception {
        try (PipelinedHttp1Client client = socks5Tunnel()) {
            assertAnsweredThenRejected(client, 417, rawRequest("POST", "/upload", "Expect: foo", "Content-Length: 5"));
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldNotProcessARequestSentAfterTheBodyOfARequestWithAnUnsupportedExpectationThroughSocks5() throws Exception {
        try (PipelinedHttp1Client client = socks5Tunnel()) {
            client.pipeline(rawRequestWithBody("POST", "/upload", "hello", "Expect: foo"), get("/fast"));

            assertRejectedThenNothingProcessed(client);
        }
        assertTheServerStillAnswers();
    }

    private static void assertRejectedThenNothingProcessed(PipelinedHttp1Client client) throws IOException {
        Response rejection = client.readResponse();
        assertThat(rejection.status, is(417));
        assertThat(rejection.header("connection"), is("close"));
        assertThat("nothing after the rejection", client.readUntilClosedOrQuiet(2_000), not(containsString("HTTP/1.1")));
        assertThat(client.isClosedByServer(5_000), is(true));
        assertThat("the rejected request was not relayed", mockServerClient.retrieveRecordedRequests(request().withPath("/upload")), emptyArray());
        assertThat("no request after the rejection was processed", mockServerClient.retrieveRecordedRequests(request().withPath("/fast")), emptyArray());
    }

    /**
     * A SOCKS5 CONNECT, with no authentication, to MockServer itself.
     */
    private static PipelinedHttp1Client socks5Tunnel() throws IOException {
        PipelinedHttp1Client client = PipelinedHttp1Client.plain(port);
        client.write(new byte[]{0x05, 0x01, 0x00});
        assertThat("no authentication", client.readExactly(2), is(new byte[]{0x05, 0x00}));
        client.write(new byte[]{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, (byte) (port >> 8), (byte) port});
        byte[] reply = client.readExactly(5);
        assertThat("connected", reply[1], is((byte) 0x00));
        // a domain-name reply: the name's length, then the name and a two-byte port
        client.readExactly((reply[4] & 0xFF) + 2);
        return client;
    }

    private static PipelinedHttp1Client tunnel() throws IOException {
        PipelinedHttp1Client client = PipelinedHttp1Client.plain(port);
        client.pipeline(rawRequest("CONNECT", "127.0.0.1:" + port));
        assertThat(client.readHead(), startsWith("HTTP/1.1 200"));
        return client;
    }

    private static void assertAnsweredThenRejected(PipelinedHttp1Client client, int status, String rejected) throws IOException {
        client.pipeline(get("/first"), rejected);

        assertThat("the earlier request is answered first", client.readResponse().body(), is("first"));
        Response rejection = client.readResponse();
        assertThat(rejection.status, is(status));
        assertThat(rejection.header("connection"), is("close"));
        assertThat("nothing after the rejection", client.readUntilClosedOrQuiet(2_000), not(containsString("HTTP/1.1")));
        assertThat(client.isClosedByServer(5_000), is(true));
        assertThat("the rejected request was not relayed", mockServerClient.retrieveRecordedRequests(request().withPath("/upload")), emptyArray());
    }

    private static void assertTheServerStillAnswers() throws IOException {
        try (PipelinedHttp1Client client = tunnel()) {
            client.pipeline(get("/fast"));
            assertThat(client.readResponse().body(), is("fast"));
        }
    }

    private static List<String> bodies(List<Response> responses) {
        List<String> bodies = new ArrayList<>();
        for (Response response : responses) {
            bodies.add(response.body());
        }
        return bodies;
    }
}
