package org.mockserver.netty.errors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.integration.ClientAndServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.integration.ClientAndServer.startClientAndServer;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * The contract every control-plane error keeps, checked against a running server.
 * <ul>
 *     <li>Every operation in the REST API specification has a case in {@code test-fixtures/errors} or is listed in
 *     {@code pending-operations.txt}, so a new operation without a case fails.</li>
 *     <li>Each case is answered exactly as its golden file says, with no {@code Accept} header, with
 *     {@code Accept: text/plain} and with {@code Accept: application/json}, and keeps the house format: the required
 *     fields, the first text line is the message, the limits, no class names or server paths.</li>
 *     <li>A JSON error keeps every field 9.4.1 sent for it, which a case lists in {@code legacyJsonFields}.</li>
 *     <li>No credential of the request or of recorded traffic reaches an error body, with {@code redactSecretsInLog}
 *     on or off; control and bidirectional characters are escaped; a huge input gives a bounded error.</li>
 * </ul>
 * Run with {@code -Dmockserver.updateErrorFixtures=true} to rewrite the golden files from the server's answers, then
 * review the diff.
 */
public class ErrorContractTest {

    private static final Path FIXTURES = Paths.get("../../test-fixtures/errors");
    private static final String SPEC = "org/mockserver/openapi/mock-server-openapi-embedded-model.yaml";
    private static final String PENDING = "org/mockserver/netty/errors/pending-operations.txt";
    private static final boolean UPDATE = Boolean.getBoolean("mockserver.updateErrorFixtures");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final Pattern CLASS_NAME = Pattern.compile("\\b(?:java|javax|jakarta|com|org|io|net)\\.[a-z]\\w*\\.(?:\\w+\\.)*[A-Z]\\w*|Exception:");
    private static final Pattern SERVER_PATH = Pattern.compile("(?:^|[\\s\"'(=])(?:/Users/|/home/|/private/|/var/|/tmp/|/etc/|[A-Z]:\\\\)");
    private static final Set<String> HTTP_METHODS = Set.of("get", "put", "post", "delete", "patch", "head", "options");

    private static ClientAndServer server;

    @BeforeClass
    public static void startServer() {
        server = startClientAndServer();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(server);
    }

    @Test
    public void shouldHaveACaseForEveryOperationOrListItAsPending() throws Exception {
        Set<String> operations = specOperations();
        Set<String> covered = new TreeSet<>();
        List<String> misattributed = new ArrayList<>();
        for (Fixture fixture : fixtures()) {
            if (fixture.operation().isEmpty()) {
                continue;
            }
            covered.add(fixture.operation());
            if (!fixture.requestsItsOperationsPath()) {
                misattributed.add(fixture.name + " names " + fixture.operation());
            }
        }
        Set<String> pending = pendingOperations();

        assertThat("cases whose request path is not the path of the operation they name", misattributed, is(empty()));

        assertThat("operations both covered and pending - delete them from " + PENDING, intersection(covered, pending), is(empty()));
        assertThat("cases for operations the specification does not have", difference(covered, operations), is(empty()));
        assertThat("pending operations the specification does not have - delete them from " + PENDING, difference(pending, operations), is(empty()));
        assertThat("operations with no error case - add one to test-fixtures/errors, or list it in " + PENDING, difference(difference(operations, covered), pending), is(empty()));
        assertThat("unit 1 covers expectation and verification", covered, hasItems("PUT /mockserver/expectation", "PUT /mockserver/verify", "PUT /mockserver/verifySequence"));
    }

    @Test
    public void shouldAnswerEachCaseAsItsGoldenFilesSay() throws Exception {
        List<String> mismatches = new ArrayList<>();
        for (Fixture fixture : fixtures()) {
            server.reset();
            ObjectNode undo = configureFor(fixture);
            HttpResponse<String> none;
            HttpResponse<String> text;
            HttpResponse<String> json;
            try {
                none = send(fixture.method, fixture.path, fixture.body, null);
                text = send(fixture.method, fixture.path, fixture.body, "text/plain");
                json = send(fixture.method, fixture.path, fixture.body, "application/json");
            } finally {
                if (undo != null) {
                    configure(undo.toString());
                }
            }
            if (UPDATE) {
                fixture.write(none, text, json);
                continue;
            }
            JsonNode expected = fixture.response;
            String name = fixture.name;
            JsonNode answered = fixture.normalised(JSON.readTree(json.body()));
            for (JsonNode legacy : fixture.root.path("legacyJsonFields")) {
                if (!answered.hasNonNull(legacy.asText())) {
                    mismatches.add(name + " json lacks " + legacy.asText() + ", which 9.4.1 sent");
                }
            }
            check(mismatches, name + " status", none.statusCode(), expected.path("status").asInt());
            check(mismatches, name + " status with Accept", Arrays.asList(text.statusCode(), json.statusCode()), Arrays.asList(none.statusCode(), none.statusCode()));
            check(mismatches, name + " content type without Accept", contentType(none), expected.path("contentTypeWithoutAccept").asText());
            check(mismatches, name + " content type for Accept: text/plain", contentType(text), "text/plain; charset=utf-8");
            check(mismatches, name + " content type for Accept: application/json", contentType(json), "application/json; charset=utf-8");
            check(mismatches, name + " text", text.body(), expected.path("text").asText());
            if (expected.path("contentTypeWithoutAccept").asText().startsWith("application/json")) {
                check(mismatches, name + " body without Accept", fixture.normalised(JSON.readTree(none.body())), answered);
            } else {
                check(mismatches, name + " body without Accept", none.body(), expected.path("text").asText());
            }
            check(mismatches, name + " json", answered, expected.path("json"));
            assertHouseFormat(name, none.statusCode(), JSON.readTree(json.body()), text.body());
        }
        assertThat(String.join("\n", mismatches), mismatches, is(empty()));
    }

    @Test
    public void shouldNeverShowARecordedCredentialInAFailedVerification() throws Exception {
        for (boolean redactSecretsInLog : new boolean[]{false, true}) {
            server.reset();
            setRedaction(redactSecretsInLog);
            try {
                HTTP.send(HttpRequest.newBuilder()
                    .uri(URI.create(base() + "/secret?api_key=SECRETMARKER-QUERY-4&page=1"))
                    .header("Authorization", "Bearer SECRETMARKER-AUTH-1")
                    .header("Cookie", "session=SECRETMARKER-COOKIE-2")
                    .header("X-Api-Key", "SECRETMARKER-APIKEY-3")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());

                for (String[] call : new String[][]{
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/secret\", \"headers\": {\"Authorization\": [\"Bearer something-else-9\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/secret\"}, \"times\": {\"atLeast\": 2}}"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/secret\"}, {\"path\": \"/other\"}]}"}
                }) {
                    for (String accept : new String[]{null, "text/plain", "application/json"}) {
                        HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                        String context = call[0] + " redactSecretsInLog=" + redactSecretsInLog + " Accept=" + accept + ":\n" + response.body();
                        assertThat(context, response.statusCode(), is(406));
                        assertThat(context, response.body(), not(containsString("SECRETMARKER")));
                        assertThat(context, response.body(), containsString("***REDACTED***"));
                    }
                }
            } finally {
                setRedaction(false);
            }
        }
    }

    @Test
    public void shouldNeverEchoACredentialFromARejectedRequest() throws Exception {
        for (String[] call : new String[][]{
            {"/mockserver/expectation", "{\"httpRequest\": {\"path\": \"/x\", \"headers\": {\"Authorization\": [\"Bearer SECRETMARKER-AUTH-5\"]}, \"paht\": \"/y\"}, \"httpResponse\": {}}"},
            {"/mockserver/expectation", "{\"httpRequest\": {\"path\": \"/x\", \"headers\": {\"Authorization\": 5, \"X-Token\": [\"Bearer SECRETMARKER-AUTH-6\"]}}, \"httpResponse\": {}}"},
            {"/mockserver/expectation", "{\"httpRequest\": {\"headers\": {\"Authorization\": [\"Bearer SECRETMARKER-AUTH-7\"]}"},
            {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/x\", \"headers\": {\"Authorization\": [\"Bearer SECRETMARKER-AUTH-8\"]}}, \"times\": {\"atLeast\": \"many\"}}"}
        }) {
            for (String accept : new String[]{null, "text/plain", "application/json"}) {
                HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                String context = call[1] + " Accept=" + accept + ":\n" + response.body();
                assertThat(context, response.statusCode(), is(400));
                assertThat(context, response.body(), not(containsString("SECRETMARKER")));
            }
        }
    }

    @Test
    public void shouldMaskRecordedCredentialsBeforeTheReportIsBuilt() throws Exception {
        String longToken = "LONGMARKER-" + "k".repeat(1_100);
        String plainBody = "{\"pin\":\"PINMARKER-PLAIN-8877\",\"copy\":\"Bearer TOKENMARKER-12345678\"}";
        String octetBody = "{\"pin\":\"PINMARKER-OCTET-1\"}";
        String formBody = "username=bob&pin=PINMARKER-FORM-5566";
        for (boolean redactSecretsInLog : new boolean[]{false, true}) {
            server.reset();
            configure("{\"redactSecretsInLog\": " + redactSecretsInLog + ", \"fixtureBodyRedactFields\": \"pin\"}");
            try {
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/long"))
                    .header("Authorization", "Bearer " + longToken).header("X-Api-Key", "APIKEYMARKER-" + "a".repeat(700))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/plain"))
                    .header("Content-Type", "text/plain").header("Authorization", "Bearer TOKENMARKER-12345678")
                    .POST(HttpRequest.BodyPublishers.ofString(plainBody)).build(), HttpResponse.BodyHandlers.ofString());
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/octet"))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(octetBody.getBytes(StandardCharsets.UTF_8))).build(), HttpResponse.BodyHandlers.ofString());
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/form"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody)).build(), HttpResponse.BodyHandlers.ofString());

                for (String[] call : new String[][]{
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/plain\", \"headers\": {\"Authorization\": [\"Bearer other-9\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/long\"}, \"times\": {\"atLeast\": 2}}"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/octet\"}, {\"path\": \"/long\"}]}"}
                }) {
                    for (String accept : new String[]{null, "text/plain", "application/json"}) {
                        HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                        String body = response.body();
                        String context = call[1] + " redactSecretsInLog=" + redactSecretsInLog + " Accept=" + accept + ":\n" + body;
                        assertThat(context, response.statusCode(), is(406));
                        assertThat(context, body, containsString("/form"));
                        assertThat(context, body, containsString("username=bob"));
                        assertThat(context, body, not(containsString("MARKER")));
                        for (String raw : new String[]{plainBody, octetBody, formBody}) {
                            assertThat(context, body, not(containsString(Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)))));
                        }
                    }
                }
            } finally {
                configure("{\"redactSecretsInLog\": false, \"fixtureBodyRedactFields\": \"\"}");
            }
        }
    }

    /**
     * A verification often names the credential it expects: the failure masks it on the expected side too, and
     * matches the raw values, so a header that matched is not reported as differing.
     */
    @Test
    public void shouldMaskTheVerificationsOwnCredentialsAndDiffTheOriginals() throws Exception {
        String token = "Bearer OWNMARKER-TOKEN-123456";
        for (boolean redactSecretsInLog : new boolean[]{false, true}) {
            server.reset();
            setRedaction(redactSecretsInLog);
            try {
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/same")).header("Authorization", token).GET().build(), HttpResponse.BodyHandlers.ofString());
                String sameHeader = "\"headers\": {\"Authorization\": [\"" + token + "\"]}";
                String[][] calls = {
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/same\", " + sameHeader + "}, \"times\": {\"atLeast\": 2}}", "count"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"method\": \"POST\", \"path\": \"/same\", " + sameHeader + "}, \"times\": {\"atLeast\": 1}}", "method"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/same\", \"headers\": {\"Authorization\": [\"Bearer OWNMARKER-OTHER-654321\"]}}, \"times\": {\"atLeast\": 1}}", "credential"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/same\", " + sameHeader + "}, {\"path\": \"/never\", \"headers\": {\"X-Api-Key\": [\"OWNMARKER-APIKEY-4455\"]}}]}", "sequence"},
                    {"/mockserver/verify", "{\"httpResponse\": {\"headers\": {\"Set-Cookie\": [\"s=OWNMARKER-SETCOOKIE-99\"]}}, \"times\": {\"atLeast\": 1}}", "response"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/same\"}], \"httpResponses\": [{\"headers\": {\"Set-Cookie\": [\"s=OWNMARKER-SETCOOKIE-98\"]}}]}", "response sequence"}
                };
                for (String[] call : calls) {
                    for (String accept : new String[]{null, "text/plain", "application/json"}) {
                        HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                        String shown = "application/json".equals(accept) ? JSON.readTree(response.body()).path("text").asText() : response.body();
                        String context = call[2] + " redactSecretsInLog=" + redactSecretsInLog + " Accept=" + accept + ":\n" + response.body();
                        assertThat(context, response.statusCode(), is(406));
                        assertThat(context, response.body(), not(containsString("OWNMARKER")));
                        String diff = shown.contains("closest match diff:") ? shown.substring(shown.indexOf("closest match diff:")) : "";
                        switch (call[2]) {
                            case "count":
                                assertThat(context, diff, is(""));
                                break;
                            case "method":
                                assertThat(context, diff, not(containsString("headers:")));
                                assertThat(context, shown, not(containsString("differs in: method, headers")));
                                break;
                            case "sequence":
                                assertThat(context, diff, not(containsString("headers:")));
                                break;
                            case "credential":
                                assertThat(context, diff, containsString("headers:"));
                                break;
                            default:
                                break;
                        }
                    }
                }
            } finally {
                setRedaction(false);
            }
        }
    }

    /**
     * The closest-match diff is printed from masked copies, so a credential of any length never shows in it: a long
     * token and header that a text search would see only cut short, and cookie and header values too short to search for.
     */
    @Test
    public void shouldNeverShowACredentialInTheClosestMatchDiffWhateverItsLength() throws Exception {
        String longToken = "LONGJWTMARKER" + "p".repeat(1_100);
        String hugeKey = "HUGEKEYMARKER" + "h".repeat(5_000);
        for (boolean redactSecretsInLog : new boolean[]{false, true}) {
            server.reset();
            setRedaction(redactSecretsInLog);
            try {
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/diff")).header("Authorization", "Bearer " + longToken)
                    .header("X-Api-Key", hugeKey).header("Cookie", "sid=Qk7mZ9").GET().build(), HttpResponse.BodyHandlers.ofString());
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/short")).header("Authorization", "Qx7").GET().build(), HttpResponse.BodyHandlers.ofString());
                send("PUT", "/mockserver/expectation", "{\"httpRequest\": {\"path\": \"/cookie\"}, \"httpResponse\": {\"headers\": {\"Set-Cookie\": [\"s=" + longToken + "\"], \"X-Api-Key\": [\"Wz4\"]}}}", null);
                HTTP.send(HttpRequest.newBuilder().uri(URI.create(base() + "/cookie")).GET().build(), HttpResponse.BodyHandlers.ofString());
                String[][] calls = {
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/diff\", \"headers\": {\"Authorization\": [\"Bearer OTHERTOKEN-1\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/diff\", \"headers\": {\"X-Api-Key\": [\"OTHERTOKEN-2\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/diff\", \"cookies\": {\"sid\": \"Jv3rT8\"}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/short\", \"headers\": {\"Authorization\": [\"Zk4\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/diff\", \"headers\": {\"Authorization\": [\"Bearer OTHERTOKEN-3\"]}}]}"},
                    {"/mockserver/verify", "{\"httpResponse\": {\"headers\": {\"Set-Cookie\": [\"s=OTHERTOKEN-4\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verify", "{\"httpResponse\": {\"headers\": {\"X-Api-Key\": [\"Yq2\"]}}, \"times\": {\"atLeast\": 1}}"},
                    {"/mockserver/verifySequence", "{\"httpRequests\": [{\"path\": \"/cookie\"}], \"httpResponses\": [{\"headers\": {\"Set-Cookie\": [\"s=OTHERTOKEN-5\"]}}]}"}
                };
                for (String[] call : calls) {
                    for (String accept : new String[]{null, "application/json"}) {
                        HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                        String context = call[1] + " redactSecretsInLog=" + redactSecretsInLog + " Accept=" + accept + ":\n" + response.body();
                        assertThat(context, response.statusCode(), is(406));
                        for (String secret : new String[]{"LONGJWTMARKER", "HUGEKEYMARKER", "OTHERTOKEN", "Qk7mZ9", "Jv3rT8", "Qx7", "Zk4", "Wz4", "Yq2", "pppppppp", "hhhhhhhh"}) {
                            assertThat(context, response.body(), not(containsString(secret)));
                        }
                        assertThat(context, response.body(), containsString("closest match diff:"));
                    }
                }
            } finally {
                setRedaction(false);
            }
        }
    }

    @Test
    public void shouldNeverEchoAnUnquotedWordInABodyThatIsNotJson() throws Exception {
        String[][] calls = {
            {"/mockserver/expectation", "{\"httpRequest\": {\"path\": \"/a\", \"headers\": {\"X-Api-Key\": [sk_live_SECRETUNQUOTED123456]}}, \"httpResponse\": {}}"},
            {"/mockserver/verify", "{\"httpRequest\": {\"path\": \"/a\", \"headers\": {\"Authorization\": [a1b2c3d4e5f6SECRETHEX]}}}"},
            {"/mockserver/verifySequence", "{\"httpRequests\": [{\"headers\": {\"Authorization\": [ab'SECRETAPOS-1]}}]}"}
        };
        for (String[] call : calls) {
            for (String accept : new String[]{null, "text/plain", "application/json"}) {
                HttpResponse<String> response = send("PUT", call[0], call[1], accept);
                String context = call[0] + " Accept=" + accept + ":\n" + response.body();
                assertThat(context, response.statusCode(), is(400));
                assertThat(context, response.body(), not(containsString("SECRET")));
                assertThat(context, response.body(), containsString("not valid JSON at line 1, column "));
            }
        }
    }

    @Test
    public void shouldHideEveryValueOfADocumentTooLargeToCheckForCredentials() throws Exception {
        StringBuilder body = new StringBuilder("{\"httpRequest\": {\"path\": \"/a\", \"body\": {\"type\": \"JSON\", \"json\": [");
        for (int i = 0; i < 100_010; i++) {
            body.append(i == 0 ? "0" : ",0");
        }
        body.append("]}, \"headers\": {\"Authorization\": [24681357913579]}}, \"httpResponse\": {}}");
        for (String accept : new String[]{null, "application/json"}) {
            HttpResponse<String> response = send("PUT", "/mockserver/expectation", body.toString(), accept);
            assertThat(response.body(), response.statusCode(), is(400));
            assertThat(response.body(), not(containsString("24681357913579")));
            assertThat(response.body(), containsString("too large to check for credentials"));
        }
    }

    /**
     * A credential header, cookie or query parameter in each position a request matcher takes it, in the object form
     * and the list form, with each type of value a mistake can give it: none is shown, in {@code message} or anywhere.
     */
    @Test
    public void shouldNeverEchoACredentialWhateverItsPositionOrType() throws Exception {
        String[][] positions = {
            {"headers", "{\"Authorization\": %s}"},
            {"headers", "[{\"name\": \"X-Api-Key\", \"values\": %s}]"},
            {"cookies", "{\"session\": %s}"},
            {"cookies", "[{\"name\": \"session\", \"value\": %s}]"},
            {"queryStringParameters", "{\"api_key\": %s}"},
            {"queryStringParameters", "[{\"name\": \"api_key\", \"values\": %s}]"}
        };
        String[] values = {"\"SECRETMARKER-S-%d\"", "98765432%d", "[98765432%d]", "[{\"not\": \"SECRETMARKER-O-%d\"}]", "{\"x\": \"SECRETMARKER-N-%d\"}", "[true, \"SECRETMARKER-L-%d\"]"};
        List<String> leaks = new ArrayList<>();
        int marker = 1000;
        for (String[] position : positions) {
            for (String value : values) {
                String secret = String.format(value, ++marker);
                String field = String.format(position[1], secret);
                String body = "{\"httpRequest\": {\"path\": \"/x\", \"paht\": \"/y\", \"" + position[0] + "\": " + field + "}, \"httpResponse\": {}}";
                for (String accept : new String[]{null, "application/json"}) {
                    HttpResponse<String> response = send("PUT", "/mockserver/expectation", body, accept);
                    if (response.statusCode() != 400 || response.body().contains("SECRETMARKER") || response.body().contains("98765432" + marker)) {
                        leaks.add(body + " Accept=" + accept + " -> " + response.statusCode() + ":\n" + response.body());
                    }
                }
            }
        }
        assertThat(String.join("\n\n", leaks), leaks, is(empty()));
    }

    @Test
    public void shouldEscapeControlAndBidiCharacters() throws Exception {
        String body = "{\"httpRequest\": {\"pa\\u001b[31mth\\u202E\\u2066\": \"/x\\u0085\"}, \"httpResponse\": {}}";
        for (String accept : new String[]{"text/plain", "application/json"}) {
            HttpResponse<String> response = send("PUT", "/mockserver/expectation", body, accept);
            String shown = "application/json".equals(accept) ? allText(JSON.readTree(response.body())) : response.body();
            assertThat(response.body(), response.statusCode(), is(400));
            for (String raw : new String[]{"\u001b", "\u202e", "\u2066", "\u0085"}) {
                assertThat(response.body(), shown, not(containsString(raw)));
            }
            assertThat(response.body(), shown, containsString("\\u001b[31m"));
        }
    }

    @Test
    public void shouldGiveABoundedErrorForAHugeInput() throws Exception {
        StringBuilder huge = new StringBuilder("[");
        String longValue = "v".repeat(2_000);
        for (int i = 0; i < 2_000; i++) {
            huge.append(i == 0 ? "" : ",").append("{\"httpRequest\": {\"paht\": \"").append(longValue).append("\", \"path\": 5}, \"httpResponse\": {}}");
        }
        huge.append("]");

        long started = System.nanoTime();
        HttpResponse<String> text = send("PUT", "/mockserver/expectation", huge.toString(), "text/plain");
        HttpResponse<String> json = send("PUT", "/mockserver/expectation", huge.toString(), "application/json");
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(text.statusCode(), is(400));
        assertThat(text.body().length(), lessThanOrEqualTo(MockServerError.MAX_TEXT_CHARACTERS));
        assertThat(text.body(), not(containsString(longValue)));
        JsonNode error = JSON.readTree(json.body());
        assertThat(error.path("problems").size(), lessThanOrEqualTo(MockServerError.MAX_PROBLEMS));
        assertThat(error.path("message").asText().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(json.body().length(), lessThan(3 * MockServerError.MAX_TEXT_CHARACTERS));
        assertThat("a huge rejected request is answered quickly, took " + elapsedMillis + "ms", elapsedMillis, lessThan(60_000L));
    }

    private static void assertHouseFormat(String name, int status, JsonNode json, String text) {
        String message = json.path("message").asText();
        assertThat(name, message, not(emptyString()));
        assertThat(name, json.path("error").asText(), is(message));
        ErrorKind kind = ErrorKind.valueOf(json.path("kind").asText());
        assertThat(name, json.path("docs").asText(), is(kind.docs()));
        assertThat(name, json.path("text").asText(), is(text));
        assertThat(name + " first line is the message", text.split("\n", 2)[0], kind == ErrorKind.VERIFICATION_FAILED ? startsWith(message) : is(message));
        assertThat(name + " status", status, is(kind.status()));
        if (status < 500) {
            boolean hint = false;
            for (JsonNode problem : json.path("problems")) {
                hint |= problem.hasNonNull("hint");
            }
            assertThat(name + " gives a fix or a hint", hint || json.hasNonNull("fix"), is(true));
        }
        assertThat(name, message.length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(name, json.path("problems").size(), lessThanOrEqualTo(MockServerError.MAX_PROBLEMS));
        if (kind != ErrorKind.VERIFICATION_FAILED) {
            assertThat(name, text.length(), lessThanOrEqualTo(MockServerError.MAX_TEXT_CHARACTERS));
        }
        assertThat(name + " names no class", CLASS_NAME.matcher(text).find(), is(false));
        assertThat(name + " names no server path", SERVER_PATH.matcher(text).find(), is(false));
    }

    // every string value in the document, decoded, so an escape the JSON writer added does not hide a raw character
    private static String allText(JsonNode node) {
        StringBuilder text = new StringBuilder();
        if (node.isTextual()) {
            text.append(node.asText()).append('\n');
        }
        node.forEach(child -> text.append(allText(child)));
        node.fieldNames().forEachRemaining(field -> text.append(field).append('\n'));
        return text.toString();
    }

    private static void check(List<String> mismatches, String what, Object actual, Object expected) {
        if (!Objects.equals(actual, expected)) {
            mismatches.add(what + ":\n  expected: " + expected + "\n  actual:   " + actual);
        }
    }

    private static String contentType(HttpResponse<String> response) {
        return response.headers().firstValue("content-type").orElse("");
    }

    private static String base() {
        return "http://localhost:" + server.getPort();
    }

    private static HttpResponse<String> send(String method, String path, String body, String accept) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(base() + path))
            .timeout(Duration.ofSeconds(60))
            .method(method, body == null || body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (accept != null) {
            builder.header("Accept", accept);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void setRedaction(boolean redactSecretsInLog) throws Exception {
        configure("{\"redactSecretsInLog\": " + redactSecretsInLog + "}");
    }

    // applies a case's "configuration" for that case only, returning the settings that put it back
    private static ObjectNode configureFor(Fixture fixture) throws Exception {
        JsonNode setup = fixture.root.path("configuration");
        if (!setup.isObject()) {
            return null;
        }
        JsonNode before = JSON.readTree(send("GET", "/mockserver/configuration", "", null).body());
        ObjectNode undo = JSON.createObjectNode();
        setup.fieldNames().forEachRemaining(name -> undo.set(name, before.has(name) ? before.get(name)
            : setup.get(name).isBoolean() ? BooleanNode.valueOf(!setup.get(name).booleanValue()) : NullNode.getInstance()));
        configure(setup.toString());
        return undo;
    }

    private static void configure(String configuration) throws Exception {
        HttpResponse<String> response = send("PUT", "/mockserver/configuration", configuration, null);
        assertThat(response.body(), response.statusCode(), is(200));
    }

    private static Set<String> specOperations() throws IOException {
        try (InputStream spec = ErrorContractTest.class.getClassLoader().getResourceAsStream(SPEC)) {
            assertThat("the embedded REST API specification is on the classpath", spec, notNullValue());
            JsonNode paths = new ObjectMapper(new YAMLFactory()).readTree(spec).path("paths");
            Set<String> operations = new TreeSet<>();
            paths.fields().forEachRemaining(path -> path.getValue().fieldNames().forEachRemaining(method -> {
                if (HTTP_METHODS.contains(method)) {
                    operations.add(method.toUpperCase(Locale.ROOT) + " " + path.getKey());
                }
            }));
            assertThat("found the operations", operations.size(), greaterThan(100));
            return operations;
        }
    }

    private static Set<String> pendingOperations() throws IOException {
        try (InputStream pending = ErrorContractTest.class.getClassLoader().getResourceAsStream(PENDING)) {
            assertThat(PENDING + " is on the classpath", pending, notNullValue());
            return new String(pending.readAllBytes(), StandardCharsets.UTF_8).lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static Set<String> intersection(Set<String> a, Set<String> b) {
        Set<String> result = new TreeSet<>(a);
        result.retainAll(b);
        return result;
    }

    private static Set<String> difference(Set<String> a, Set<String> b) {
        Set<String> result = new TreeSet<>(a);
        result.removeAll(b);
        return result;
    }

    private static List<Fixture> fixtures() throws IOException {
        try (Stream<Path> files = Files.list(FIXTURES)) {
            List<Fixture> fixtures = new ArrayList<>();
            for (Path file : files.filter(file -> file.toString().endsWith(".json")).sorted().collect(Collectors.toList())) {
                fixtures.add(new Fixture(file));
            }
            assertThat("found the error fixtures in " + FIXTURES.toAbsolutePath(), fixtures, not(empty()));
            return fixtures;
        }
    }

    private static final class Fixture {
        private final Path file;
        private final String name;
        private final ObjectNode root;
        private final String method;
        private final String path;
        private final String body;
        private final JsonNode response;

        Fixture(Path file) throws IOException {
            this.file = file;
            this.name = file.getFileName().toString();
            this.root = (ObjectNode) JSON.readTree(file.toFile());
            JsonNode request = root.path("request");
            this.method = request.path("method").asText();
            this.path = request.path("path").asText();
            this.body = request.path("body").asText();
            this.response = root.path("response");
        }

        // the operation is the request's method and path, or what the case names when its path fills in a template
        String operation() {
            return root.hasNonNull("operation") ? root.get("operation").asText() : method + " " + path.replaceFirst("\\?.*$", "");
        }

        // an operation a case names must be the one its request is sent to, whatever method it uses
        boolean requestsItsOperationsPath() {
            String template = operation().substring(operation().indexOf(' ') + 1);
            String pattern = Arrays.stream(template.split("\\{[^/}]+}", -1)).map(Pattern::quote).collect(Collectors.joining("[^/]+"));
            return path.replaceFirst("\\?.*$", "").matches(pattern);
        }

        // a timestamp, and a correlationId the server made up rather than one the request named, differ on every run
        JsonNode normalised(JsonNode json) {
            if (!json.isObject()) {
                return json;
            }
            ObjectNode copy = ((ObjectNode) json).deepCopy();
            if (copy.path("timestamp").isTextual()) {
                try {
                    java.time.Instant.parse(copy.get("timestamp").asText());
                    copy.put("timestamp", "<timestamp>");
                } catch (java.time.format.DateTimeParseException notAnInstant) {
                    // left as it is, so the difference is reported
                }
            }
            String correlationId = copy.path("correlationId").asText("");
            if (!correlationId.isEmpty() && !path.contains(correlationId) && !body.contains(correlationId)) {
                copy.put("correlationId", "<correlationId>");
            }
            return copy;
        }

        void write(HttpResponse<String> none, HttpResponse<String> text, HttpResponse<String> json) throws IOException {
            ObjectNode written = JSON.createObjectNode();
            written.put("status", none.statusCode());
            written.put("contentTypeWithoutAccept", contentType(none));
            written.put("text", text.body());
            written.set("json", normalised(JSON.readTree(json.body())));
            root.set("response", written);
            Files.write(file, (JSON.writerWithDefaultPrettyPrinter().with(SerializationFeature.INDENT_OUTPUT).writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}
