package org.mockserver.netty.integration.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.netty.MockServer;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * The {@code responseBody} query parameter of {@code PUT /mockserver/openapi}: the default body must stay byte for byte what
 * the server returned before the parameter existed, which {@code openapi_import_default_response.json} records.
 */
public class OpenApiImportResponseBodyIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String SPEC = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"Compact Import\",\"version\":\"1.0.0\"},\"paths\":{" +
        "\"/pets\":{\"get\":{\"operationId\":\"listPets\",\"responses\":{\"200\":{\"description\":\"ok\"," +
        "\"content\":{\"application/json\":{\"example\":[{\"id\":1,\"name\":\"Fido\"}]}}}}}," +
        "\"post\":{\"operationId\":\"createPet\",\"responses\":{\"201\":{\"description\":\"created\"}}}}," +
        "\"/pets/{petId}\":{\"get\":{\"operationId\":\"showPetById\",\"parameters\":[{\"name\":\"petId\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"integer\"}}]," +
        "\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}}}}}}}}}";
    private static final String IMPORT_BODY = "{\"specUrlOrPayload\":" + SPEC + "}";

    private static MockServer mockServer;
    private static HttpClient httpClient;

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration());
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    @Before
    public void resetServer() throws Exception {
        assertThat(put("/mockserver/reset", "").statusCode(), is(200));
    }

    @Test
    public void shouldReturnTheSameDefaultBodyAsBeforeTheParameterExisted() throws Exception {
        String expected = masterDefaultResponse();

        HttpResponse<String> withoutParameter = importSpec("");
        HttpResponse<String> explicitDefault = importSpec("?responseBody=expectations");

        assertThat(withoutParameter.statusCode(), is(201));
        assertThat(withoutParameter.headers().firstValue("content-type").orElse(""), is("application/json; charset=utf-8"));
        assertThat(withoutParameter.body(), is(expected));
        assertThat(explicitDefault.statusCode(), is(201));
        assertThat(explicitDefault.body(), is(expected));
    }

    @Test
    public void shouldReturnStableIdsUsableToRetrieveAndClear() throws Exception {
        List<String> defaultIds = new ArrayList<>();
        OBJECT_MAPPER.readTree(importSpec("").body()).forEach(expectation -> defaultIds.add(expectation.get("id").asText()));

        HttpResponse<String> imported = importSpec("?responseBody=ids");

        assertThat(imported.statusCode(), is(201));
        assertThat(imported.headers().firstValue("content-type").orElse(""), is("application/json; charset=utf-8"));
        JsonNode body = OBJECT_MAPPER.readTree(imported.body());
        assertThat(fieldNames(body), contains("ids"));
        List<String> ids = textValues(body.get("ids"));
        assertThat(ids, is(defaultIds));
        assertThat(ids, contains("openapi:compact_import_5a551aa60ef403e8:listPets", "openapi:compact_import_5a551aa60ef403e8:createPet", "openapi:compact_import_5a551aa60ef403e8:showPetById"));
        assertThat("re-importing gives the same ids", textValues(OBJECT_MAPPER.readTree(importSpec("?responseBody=ids").body()).get("ids")), is(ids));

        JsonNode retrieved = OBJECT_MAPPER.readTree(put("/mockserver/retrieve?type=active_expectations", "{\"id\":\"" + ids.get(2) + "\"}").body());
        assertThat(retrieved.size(), is(1));
        assertThat(retrieved.get(0).get("id").asText(), is(ids.get(2)));

        assertThat(put("/mockserver/clear?type=expectations", "{\"id\":\"" + ids.get(1) + "\"}").statusCode(), is(200));
        assertThat(activeExpectationIds(), contains(ids.get(0), ids.get(2)));
    }

    @Test
    public void shouldReturnTheCountOfCreatedExpectations() throws Exception {
        HttpResponse<String> imported = importSpec("?responseBody=count");

        assertThat(imported.statusCode(), is(201));
        assertThat(imported.headers().firstValue("content-type").orElse(""), is("application/json; charset=utf-8"));
        assertThat(OBJECT_MAPPER.readTree(imported.body()), is(OBJECT_MAPPER.readTree("{\"count\":3}")));
        assertThat(activeExpectationIds().size(), is(3));
    }

    @Test
    public void shouldAddLoadProblemsToACompactBody() throws Exception {
        HttpResponse<String> imported = importSpec("?responseBody=count&includeLoadProblems=true");

        assertThat(imported.statusCode(), is(201));
        assertThat(OBJECT_MAPPER.readTree(imported.body()), is(OBJECT_MAPPER.readTree("{\"count\":3,\"loadProblems\":[]}")));
    }

    @Test
    public void shouldRejectAnUnknownValueWithoutImportingAnything() throws Exception {
        assertRejectedWithoutImporting("?responseBody=summary", "\"summary\" is not a valid value for \"responseBody\" parameter, only the following values are supported [expectations, ids, count]");
    }

    @Test
    public void shouldRejectAnEmptyValueWithoutImportingAnything() throws Exception {
        assertRejectedWithoutImporting("?responseBody=", "\"\" is not a valid value for \"responseBody\" parameter, only the following values are supported [expectations, ids, count]");
    }

    @Test
    public void shouldRejectAValueInTheWrongCaseWithoutImportingAnything() throws Exception {
        assertRejectedWithoutImporting("?responseBody=COUNT", "\"COUNT\" is not a valid value for \"responseBody\" parameter, only the following values are supported [expectations, ids, count]");
    }

    @Test
    public void shouldRejectARepeatedParameterWithoutImportingAnything() throws Exception {
        assertRejectedWithoutImporting("?responseBody=count&responseBody=ids", "\"responseBody\" parameter must be given once, got 2 values [count, ids], only the following values are supported [expectations, ids, count]");
    }

    private static void assertRejectedWithoutImporting(String query, String message) throws Exception {
        HttpResponse<String> imported = importSpec(query);

        assertThat(imported.statusCode(), is(400));
        assertThat(imported.body(), is(message));
        assertThat(activeExpectationIds(), is(empty()));
    }

    private static String masterDefaultResponse() throws Exception {
        try (InputStream inputStream = OpenApiImportResponseBodyIntegrationTest.class.getResourceAsStream("/org/mockserver/netty/openapi/openapi_import_default_response.json")) {
            assertThat("golden file present", inputStream != null, is(true));
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> activeExpectationIds() throws Exception {
        List<String> ids = new ArrayList<>();
        OBJECT_MAPPER.readTree(put("/mockserver/retrieve?type=active_expectations", "").body()).forEach(expectation -> ids.add(expectation.get("id").asText()));
        return ids;
    }

    private static List<String> textValues(Iterable<JsonNode> nodes) {
        List<String> values = new ArrayList<>();
        nodes.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static HttpResponse<String> importSpec(String query) throws Exception {
        return put("/mockserver/openapi" + query, IMPORT_BODY);
    }

    private static HttpResponse<String> put(String pathAndQuery, String body) throws Exception {
        return httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + mockServer.getLocalPort() + pathAndQuery))
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .build(), HttpResponse.BodyHandlers.ofString());
    }
}
