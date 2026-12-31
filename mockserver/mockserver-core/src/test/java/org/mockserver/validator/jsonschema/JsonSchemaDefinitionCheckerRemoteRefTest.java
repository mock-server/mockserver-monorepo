package org.mockserver.validator.jsonschema;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY;

/**
 * Checking a schema never fetches a {@code $ref} or a {@code $schema}, even when remote references are allowed for
 * matching; a remote reference is only reported when it is not allowed. Sets a system property, so it runs in the
 * sequential test phase.
 */
public class JsonSchemaDefinitionCheckerRemoteRefTest {

    private final AtomicInteger connections = new AtomicInteger();
    private String previousPropertyValue;
    private ServerSocket server;
    private Thread acceptor;

    @Before
    public void listen() throws Exception {
        previousPropertyValue = System.getProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        // counts and closes every connection, so a fetch fails at once instead of waiting for a response
        acceptor = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket ignored = server.accept()) {
                    connections.incrementAndGet();
                } catch (Exception closed) {
                    // the server was closed
                }
            }
        }, "remote-ref-test-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    @After
    public void restore() throws Exception {
        if (previousPropertyValue == null) {
            System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);
        } else {
            System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, previousPropertyValue);
        }
        server.close();
        acceptor.join(TimeUnit.SECONDS.toMillis(5));
    }

    private String local(String path) {
        return "http://127.0.0.1:" + server.getLocalPort() + path;
    }

    // a few seconds at most, so a check that fetches fails the test rather than waiting for a fork timeout
    private static JsonSchemaDefinitionChecker.Result check(String schema) throws Exception {
        return CompletableFuture.supplyAsync(() -> JsonSchemaDefinitionChecker.check(schema, false)).get(5, TimeUnit.SECONDS);
    }

    private void assertNothingWasFetched() {
        assertThat("connections to " + local("/") + " while checking the schema", connections.get(), is(0));
    }

    @Test
    public void shouldAcceptARemoteRefWithoutFetchingItWhenRemoteRefsAreAllowed() throws Exception {
        System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "true");

        JsonSchemaDefinitionChecker.Result result = check("{\"properties\": {\"a\": {\"$ref\": \"" + local("/a.json") + "\"}, \"b\": {\"$ref\": \"other.json\"}}}");

        assertThat(result.getProblems(), empty());
        assertNothingWasFetched();
    }

    @Test
    public void shouldNotFetchACustomMetaSchemaWhenRemoteRefsAreAllowed() throws Exception {
        System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "true");

        JsonSchemaDefinitionChecker.Result result = check("{\"$schema\": \"" + local("/meta.json") + "\", \"type\": \"string\", \"pattern\": \"([a\"}");

        // matching fetches the meta-schema, so the check cannot compile the schema as matching does, and only warns
        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), hasItem(endsWith("is fetched when a request is matched, so the schema is not checked when the expectation is saved")));
        assertNothingWasFetched();
    }

    @Test
    public void shouldRejectARemoteRefWithoutFetchingItWhenRemoteRefsAreNotAllowed() throws Exception {
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        JsonSchemaDefinitionChecker.Result result = check("{\"$ref\": \"" + local("/a.json") + "\"}");

        assertThat(result.getProblems(), contains(containsString("is a remote reference, which MockServer does not fetch")));
        assertNothingWasFetched();
    }

    @Test
    public void shouldWarnRatherThanFetchAnUnknownMetaSchemaWhenRemoteRefsAreNotAllowed() throws Exception {
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        JsonSchemaDefinitionChecker.Result result = check("{\"$schema\": \"" + local("/meta.json") + "\", \"type\": \"string\"}");

        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), contains(containsString("is not a JSON Schema draft MockServer supports")));
        assertNothingWasFetched();
    }
}
