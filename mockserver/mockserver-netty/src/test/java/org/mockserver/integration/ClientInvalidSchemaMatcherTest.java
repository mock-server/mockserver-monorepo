package org.mockserver.integration;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.integration.ClientAndServer.startClientAndServer;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A running server answers an expectation whose schema matcher is itself invalid with a {@code 400} naming the
 * problem, which the Java client passes through as an {@link IllegalArgumentException}, and saves nothing.
 */
public class ClientInvalidSchemaMatcherTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static ClientAndServer clientAndServer;

    @BeforeClass
    public static void startServer() {
        clientAndServer = startClientAndServer();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(clientAndServer);
    }

    @Before
    public void reset() {
        clientAndServer.reset();
    }

    @Test
    public void shouldAnswerAPutWithAnInvalidJsonSchemaWithABadRequestNamingTheProblem() throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + clientAndServer.getPort() + "/mockserver/expectation"))
            .PUT(HttpRequest.BodyPublishers.ofString("{\"id\": \"bad\", \"httpRequest\": {\"path\": \"/bad\", \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": {\"type\": \"object\", \"properties\": {\"id\": {\"$ref\": \"#/definitions/id\"}}, \"required\": [\"id\"], \"allOf\": [{\"$ref\": \"#/definitions/id\"}]}}}, \"httpResponse\": {\"statusCode\": 200}}"))
            .build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode(), is(400));
        assertThat(response.body(), is("invalid schema in expectation bad, so it was not saved: $.httpRequest.body: JSON schema $.allOf[0].$ref: \"#/definitions/id\" does not resolve to anything in the schema, so matching is undecided for every request\n"
            + "fix: correct each schema listed\n"
            + "kind: INVALID_EXPECTATION\n"
            + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION"));
        assertThat(clientAndServer.retrieveActiveExpectations(null), emptyArray());
    }

    @Test
    public void shouldRejectAnInvalidSchemaFromTheJavaClient() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> clientAndServer
            .when(request("/bad").withBody(xmlSchema("<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"id\" type=\"xs:nope\"/></xs:schema>")))
            .respond(response("never")));

        assertThat(refused.getMessage(), allOf(containsString("invalid schema in expectation"), containsString("$.httpRequest.body: XML schema is invalid: line 1, column"), containsString("xs:nope")));
        assertThat(clientAndServer.retrieveActiveExpectations(null), emptyArray());
    }

    @Test
    public void shouldSaveAndMatchWithAValidSchema() throws Exception {
        clientAndServer
            .when(request("/good").withBody(jsonSchema("{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\"}}, \"required\": [\"id\"]}")))
            .respond(response("matched"));

        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + clientAndServer.getPort() + "/good"))
            .POST(HttpRequest.BodyPublishers.ofString("{\"id\": 1}"))
            .build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.body(), is("matched"));
    }
}
