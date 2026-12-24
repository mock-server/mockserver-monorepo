package org.mockserver.netty.integration.mock;

import org.junit.AfterClass;
import org.junit.Before;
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
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A PUT /mockserver/expectation that reuses the id of an existing expectation, and whose request matcher cannot be
 * built, must be rejected with the existing expectation still stored and served exactly as it was.
 */
public class RejectedExpectationUpsertIntegrationTest {

    private static final String SPEC = "org/mockserver/openapi/openapi_petstore_example.json";
    private static final String UNREADABLE_SPEC = "file:/does/not/exist/" + RejectedExpectationUpsertIntegrationTest.class.getSimpleName() + ".json";
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static ClientAndServer mockServer;

    @BeforeClass
    public static void startServer() {
        mockServer = ClientAndServer.startClientAndServer();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    @Before
    public void reset() {
        mockServer.reset();
    }

    @Test
    public void rejectedUpsertKeepsTheExistingOpenApiExpectation() throws Exception {
        assertThat(send("PUT", "/mockserver/expectation", openApiExpectation(SPEC, "original")).statusCode(), is(201));
        assertThat(send("GET", "/v1/pets", null).body(), is("original"));

        HttpResponse<String> rejected = send("PUT", "/mockserver/expectation", openApiExpectation(UNREADABLE_SPEC, "replacement"));
        assertThat(rejected.statusCode(), is(400));
        assertThat(rejected.body(), containsString("Unable to load API spec"));
        // the same rejected definition is rejected again rather than accepted as unchanged
        assertThat(send("PUT", "/mockserver/expectation", openApiExpectation(UNREADABLE_SPEC, "replacement")).statusCode(), is(400));

        HttpResponse<String> served = send("GET", "/v1/pets", null);
        assertThat(served.statusCode(), is(200));
        assertThat(served.body(), is("original"));
        assertThat(send("GET", "/not/in/the/spec", null).statusCode(), is(404));
        HttpResponse<String> active = send("PUT", "/mockserver/retrieve?type=active_expectations", null);
        assertThat(active.body(), containsString("\"specUrlOrPayload\" : \"" + SPEC + "\""));
        assertThat(active.body(), containsString("\"body\" : \"original\""));
    }

    @Test
    public void rejectedUpsertKeepsTheExistingHttpExpectation() throws Exception {
        String existing = "{\"id\":\"one\",\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"body\":\"original\"}}";
        assertThat(send("PUT", "/mockserver/expectation", existing).statusCode(), is(201));

        assertThat(send("PUT", "/mockserver/expectation", openApiExpectation(UNREADABLE_SPEC, "replacement")).statusCode(), is(400));

        assertThat(send("GET", "/a", null).body(), is("original"));
        assertThat(send("GET", "/v1/pets", null).statusCode(), is(404));
        assertThat(send("GET", "/anything/else", null).statusCode(), is(404));
    }

    private static String openApiExpectation(String spec, String body) {
        return "{\"id\":\"one\",\"httpRequest\":{\"specUrlOrPayload\":\"" + spec + "\",\"operationId\":\"listPets\"},\"httpResponse\":{\"body\":\"" + body + "\"}}";
    }

    private static HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getPort() + path))
            .timeout(Duration.ofSeconds(30))
            .method(method, body != null ? HttpRequest.BodyPublishers.ofString(body) : HttpRequest.BodyPublishers.noBody());
        if (body != null) {
            builder.header("content-type", "application/json");
        }
        return HTTP_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
