package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.echo.http.EchoServer;
import org.mockserver.httpclient.SocketConnectionException;
import org.mockserver.model.MediaType;
import org.mockserver.socket.PortFactory;
import org.mockserver.verify.VerificationTimes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Every case in {@code test-fixtures/errors}, answered as a 10.x server answers it (JSON, because the client asks for
 * it) and as an older server does (text), reaches the caller as the same error with the server's own words.
 */
public class ServerErrorFixturesTest {

    private static final Path FIXTURES = Paths.get(System.getProperty("mockserver.errorFixturesDir", "../../test-fixtures/errors"));
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private EchoServer echoServer;
    private MockServerClient mockServerClient;

    @Before
    public void startServer() {
        echoServer = new EchoServer(false);
        mockServerClient = new MockServerClient("localhost", echoServer.getPort());
    }

    @After
    public void stopServer() {
        echoServer.stop();
    }

    private static List<JsonNode> fixtures() throws IOException {
        List<JsonNode> fixtures = new ArrayList<>();
        try (Stream<Path> files = Files.list(FIXTURES)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".json")).sorted().collect(Collectors.toList())) {
                fixtures.add(OBJECT_MAPPER.readTree(file.toFile()));
            }
        }
        assertThat(fixtures, not(empty()));
        return fixtures;
    }

    private static String operation(JsonNode fixture) {
        if (fixture.hasNonNull("operation")) {
            return fixture.path("operation").asText();
        }
        JsonNode request = fixture.path("request");
        return request.path("method").asText() + " " + request.path("path").asText().split("\\?")[0];
    }

    private static boolean isVerification(JsonNode fixture) {
        String operation = operation(fixture);
        return operation.equals("PUT /mockserver/verify") || operation.equals("PUT /mockserver/verifySequence");
    }

    // the operations this test has a real client call for; every other case goes through the same transport and
    // error factory by reset(), because the echo server answers any request with the fixture's answer
    private Throwable callFor(JsonNode fixture) {
        switch (operation(fixture)) {
            case "PUT /mockserver/expectation":
                return assertThrows(Throwable.class, () -> mockServerClient.when(request("/orders")).respond(response()));
            case "PUT /mockserver/verify":
                return assertThrows(Throwable.class, () -> mockServerClient.verify(request("/orders"), VerificationTimes.atLeast(1)));
            case "PUT /mockserver/verifySequence":
                return assertThrows(Throwable.class, () -> mockServerClient.verify(request("/login"), request("/orders")));
            default:
                return assertThrows(Throwable.class, () -> mockServerClient.reset());
        }
    }

    // every field of the fixture's problem must reach the client's problem, so a field the client drops fails here
    private static void assertProblemKept(String description, JsonNode expected, ServerErrorException.Problem actual) {
        expected.fieldNames().forEachRemaining(field -> {
            String value = expected.path(field).asText();
            switch (field) {
                case "kind":
                    assertThat(description, actual.getKind(), is(value));
                    break;
                case "schemaType":
                    assertThat(description, actual.getSchemaType(), is(value));
                    break;
                case "keyword":
                    assertThat(description, actual.getKeyword(), is(value));
                    break;
                case "location":
                    assertThat(description, actual.getLocation(), is(value));
                    break;
                case "pointer":
                    assertThat(description, actual.getPointer(), is(value));
                    break;
                case "message":
                    assertThat(description, actual.getMessage(), is(value));
                    break;
                case "hint":
                    assertThat(description, actual.getHint(), is(value));
                    break;
                case "expected":
                    assertThat(description, actual.getExpected(), is(value));
                    break;
                case "found":
                    assertThat(description, actual.getFound(), is(value));
                    break;
                default:
                    throw new AssertionError(description + ": the client keeps no problem field \"" + field + "\"");
            }
        });
    }

    @Test
    public void shouldRaiseEachJsonErrorWithTheServersText() throws IOException {
        for (JsonNode fixture : fixtures()) {
            JsonNode expected = fixture.path("response");
            String body = OBJECT_MAPPER.writeValueAsString(expected.path("json"));
            echoServer.withNextResponse(response()
                .withStatusCode(expected.path("status").asInt())
                .withBody(body, MediaType.JSON_UTF_8));

            Throwable thrown = callFor(fixture);

            String description = fixture.path("description").asText();
            assertThat(description, echoServer.getLastRequest().getFirstHeader("accept"), is("application/json"));
            if (expected.path("status").asInt() == 406 && isVerification(fixture)) {
                assertThat(description, thrown, instanceOf(AssertionError.class));
                assertThat(description, thrown.getMessage(), is(expected.path("json").path("text").asText()));
            } else {
                assertThat(description, thrown, instanceOf(ServerErrorException.class));
                assertThat(description, thrown, instanceOf(IllegalArgumentException.class));
                ServerErrorException error = (ServerErrorException) thrown;
                JsonNode json = expected.path("json");
                assertThat(description, error.getMessage(), is(json.path("text").asText()));
                assertThat(description, error.getStatus(), is(expected.path("status").asInt()));
                assertThat(description, error.getKind(), is(json.path("kind").asText()));
                assertThat(description, error.getFix(), is(json.path("fix").isMissingNode() ? null : json.path("fix").asText()));
                assertThat(description, error.getBody(), is(body));
                assertThat(description, OBJECT_MAPPER.readTree(error.getBody()), is(json));
                JsonNode problems = json.path("problems");
                assertThat(description, error.getProblems(), hasSize(problems.size()));
                for (int i = 0; i < problems.size(); i++) {
                    assertProblemKept(description, problems.get(i), error.getProblems().get(i));
                }
            }
        }
    }

    @Test
    public void shouldRaiseEachTextErrorFromAnOlderServerAsItWasSent() throws IOException {
        for (JsonNode fixture : fixtures()) {
            JsonNode expected = fixture.path("response");
            String text = expected.path("text").asText();
            echoServer.withNextResponse(response()
                .withStatusCode(expected.path("status").asInt())
                .withBody(text, MediaType.PLAIN_TEXT_UTF_8));

            Throwable thrown = callFor(fixture);

            String description = fixture.path("description").asText();
            assertThat(description, thrown.getMessage(), is(text));
            if (expected.path("status").asInt() == 406 && isVerification(fixture)) {
                assertThat(description, thrown, instanceOf(AssertionError.class));
            } else {
                assertThat(description, thrown, instanceOf(ServerErrorException.class));
                ServerErrorException error = (ServerErrorException) thrown;
                assertThat(description, error.getStatus(), is(expected.path("status").asInt()));
                assertThat(description, error.getKind(), nullValue());
                assertThat(description, error.getProblems(), empty());
                assertThat(description, error.getBody(), is(text));
            }
        }
    }

    @Test
    public void shouldRaiseAServerFaultWithoutTheRequest() {
        echoServer.withNextResponse(response().withStatusCode(500).withBody("{\"message\":\"boom\",\"kind\":\"INTERNAL_ERROR\",\"text\":\"boom\\nkind: INTERNAL_ERROR\"}", MediaType.JSON_UTF_8));

        ServerErrorException error = assertThrows(ServerErrorException.class, () -> mockServerClient.retrieveRecordedRequests(request("/secret")));

        assertThat(error, instanceOf(ClientException.class));
        assertThat(error.getMessage(), is("boom\nkind: INTERNAL_ERROR"));
        assertThat(error.getStatus(), is(500));
        assertThat(error.getKind(), is("INTERNAL_ERROR"));
    }

    @Test
    public void shouldUseAnOlderServersJsonErrorField() {
        echoServer.withNextResponse(response().withStatusCode(403).withBody("{\"error\":\"load generation not enabled\"}", MediaType.JSON_UTF_8));

        ServerErrorException error = assertThrows(ServerErrorException.class, () -> mockServerClient.startLoadScenarios("smoke"));

        assertThat(error.getMessage(), is("load generation not enabled"));
        assertThat(error.getStatus(), is(403));
        assertThat(error.getKind(), nullValue());
    }

    @Test
    public void shouldNameTheStatusWhenAnErrorHasNoBody() {
        echoServer.withNextResponse(response().withStatusCode(404));

        ServerErrorException error = assertThrows(ServerErrorException.class, () -> mockServerClient.verify(request("/orders"), VerificationTimes.atLeast(1)));

        assertThat(error.getMessage(), is("HTTP 404"));
        assertThat(error.getStatus(), is(404));
        assertThat(error.getBody(), is(""));
    }

    @Test
    public void shouldCapAVeryLongBodyAndMessage() {
        String exactlyMax = repeat('x', ServerErrorException.MAX_ERROR_BODY);
        echoServer.withNextResponse(response().withStatusCode(500).withBody(exactlyMax + repeat('x', 10)));

        ServerErrorException error = assertThrows(ServerErrorException.class, () -> mockServerClient.verify(request("/orders"), VerificationTimes.atLeast(1)));

        assertThat(error.getMessage(), is(exactlyMax + "\n[truncated by the client]"));
        assertThat(error.getBody(), is(exactlyMax + "\n[truncated by the client]"));

        echoServer.withNextResponse(response().withStatusCode(500).withBody(exactlyMax));

        ServerErrorException unchanged = assertThrows(ServerErrorException.class, () -> mockServerClient.verify(request("/orders"), VerificationTimes.atLeast(1)));

        assertThat(unchanged.getMessage(), is(exactlyMax));
        assertThat(unchanged.getBody(), is(exactlyMax));
    }

    @Test
    public void shouldReportAnExplainErrorThatIsNotJsonByItsStatus() {
        echoServer.withNextResponse(response().withStatusCode(502).withBody("<html>Bad Gateway</html>"));

        ServerErrorException error = assertThrows(ServerErrorException.class, () -> mockServerClient.explain("some-correlation-id"));

        assertThat(error.getStatus(), is(502));
        assertThat(error.getMessage(), is("<html>Bad Gateway</html>"));
    }

    private static String repeat(char character, int count) {
        char[] characters = new char[count];
        java.util.Arrays.fill(characters, character);
        return new String(characters);
    }

    @Test
    public void shouldFailAVerificationWhoseFailureHasNoBody() {
        echoServer.withNextResponse(response().withStatusCode(406));

        AssertionError failure = assertThrows(AssertionError.class, () -> mockServerClient.verify(request("/orders"), VerificationTimes.atLeast(1)));

        assertThat(failure.getMessage(), is("HTTP 406"));
    }

    @Test
    public void shouldReportAConnectionFailureFromVerifyAsOneNotAsAFailedVerification() throws IOException {
        int freePort = PortFactory.findFreePort();
        MockServerClient unreachable = new MockServerClient("localhost", freePort);

        assertThrows(SocketConnectionException.class, () -> unreachable.verify(request("/orders"), VerificationTimes.atLeast(1)));
        assertThrows(SocketConnectionException.class, () -> unreachable.verify(request("/login"), request("/orders")));
    }
}
