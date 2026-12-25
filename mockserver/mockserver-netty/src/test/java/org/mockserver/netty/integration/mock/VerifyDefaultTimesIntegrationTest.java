package org.mockserver.netty.integration.mock;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.integration.ClientAndServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A verification with no times checks at least once, over the REST API and through the Java client;
 * explicit times are applied as given.
 */
public class VerifyDefaultTimesIntegrationTest {

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static ClientAndServer mockServer;

    @BeforeClass
    public static void startServerAndReceiveTwoRequests() throws Exception {
        mockServer = ClientAndServer.startClientAndServer();
        mockServer.when(request().withPath("/twice")).respond(response().withStatusCode(201));
        assertThat(send("GET", "/twice", null).statusCode(), is(201));
        assertThat(send("GET", "/twice", null).statusCode(), is(201));
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    @Test
    public void restVerifyWithNoTimesShouldPassWhenTheRequestArrivedTwice() throws Exception {
        assertThat(send("PUT", "/mockserver/verify", "{\"httpRequest\":{\"path\":\"/twice\"}}").statusCode(), is(202));
    }

    @Test
    public void restVerifyWithNoTimesShouldFailWhenTheRequestNeverArrived() throws Exception {
        HttpResponse<String> response = send("PUT", "/mockserver/verify", "{\"httpRequest\":{\"path\":\"/never\"}}");

        assertThat(response.statusCode(), is(406));
        assertThat(response.body(), containsString("Request not found at least once"));
    }

    @Test
    public void restResponseVerifyWithNoTimesShouldCheckAtLeastOnce() throws Exception {
        assertThat(send("PUT", "/mockserver/verify", "{\"httpResponse\":{\"statusCode\":201}}").statusCode(), is(202));
        assertThat(send("PUT", "/mockserver/verify", "{\"httpResponse\":{\"statusCode\":418}}").statusCode(), is(406));
    }

    @Test
    public void restVerifyWithExplicitTimesShouldBeUnchanged() throws Exception {
        assertThat(send("PUT", "/mockserver/verify",
            "{\"httpRequest\":{\"path\":\"/twice\"},\"times\":{\"atLeast\":1,\"atMost\":1}}").statusCode(), is(406));
        assertThat(send("PUT", "/mockserver/verify",
            "{\"httpRequest\":{\"path\":\"/twice\"},\"times\":{\"atLeast\":2,\"atMost\":2}}").statusCode(), is(202));
    }

    @Test
    public void javaClientResponseVerifyWithNoTimesShouldCheckAtLeastOnce() {
        mockServer.verify(response().withStatusCode(201));

        assertThrows(AssertionError.class, () -> mockServer.verify(response().withStatusCode(418)));
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        return HTTP_CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getPort() + path))
            .timeout(Duration.ofSeconds(10))
            .method(method, body != null ? HttpRequest.BodyPublishers.ofString(body) : HttpRequest.BodyPublishers.noBody())
            .build(), HttpResponse.BodyHandlers.ofString());
    }
}
