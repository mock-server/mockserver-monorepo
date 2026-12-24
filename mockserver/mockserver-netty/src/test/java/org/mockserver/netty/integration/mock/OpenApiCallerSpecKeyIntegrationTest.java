package org.mockserver.netty.integration.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.OpenAPIExpectation.openAPIExpectation;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A caller-supplied {@code specKey} on every route that imports a spec: re-importing an edited inline spec under the
 * same key replaces the previous version, specs under different keys stay apart, no key behaves exactly as before, and
 * an invalid key is rejected with a 400 and imports nothing.
 */
public class OpenApiCallerSpecKeyIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String RULE = "a specKey must be 1 to 64 characters, each a letter, digit, '.', '_' or '-', starting with a letter or digit";

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static HttpClient httpClient;

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration());
        mockServerClient = new MockServerClient("localhost", mockServer.getLocalPort());
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    @Before
    public void resetServer() throws Exception {
        assertThat(put("/mockserver/reset", "").statusCode(), is(200));
    }

    /**
     * An inline spec, title "Inventory", whose operations each answer {@code GET /<operationId>} with a text example;
     * each operation is written {@code operationId=example}.
     */
    private static String spec(String version, String... operations) {
        StringBuilder spec = new StringBuilder("openapi: 3.0.0\ninfo:\n  title: Inventory\n  version: \"" + version + "\"\npaths:\n");
        for (String operation : operations) {
            String[] parts = operation.split("=");
            spec.append("  /").append(parts[0]).append(":\n")
                .append("    get:\n")
                .append("      operationId: ").append(parts[0]).append("\n")
                .append("      responses:\n")
                .append("        \"200\":\n")
                .append("          description: ok\n")
                .append("          content:\n")
                .append("            text/plain:\n")
                .append("              example: ").append(parts[1]).append("\n");
        }
        return spec.toString();
    }

    private static String importBody(String spec, String specKey) throws Exception {
        ObjectNode body = OBJECT_MAPPER.createObjectNode().put("specUrlOrPayload", spec);
        if (specKey != null) {
            body.put("specKey", specKey);
        }
        return OBJECT_MAPPER.writeValueAsString(body);
    }

    @Test
    public void shouldReplaceTheOldVersionWhenAnEditedInlineSpecIsReimportedUnderTheSameKey() throws Exception {
        assertThat(put("/mockserver/openapi", importBody(spec("1", "listItems=v1-list", "getItem=v1-get"), "inventory")).statusCode(), is(201));
        assertThat(get("/listItems").body(), is("v1-list"));

        HttpResponse<String> reimported = put("/mockserver/openapi?responseBody=ids", importBody(spec("2", "listItems=v2-list", "createItem=v2-create"), "inventory"));

        assertThat(reimported.statusCode(), is(201));
        assertThat(OBJECT_MAPPER.readTree(reimported.body()).toString(), is("{\"ids\":[\"openapi:key=inventory:listItems\",\"openapi:key=inventory:createItem\"]}"));
        assertThat(activeExpectationIds(), is(Set.of("openapi:key=inventory:listItems", "openapi:key=inventory:createItem")));
        assertThat("the edited version answers, not the old one", get("/listItems").body(), is("v2-list"));
        assertThat("an operation removed from the spec is pruned", get("/getItem").statusCode(), is(404));
        assertThat(get("/createItem").body(), is("v2-create"));
    }

    @Test
    public void shouldAcceptTheKeyAsAQueryParameter() throws Exception {
        assertThat(put("/mockserver/openapi?specKey=inventory", importBody(spec("1", "listItems=v1-list", "getItem=v1-get"), null)).statusCode(), is(201));
        assertThat(put("/mockserver/openapi?specKey=inventory", importBody(spec("2", "listItems=v2-list"), "inventory")).statusCode(), is(201));

        assertThat(activeExpectationIds(), is(Set.of("openapi:key=inventory:listItems")));
        assertThat(get("/listItems").body(), is("v2-list"));
    }

    @Test
    public void shouldReplaceTheOldVersionThroughTheJavaClient() {
        mockServerClient.upsert(openAPIExpectation(spec("1", "listItems=v1-list", "getItem=v1-get")).withSpecKey("inventory"));
        mockServerClient.upsert(openAPIExpectation(spec("2", "listItems=v2-list")).withSpecKey("inventory"));

        assertThat(activeExpectationIdsUnchecked(), is(Set.of("openapi:key=inventory:listItems")));
        assertThat(getUnchecked("/listItems"), is("v2-list"));
    }

    @Test
    public void shouldReplaceTheOldVersionThroughTheExpectationEndpoint() throws Exception {
        assertThat(put("/mockserver/expectation", importBody(spec("1", "listItems=v1-list", "getItem=v1-get"), "inventory")).statusCode(), is(201));
        HttpResponse<String> reimported = put("/mockserver/expectation", importBody(spec("2", "listItems=v2-list"), "inventory"));

        assertThat(reimported.statusCode(), is(201));
        assertThat("an operation in both versions answers from the new version", get("/listItems").body(), is("v2-list"));
        assertThat("an operation removed from the spec is pruned", get("/getItem").statusCode(), is(404));
        assertThat(activeExpectationIds(), is(Set.of("openapi:key=inventory:listItems")));
    }

    @Test
    public void shouldPruneOnlyKeyedNamespacesThroughTheExpectationEndpoint() throws Exception {
        String manual = "{\"id\":\"manual-id\",\"httpRequest\":{\"path\":\"/manual\"},\"httpResponse\":{\"body\":\"manual\"}}";
        put("/mockserver/expectation", importBody(spec("1", "listItems=unkeyed-v1", "getItem=unkeyed-get"), null));
        put("/mockserver/expectation", importBody(spec("1", "keyedOne=k1", "keyedTwo=k2"), "inventory"));
        put("/mockserver/expectation", manual);
        Set<String> unkeyedV1 = new TreeSet<>(activeExpectationIds());
        unkeyedV1.removeIf(id -> !id.startsWith("openapi:inventory_"));
        assertThat(unkeyedV1.size(), is(2));

        // one request mixing a manual expectation, an unkeyed spec, and a keyed spec that now has no operations
        String body = "[" + manual + "," + importBody(spec("2", "listItems=unkeyed-v2"), null) + ","
            + importBody("openapi: 3.0.0\ninfo:\n  title: Inventory\n  version: \"3\"\npaths: {}\n", "inventory") + "]";
        assertThat(put("/mockserver/expectation", body).statusCode(), is(201));

        Set<String> after = activeExpectationIds();
        assertThat("the keyed namespace is emptied", after.stream().filter(id -> id.startsWith("openapi:key=")).count(), is(0L));
        assertThat("unkeyed entries stay upsert only", after.containsAll(unkeyedV1), is(true));
        assertThat(after.stream().filter(id -> id.startsWith("openapi:inventory_")).count(), is(3L));
        assertThat(after.contains("manual-id"), is(true));
        assertThat(after.size(), is(4));
    }

    @Test
    public void shouldNotPruneTheOldVersionWhenALaterEntryOfTheRequestIsRejected() throws Exception {
        assertThat(put("/mockserver/expectation", importBody(spec("1", "listItems=v1-list", "getItem=v1-get"), "inventory")).statusCode(), is(201));
        // steps together with a top-level response is rejected by add(), after the schema has passed
        String invalidSteps = "{\"httpRequest\":{\"path\":\"/manual\"},\"httpResponse\":{\"body\":\"top\"},\"steps\":[{\"httpResponse\":{\"body\":\"step\"}}]}";

        HttpResponse<String> rejected = put("/mockserver/expectation", "[" + importBody(spec("2", "listItems=v2-list"), "inventory") + "," + invalidSteps + "]");

        assertThat(rejected.statusCode(), is(400));
        assertThat(rejected.body(), containsString("steps cannot be combined with a top-level response action"));
        assertThat("the operation the new version dropped still answers", get("/getItem").body(), is("v1-get"));
        assertThat(activeExpectationIds(), is(Set.of("openapi:key=inventory:listItems", "openapi:key=inventory:getItem")));
    }

    @Test
    public void shouldRejectTwoSpecsWithTheSameKeyThroughTheExpectationEndpointAndImportNothing() throws Exception {
        String body = "[" + importBody(spec("1", "listItems=v1-list"), "inventory") + "," + importBody(spec("2", "getItem=v2-get"), "inventory") + "]";

        HttpResponse<String> rejected = put("/mockserver/expectation", body);

        assertThat(rejected.statusCode(), is(400));
        assertThat(rejected.body(), containsString("\"specKey\" \"inventory\" is given to more than one spec in the request, give each spec its own \"specKey\""));
        assertThat(activeExpectationIds(), is(empty()));
    }

    @Test
    public void shouldKeepSpecsUnderDifferentKeysApart() throws Exception {
        assertThat(put("/mockserver/openapi", importBody(spec("1", "listItems=a1-list", "alphaOnly=a1-alpha"), "spec-a")).statusCode(), is(201));
        assertThat(put("/mockserver/openapi", importBody(spec("1", "listItems=b1-list", "betaOnly=b1-beta"), "spec-b")).statusCode(), is(201));

        assertThat(put("/mockserver/openapi", importBody(spec("2", "listItems=a2-list"), "spec-a")).statusCode(), is(201));

        assertThat(activeExpectationIds(), is(Set.of("openapi:key=spec-a:listItems", "openapi:key=spec-b:listItems", "openapi:key=spec-b:betaOnly")));
        assertThat(get("/betaOnly").body(), is("b1-beta"));
        assertThat(get("/alphaOnly").statusCode(), is(404));
    }

    @Test
    public void shouldKeepTodaysBehaviourWithoutAKey() throws Exception {
        // the default body must stay byte for byte what master returns, recorded in the golden file
        HttpResponse<String> imported = put("/mockserver/openapi", "{\"specUrlOrPayload\":" + OpenApiImportResponseBodyIntegrationTest.SPEC + "}");
        assertThat(imported.statusCode(), is(201));
        assertThat(imported.body(), is(masterDefaultResponse()));
        assertThat(put("/mockserver/reset", "").statusCode(), is(200));

        // an edited inline spec without a key still gets a new namespace, so the old version stays
        put("/mockserver/openapi", importBody(spec("1", "listItems=v1-list", "getItem=v1-get"), null));
        put("/mockserver/openapi", importBody(spec("2", "listItems=v2-list"), null));
        Set<String> ids = activeExpectationIds();
        assertThat(ids.size(), is(3));
        for (String id : ids) {
            assertThat(id, matchesPattern("openapi:inventory_[0-9a-f]{16}:(listItems|getItem)"));
        }
    }

    @Test
    public void shouldNotTouchExpectationsImportedWithoutAKey() throws Exception {
        String text = spec("1", "listItems=derived-list");
        put("/mockserver/openapi", importBody(text, null));
        String derivedId = activeExpectationIds().iterator().next();

        put("/mockserver/openapi", importBody(text, "inventory"));
        put("/mockserver/openapi", importBody(spec("2", "createItem=keyed-create"), "inventory"));

        assertThat(activeExpectationIds(), is(Set.of(derivedId, "openapi:key=inventory:createItem")));
    }

    @Test
    public void shouldRejectAnInvalidKeyInTheBodyAndImportNothing() throws Exception {
        for (String specKey : new String[]{"", "in ventory", "inventory:v2", "key=inventory", "-inventory", "a".repeat(65)}) {
            HttpResponse<String> rejected = put("/mockserver/openapi", importBody(spec("1", "listItems=v1-list"), specKey));

            assertThat(specKey, rejected.statusCode(), is(400));
            assertThat(specKey, rejected.body(), containsString("$.specKey: invalid specKey, " + RULE));
            assertThat(specKey, activeExpectationIds(), is(empty()));
        }
    }

    @Test
    public void shouldRejectAnInvalidKeyThroughTheExpectationEndpointAndImportNothing() throws Exception {
        HttpResponse<String> rejected = put("/mockserver/expectation", importBody(spec("1", "listItems=v1-list"), "in ventory"));

        assertThat(rejected.statusCode(), is(400));
        assertThat(rejected.body(), containsString("$.specKey: invalid specKey, " + RULE));
        assertThat(activeExpectationIds(), is(empty()));
    }

    @Test
    public void shouldRejectAnInvalidKeyQueryParameterAndImportNothing() throws Exception {
        assertRejected("/mockserver/openapi?specKey=in%20ventory", importBody(spec("1", "listItems=v1-list"), null),
            "invalid specKey \"in ventory\", " + RULE);
        assertRejected("/mockserver/openapi?specKey=", importBody(spec("1", "listItems=v1-list"), null),
            "invalid specKey \"\", " + RULE);
        assertRejected("/mockserver/openapi?specKey=a&specKey=b", importBody(spec("1", "listItems=v1-list"), null),
            "\"specKey\" parameter must be given once, got 2 values");
    }

    @Test
    public void shouldRejectAKeyQueryParameterThatConflictsWithTheBodyAndImportNothing() throws Exception {
        assertRejected("/mockserver/openapi?specKey=inventory", importBody(spec("1", "listItems=v1-list"), "stock"),
            "\"specKey\" parameter \"inventory\" does not match the \"specKey\" field \"stock\" of the spec");

        ArrayNode twoSpecs = OBJECT_MAPPER.createArrayNode();
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("1", "listItems=v1-list"), null)));
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("1", "getItem=v1-get"), null)));
        assertRejected("/mockserver/openapi?specKey=inventory", OBJECT_MAPPER.writeValueAsString(twoSpecs),
            "\"specKey\" parameter names the namespace of one spec, but the request has 2 specs, give each spec its own \"specKey\" field instead");
    }

    @Test
    public void shouldRejectTwoSpecsWithTheSameKeyInOneRequestAndImportNothing() throws Exception {
        ArrayNode twoSpecs = OBJECT_MAPPER.createArrayNode();
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("1", "listItems=v1-list"), "inventory")));
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("2", "getItem=v2-get"), "inventory")));

        assertRejected("/mockserver/openapi", OBJECT_MAPPER.writeValueAsString(twoSpecs),
            "\"specKey\" \"inventory\" is given to more than one spec in the request, give each spec its own \"specKey\"");
    }

    @Test
    public void shouldImportTwoSpecsWithDifferentKeysInOneRequest() throws Exception {
        ArrayNode twoSpecs = OBJECT_MAPPER.createArrayNode();
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("1", "listItems=a-list"), "spec-a")));
        twoSpecs.add(OBJECT_MAPPER.readTree(importBody(spec("1", "listItems=b-list"), "spec-b")));

        assertThat(put("/mockserver/openapi", OBJECT_MAPPER.writeValueAsString(twoSpecs)).statusCode(), is(201));

        assertThat(activeExpectationIds(), is(Set.of("openapi:key=spec-a:listItems", "openapi:key=spec-b:listItems")));
    }

    private static void assertRejected(String pathAndQuery, String body, String message) throws Exception {
        HttpResponse<String> rejected = put(pathAndQuery, body);

        assertThat(pathAndQuery, rejected.statusCode(), is(400));
        assertThat(pathAndQuery, rejected.body(), is(message));
        assertThat(pathAndQuery, activeExpectationIds(), is(empty()));
    }

    private static String masterDefaultResponse() throws Exception {
        try (InputStream inputStream = OpenApiCallerSpecKeyIntegrationTest.class.getResourceAsStream("/org/mockserver/netty/openapi/openapi_import_default_response.json")) {
            assertThat("golden file present", inputStream != null, is(true));
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Set<String> activeExpectationIds() throws Exception {
        Set<String> ids = new TreeSet<>();
        JsonNode expectations = OBJECT_MAPPER.readTree(put("/mockserver/retrieve?type=active_expectations", "").body());
        expectations.forEach(expectation -> ids.add(expectation.get("id").asText()));
        return ids;
    }

    private static Set<String> activeExpectationIdsUnchecked() {
        try {
            return activeExpectationIds();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String getUnchecked(String path) {
        try {
            return get(path).body();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getLocalPort() + path))
            .GET()
            .timeout(Duration.ofSeconds(30))
            .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(String pathAndQuery, String body) throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getLocalPort() + pathAndQuery))
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .build(), HttpResponse.BodyHandlers.ofString());
    }
}
