package org.mockserver.state.infinispan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockserver.configuration.Configuration;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.socket.PortFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.XmlBody.xml;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * An expectation created on one node of a cluster and a request that misses it on another: the node that received the
 * request explains the mismatch, and with {@code redactSecretsInLog} on it masks the XML body field's values as a
 * single node does, and with it off shows them.
 */
@Timeout(120)
class ClusteredMaskedMismatchExplanationTest {

    private static final String EXPECTED_SECRET = "expected-pw-42";
    private static final String SECRET = "s3cr3t-value";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ClientAndServer nodeA;
    private ClientAndServer nodeB;

    @AfterEach
    void tearDown() {
        InfinispanStateBackendRegistrar.deregister();
        stopQuietly(nodeB);
        stopQuietly(nodeA);
    }

    @Test
    void shouldMaskTheMismatchOnTheNodeThatReceivedTheRequest() throws Exception {
        String explained = explainOnSecondNode(true);

        assertThat(explained, not(containsString(SECRET)));
        assertThat(explained, not(containsString(EXPECTED_SECRET)));
        assertThat(explained, containsString("***REDACTED***"));
    }

    @Test
    void shouldShowTheMismatchValuesWithRedactionOff() throws Exception {
        String explained = explainOnSecondNode(false);

        assertThat(explained, containsString(SECRET));
        assertThat(explained, containsString(EXPECTED_SECRET));
    }

    private String explainOnSecondNode(boolean redact) throws Exception {
        String clusterName = "mockserver-mask-cluster-" + System.nanoTime();
        nodeA = ClientAndServer.startClientAndServer(clustered(clusterName, redact), PortFactory.findFreePort());
        nodeB = ClientAndServer.startClientAndServer(clustered(clusterName, redact), PortFactory.findFreePort());
        nodeA
            .when(org.mockserver.model.HttpRequest.request("/login").withBody(xml("<login><password>" + EXPECTED_SECRET + "</password><name>bob</name></login>")))
            .respond(response("ok"));
        awaitExpectationOn(nodeB);

        HttpResponse<String> missed = send(nodeB, "POST", "/login", "<login><password>" + SECRET + "</password><name>bob</name></login>");
        assertThat(missed.body(), missed.statusCode(), is(404));

        StringBuilder explained = new StringBuilder();
        explained.append(send(nodeB, "PUT", "/mockserver/explainUnmatched", "{\"suggestFixes\": true}").body());
        explained.append(send(nodeB, "PUT", "/mockserver/retrieve?type=LOGS", "").body());
        explained.append(withoutStoredExpectations(send(nodeB, "PUT", "/mockserver/retrieve?type=LOGS&format=LOG_ENTRIES", "").body()));
        assertThat("the second node explains the mismatch", explained.toString(), containsString("password"));
        return explained.toString();
    }

    // LOG_ENTRIES writes an entry's stored expectation as its author wrote it, whatever redactSecretsInLog says
    private static String withoutStoredExpectations(String logEntries) throws Exception {
        JsonNode entries = OBJECT_MAPPER.readTree(logEntries);
        entries.forEach(entry -> ((ObjectNode) entry).remove("expectation"));
        return entries.toString();
    }

    private static Configuration clustered(String clusterName, boolean redact) {
        return configuration()
            .stateBackend("infinispan")
            .clusterEnabled(true)
            .clusterName(clusterName)
            .logLevel("INFO")
            .redactSecretsInLog(redact)
            .fixtureBodyRedactFields("password");
    }

    private static void awaitExpectationOn(ClientAndServer node) throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (send(node, "PUT", "/mockserver/retrieve?type=ACTIVE_EXPECTATIONS", "").body().contains("/login")) {
                return;
            }
            Thread.sleep(200);
        }
        fail("the expectation never reached the second node");
    }

    private static HttpResponse<String> send(ClientAndServer node, String method, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + node.getLocalPort() + path))
                .header("Content-Type", path.startsWith("/mockserver") ? "application/json" : "application/xml")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    }
}
