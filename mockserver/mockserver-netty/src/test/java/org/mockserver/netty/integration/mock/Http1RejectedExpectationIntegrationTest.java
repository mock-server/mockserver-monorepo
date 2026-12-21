package org.mockserver.netty.integration.mock;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.integration.PipelinedHttp1Client;
import org.mockserver.netty.integration.PipelinedHttp1Client.Response;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.emptyArray;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.integration.PipelinedHttp1Client.get;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequest;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequestWithBody;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A request MockServer rejects for its {@code Expect} header (417 for an unsupported expectation, 413 for
 * {@code 100-continue} over {@code maxRequestBodySize}) is answered with {@code Connection: close} and its connection
 * closed, so a body the client sent without waiting is never read as a request of its own.
 */
public class Http1RejectedExpectationIntegrationTest {

    private static final int MAX_REQUEST_BODY_SIZE = 1024;
    private static final String SMUGGLED = "GET /smuggled HTTP/1.1\r\nHost: localhost\r\n\r\n";
    private static final String AFTER = "GET /after HTTP/1.1\r\nHost: localhost\r\n\r\n";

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
        // delayed, so a request pipelined after it is held until it is answered
        mockServerClient.when(request().withPath("/first")).respond(response("first").withDelay(TimeUnit.MILLISECONDS, 300));
        mockServerClient.when(request().withPath("/upload")).respond(response("uploaded"));
        mockServerClient.when(request().withPath("/smuggled")).respond(response("smuggled"));
        mockServerClient.when(request().withPath("/fast")).respond(response("fast"));
        mockServerClient.when(request().withPath("/after")).respond(response("after"));
    }

    @Test
    public void shouldNotAnswerARequestSentAsTheBodyOfARequestWithAnUnsupportedExpectation() throws Exception {
        assertRejectedAndClosed(417, rawRequestWithBody("POST", "/upload", SMUGGLED, "Expect: foo"));
    }

    @Test
    public void shouldNotAnswerARequestSentAsTheBodyOfATooLargeRequestExpectingContinue() throws Exception {
        String body = SMUGGLED + "x".repeat(2 * MAX_REQUEST_BODY_SIZE);
        assertRejectedAndClosed(413, rawRequestWithBody("POST", "/upload", body, "Expect: 100-continue"));
    }

    @Test
    public void shouldNotAnswerARequestSentAsTheChunkedBodyOfARequestWithAnUnsupportedExpectation() throws Exception {
        assertRejectedAndClosed(417, rawRequest("POST", "/upload", "Transfer-Encoding: chunked", "Expect: foo") + SMUGGLED);
    }

    @Test
    public void shouldNotProcessARequestSentAfterTheBodyOfARequestWithAnUnsupportedExpectation() throws Exception {
        assertRejectedAndClosed(417, rawRequestWithBody("POST", "/upload", "hello", "Expect: foo") + AFTER);
    }

    @Test
    public void shouldNotProcessARequestSentAfterTheChunkedBodyOfARequestWithAnUnsupportedExpectation() throws Exception {
        assertRejectedAndClosed(417, rawRequest("POST", "/upload", "Transfer-Encoding: chunked", "Expect: foo") + "5\r\nhello\r\n0\r\n\r\n" + AFTER);
    }

    @Test
    public void shouldAnswerAnEarlierPipelinedRequestThenCloseOnTheRejectedExpectation() throws Exception {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(get("/first"), rawRequest("POST", "/upload", "Expect: 100-continue", "Content-Length: " + 2 * MAX_REQUEST_BODY_SIZE));

            assertThat(client.readResponse().body(), is("first"));
            Response rejection = client.readResponse();
            assertThat(rejection.status, is(413));
            assertThat(rejection.header("connection"), is("close"));
            assertThat(client.isClosedByServer(5_000), is(true));
        }
        assertTheServerStillAnswers();
    }

    @Test
    public void shouldAnswerAPipelinedRequestWhoseBodyArrivedWithItsExpectationAndTheRequestsAfterIt() throws Exception {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(get("/first"), rawRequestWithBody("POST", "/upload", "hello", "Expect: foo"), get("/fast"));

            assertThat(client.readResponse().body(), is("first"));
            assertThat(client.readResponse().body(), is("uploaded"));
            assertThat(client.readResponse().body(), is("fast"));
            assertThat("kept open", client.isClosedByServer(200), is(false));
        }
    }

    @Test
    public void shouldKeepTheConnectionOfAnAcceptedExpectation() throws Exception {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(rawRequest("POST", "/upload", "Expect: 100-continue", "Content-Length: 5"));
            assertThat(client.readResponse().status, is(100));
            client.pipeline("hello");
            assertThat(client.readResponse().body(), is("uploaded"));

            client.pipeline(get("/fast"));
            assertThat(client.readResponse().body(), is("fast"));
        }
    }

    private void assertRejectedAndClosed(int status, String request) throws IOException {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(request);

            Response rejection = client.readResponse();
            assertThat(rejection.status, is(status));
            assertThat(rejection.header("connection"), is("close"));
            assertThat("nothing after the rejection", client.readUntilClosedOrQuiet(2_000), not(containsString("HTTP/1.1")));
            assertThat(client.isClosedByServer(5_000), is(true));
        }
        assertThat("the body was never received as a request", mockServerClient.retrieveRecordedRequests(request().withPath("/smuggled")), emptyArray());
        assertThat("no request after the rejection was processed", mockServerClient.retrieveRecordedRequests(request().withPath("/after")), emptyArray());
        assertTheServerStillAnswers();
    }

    private static void assertTheServerStillAnswers() throws IOException {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(get("/fast"));
            assertThat(client.readResponse().body(), is("fast"));
        }
    }
}
