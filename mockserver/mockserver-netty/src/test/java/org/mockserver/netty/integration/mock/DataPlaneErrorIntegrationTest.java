package org.mockserver.netty.integration.mock;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.socket.PortFactory;
import org.mockserver.client.MockServerClient;
import org.slf4j.event.Level;
import org.mockserver.client.RequestExplanation;
import org.mockserver.httpclient.NettyHttpClient;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.FileBody;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpTemplate;
import org.mockserver.model.Protocol;
import org.mockserver.netty.MockServer;
import org.mockserver.scheduler.Scheduler;

import java.io.File;
import java.nio.file.Files;

import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpClassCallback.callback;
import static org.mockserver.model.HttpForward.forward;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpTemplate.template;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * Every data-plane error kind end to end, over HTTP/1.1 and HTTP/2: the status, the x-mockserver-error-kind and
 * x-mockserver-correlation-id headers, a text body whose last lines name the kind and its docs, and none of the
 * expectation's values, class names or paths in it. An unmatched 404 keeps its empty body and, with
 * noMatchCorrelationIdEnabled, names the request so /mockserver/explain can look it up.
 */
public class DataPlaneErrorIntegrationTest {

    private static final String SECRET = "EXPECTATION-SECRET-7f3a";
    private static final String CALLBACK_CLASS = "com.example.hidden.NoSuchCallbackClass";
    private static final String ERROR_KIND = "x-mockserver-error-kind";
    private static final String CORRELATION_ID = "x-mockserver-correlation-id";

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static EventLoopGroup clientEventLoopGroup;
    private static File missingFile;

    @BeforeClass
    public static void startServer() throws Exception {
        clientEventLoopGroup = new NioEventLoopGroup(3, new Scheduler.SchedulerThreadFactory(DataPlaneErrorIntegrationTest.class.getSimpleName() + "-eventLoop"));
        mockServer = new MockServer(configuration().logLevel(Level.INFO).noMatchCorrelationIdEnabled(true));
        mockServerClient = new MockServerClient("localhost", mockServer.getLocalPort());
        File directory = Files.createTempDirectory("data-plane-error-" + SECRET).toFile();
        directory.deleteOnExit();
        missingFile = new File(directory, "missing-" + SECRET + ".json");
        int closedPort = PortFactory.findFreePort();
        mockServerClient.upsert(
            new Expectation(request("/callback-client")).withId("callback-client").thenRespond(new HttpObjectCallback().withClientId("no-such-client-" + SECRET)),
            new Expectation(request("/callback-class")).withId("callback-class").thenRespond(callback(CALLBACK_CLASS)),
            new Expectation(request("/template")).withId("template").thenRespond(template(HttpTemplate.TemplateType.VELOCITY, "#set($password = '" + SECRET + "')#set($tail = $request.path.substring(999))")),
            new Expectation(request("/file")).withId("file").thenRespond(response().withBody(new FileBody(missingFile.getAbsolutePath()))),
            new Expectation(request("/forward")).withId("forward").thenForward(forward().withHost("127.0.0.1").withPort(closedPort)),
            new Expectation(request("/other").withHeader("x-api-key", SECRET)).withId("closest").thenRespond(response("never"))
        );
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
        if (clientEventLoopGroup != null) {
            clientEventLoopGroup.shutdownGracefully(0, 0, MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    public void shouldAnswerAMissingCallbackClientWithBadGateway() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/callback-client", http2);
            assertError(response, http2, 502, "CALLBACK_FAILED", "expectation callback-client matched, but its callback client is not connected");
        }
    }

    @Test
    public void shouldAnswerAMissingCallbackClassWithBadGateway() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/callback-class", http2);
            assertError(response, http2, 502, "CALLBACK_FAILED", "expectation callback-class matched, but its callback class could not be loaded or created");
            assertThat(response.getBodyAsString(), not(containsString("NoSuchCallbackClass")));
        }
    }

    @Test
    public void shouldAnswerAFailedTemplateWithServerError() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/template", http2);
            assertError(response, http2, 500, "TEMPLATE_FAILED", "expectation template matched, but its VELOCITY response template failed at line 1, column 71");
            assertThat(response.getFirstHeader("x-mockserver-template-error"), is("true"));
            assertThat(response.getBodyAsString(), containsString("setting: templateFailureAsServerError=true"));
        }
    }

    @Test
    public void shouldAnswerAnUnreadableResponseFileWithServerError() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/file", http2);
            assertError(response, http2, 500, "INTERNAL_ERROR", "expectation file matched, but its response body file could not be read");
            assertThat(response.getBodyAsString(), not(containsString(missingFile.getName())));
        }
    }

    @Test
    public void shouldAnswerAFailedForwardWithBadGateway() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/forward", http2);
            assertError(response, http2, 502, "UPSTREAM_FAILED", "expectation forward matched, but its forward failed: upstream refused the connection");
            assertThat(response.getBodyAsString(), containsString("fix: check the upstream is running and listening on the port forwarded to"));
        }
    }

    @Test
    public void shouldNameAnUnmatchedRequestSoExplainCanLookItUp() throws Exception {
        for (boolean http2 : new boolean[]{false, true}) {
            HttpResponse response = send("/other", http2);
            String protocol = http2 ? "HTTP/2" : "HTTP/1.1";
            assertThat(protocol, response.getStatusCode(), is(404));
            assertThat(protocol + ": an unmatched 404 keeps an empty body", response.getBodyAsString(), is(emptyOrNullString()));
            assertThat(protocol, response.getFirstHeader(ERROR_KIND), is("NO_MATCH"));
            assertThat(protocol, response.getFirstHeader("x-mockserver-closest-match-hint"), startsWith("expectation closest: headers did not match"));
            assertThat(protocol, response.getFirstHeader("x-mockserver-closest-match-hint"), not(containsString(SECRET)));
            String correlationId = response.getFirstHeader(CORRELATION_ID);
            assertThat(protocol, correlationId, not(emptyOrNullString()));

            // the 404 is logged at INFO, asynchronously, so the outcome can lag the response briefly
            RequestExplanation explanation = mockServerClient.explain(correlationId);
            for (int attempt = 0; attempt < 50 && explanation.atArrival().outcome() != RequestExplanation.Outcome.NO_MATCH; attempt++) {
                MILLISECONDS.sleep(100);
                explanation = mockServerClient.explain(correlationId);
            }
            assertThat(protocol, explanation, notNullValue());
            assertThat(protocol, explanation.correlationId(), is(correlationId));
            assertThat(protocol, explanation.atArrival().outcome(), is(RequestExplanation.Outcome.NO_MATCH));
            assertThat(protocol, explanation.request().path(), is("/other"));
            RequestExplanation.ExplainedExpectation closest = explanation.skippedExpectations().stream()
                .filter(skipped -> "closest".equals(skipped.expectationId())).findFirst().orElseThrow();
            assertThat(protocol, closest.reason(), is(RequestExplanation.Reason.FIELDS_DIFFER));
            assertThat(protocol, closest.differences().keySet(), contains("headers"));
        }
    }

    private static void assertError(HttpResponse response, boolean http2, int statusCode, String kind, String firstLine) {
        String protocol = http2 ? "HTTP/2" : "HTTP/1.1";
        String body = response.getBodyAsString();
        assertThat(protocol, response.getStatusCode(), is(statusCode));
        assertThat(protocol, response.getFirstHeader(ERROR_KIND), is(kind));
        assertThat(protocol, response.getFirstHeader("content-type"), startsWith("text/plain"));
        String correlationId = response.getFirstHeader(CORRELATION_ID);
        assertThat(protocol, correlationId, not(emptyOrNullString()));
        assertThat(protocol, body, startsWith(firstLine + "\n"));
        assertThat(protocol, body, containsString("\ncorrelation id: " + correlationId + "\n"));
        assertThat(protocol, body, containsString("\nkind: " + kind + "\ndocs: https://www.mock-server.com/mock_server/errors.html#" + kind));
        // leak markers: no expectation value, class name or server path
        assertThat(protocol, body, not(containsString(SECRET)));
        assertThat(protocol, body, not(containsString("Exception")));
        assertThat(protocol, body, not(containsString(File.separator + "data-plane-error-")));
    }

    private HttpResponse send(String path, boolean http2) throws Exception {
        HttpRequest request = request().withMethod("GET").withPath(path).withHeader(HOST.toString(), "localhost:" + mockServer.getLocalPort());
        if (http2) {
            request.withSecure(true).withProtocol(Protocol.HTTP_2);
        }
        HttpResponse response = new NettyHttpClient(configuration(), new MockServerLogger(), clientEventLoopGroup, null, false)
            .sendRequest(request)
            .get(30, SECONDS);
        assertThat("no response for " + path, response, notNullValue());
        return response;
    }
}
