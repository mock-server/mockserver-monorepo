package org.mockserver.validator.jsonschema;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY;

/**
 * Behavioural tests for WS6.4 — JSON Schema remote {@code $ref} control.
 * <p>
 * SECURITY: by default a body-schema must NOT be able to trigger an outbound fetch
 * (SSRF) or an external file read via a remote {@code $ref}. Schemas using only
 * internal/inline refs must validate exactly as before. Setting the opt-in system
 * property restores remote-ref resolution.
 * <p>
 * These tests must never actually hit the network — the assertions verify the
 * control path (block / opt-in) without depending on any external resource being
 * reachable. The blocked-ref URL points at an unroutable host so that, were the
 * control absent, the test would fail rather than silently pass.
 *
 * @author jamesdbloom
 */
public class JsonSchemaValidatorRemoteRefTest {

    // RFC 5737 TEST-NET-1 — guaranteed non-routable; never actually contacted because the ref is blocked.
    private static final String REMOTE_REF_SCHEMA = remoteRefSchema("http://192.0.2.1/external-schema.json");

    // a fetch of TEST-NET-1 blocks for the OS connect timeout, longer than this; validating takes far less
    private static final long NO_HANG_BOUND_SECONDS = 60;

    private static String remoteRefSchema(String remoteRef) {
        return "{" + NEW_LINE +
            "    \"type\": \"object\"," + NEW_LINE +
            "    \"properties\": {" + NEW_LINE +
            "        \"value\": { \"$ref\": \"" + remoteRef + "\" }" + NEW_LINE +
            "    }," + NEW_LINE +
            "    \"required\": [ \"value\" ]" + NEW_LINE +
            "}";
    }

    // internal/inline-only refs — the common case — must be unaffected by the control.
    private static final String INTERNAL_REF_SCHEMA = "{" + NEW_LINE +
        "    \"type\": \"object\"," + NEW_LINE +
        "    \"definitions\": {" + NEW_LINE +
        "        \"positiveInt\": { \"type\": \"integer\", \"minimum\": 1 }" + NEW_LINE +
        "    }," + NEW_LINE +
        "    \"properties\": {" + NEW_LINE +
        "        \"count\": { \"$ref\": \"#/definitions/positiveInt\" }" + NEW_LINE +
        "    }," + NEW_LINE +
        "    \"required\": [ \"count\" ]" + NEW_LINE +
        "}";

    private final MockServerLogger mockServerLogger = new MockServerLogger();
    private String previousPropertyValue;

    @Before
    public void recordProperty() {
        previousPropertyValue = System.getProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);
    }

    @After
    public void restoreProperty() {
        if (previousPropertyValue == null) {
            System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);
        } else {
            System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, previousPropertyValue);
        }
    }

    @Test
    public void shouldMatchSchemaUsingOnlyInternalRefsAsBefore() {
        // given a schema with only internal ($ref: #/...) refs — the common case
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        // then valid body matches with no errors
        assertThat(new JsonSchemaValidator(mockServerLogger, INTERNAL_REF_SCHEMA).isValid("{ \"count\": 3 }"), is(""));
    }

    @Test
    public void shouldRejectNonMatchingBodyAgainstInternalRefSchemaAsBefore() {
        // given
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        // then a body violating the internal ref ($ref resolves to minimum:1) is reported as a non-match
        String result = new JsonSchemaValidator(mockServerLogger, INTERNAL_REF_SCHEMA).isValid("{ \"count\": 0 }");
        assertThat(result, not(is("")));
        assertThat(result, containsString("count"));
    }

    private String validateWithinNoHangBound(String schema, String body) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> new JsonSchemaValidator(mockServerLogger, schema).isValid(body))
                .get(NO_HANG_BOUND_SECONDS, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldBlockRemoteRefByDefaultWithoutNetworkFetch() throws Exception {
        // given a schema with a remote http $ref and the secure default (no opt-in)
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        // when validating a body against it, which times out if it hangs on a network fetch
        String result = validateWithinNoHangBound(REMOTE_REF_SCHEMA, "{ \"value\": 123 }");

        // then the remote $ref is not fetched: it is handled safely (blocked / unresolved),
        // and never raises a connection failure that would prove an outbound attempt was made
        assertThat(result, not(containsString("ConnectException")));
        assertThat(result, not(containsString("NoRouteToHostException")));
        assertThat(result, not(containsString("UnknownHostException")));
        assertThat(result, not(containsString("SocketTimeoutException")));
    }

    @Test
    public void shouldNotConnectToTheRemoteRefHostByDefault() throws Exception {
        // given a schema whose remote $ref points at a loopback listener that records every connection
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        // then validating a body against it makes no connection
        assertNoConnectionWhileValidating(schema -> validateWithinNoHangBound(schema, "{ \"value\": 123 }"));
    }

    @Test
    public void shouldNotConnectToTheRemoteRefHostFromALocalRefsOnlyValidatorEvenWithTheOptIn() throws Exception {
        // given remote refs are allowed
        System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "true");

        // then a local-refs-only validator still makes no connection, and reports the ref as an error
        assertNoConnectionWhileValidating(schema -> {
            String result = JsonSchemaValidator.cachedLocalRefsOnlyJsonSchemaValidator(mockServerLogger, schema).isValid("{ \"value\": 123 }");
            assertThat(result, not(is("")));
            return result;
        });
    }

    private interface Validation {
        String validate(String schema) throws Exception;
    }

    private void assertNoConnectionWhileValidating(Validation validation) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            BlockingQueue<Integer> connectedFromPorts = new LinkedBlockingQueue<>();
            Thread acceptor = new Thread(() -> {
                while (!listener.isClosed()) {
                    try (Socket connection = listener.accept()) {
                        connectedFromPorts.add(connection.getPort());
                    } catch (IOException closed) {
                        return;
                    }
                }
            }, "remote-ref-listener");
            acceptor.setDaemon(true);
            acceptor.start();

            validation.validate(remoteRefSchema("http://127.0.0.1:" + listener.getLocalPort() + "/external-schema.json"));

            // the only connection the listener sees is this marker, made after validation; connections are
            // accepted in order, so any fetch during validation would have been recorded before it
            List<Integer> seen = new ArrayList<>();
            int markerPort;
            try (Socket marker = new Socket(listener.getInetAddress(), listener.getLocalPort())) {
                markerPort = marker.getLocalPort();
                Integer port;
                do {
                    port = connectedFromPorts.poll(NO_HANG_BOUND_SECONDS, TimeUnit.SECONDS);
                    if (port != null) {
                        seen.add(port);
                    }
                } while (port != null && port != markerPort);
            }
            assertThat(seen, contains(markerPort));
        }
    }

    @Test
    public void shouldExposeRemoteRefsBlockedByDefault() {
        // given no opt-in
        System.clearProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY);

        // then remote refs are blocked
        assertThat(JsonSchemaValidator.isRemoteRefsAllowed(), is(false));
    }

    @Test
    public void shouldAllowRemoteRefsWhenSystemPropertyOptIn() {
        // given the opt-in system property is set
        System.setProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "true");

        // then the validator build-time flag reflects the opt-in, restoring remote-ref resolution.
        // (We assert the config flag effect rather than performing a real network fetch.)
        assertThat(JsonSchemaValidator.isRemoteRefsAllowed(), is(true));

        // and a schema that uses only internal refs continues to validate normally under opt-in
        assertThat(new JsonSchemaValidator(mockServerLogger, INTERNAL_REF_SCHEMA).isValid("{ \"count\": 3 }"), is(""));
    }
}
