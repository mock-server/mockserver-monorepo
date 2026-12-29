package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * MCP tools and the server-state resources are not scoped by namespace, so a caller that
 * {@code controlPlaneNamespaceMapping} binds to namespaces is refused them; the fixed documentation resources stay
 * open, and a caller the mapping leaves unrestricted keeps every tool.
 */
public class McpNamespaceBindingTest {

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private HttpState httpState;
    private EmbeddedChannel channel;

    private void start(String callerScope) {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        when(server.getLocalPorts()).thenReturn(List.of(1080));
        when(server.isRunning()).thenReturn(true);
        httpState = new HttpState(configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"), "scope:platform-admins", Set.of("*"))),
            new MockServerLogger(), mock(Scheduler.class));
        httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
            @Override
            public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                return true;
            }

            @Override
            public AuthenticationResult authenticate(HttpRequest request) {
                return AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of(callerScope));
            }
        });
        httpState.add(new Expectation(request("/other-team")).withNamespace("search").thenRespond(response("secret")));
        channel = new EmbeddedChannel(new McpStreamableHttpHandler(httpState, server, new McpSessionManager(httpState.getMockServerLogger())));
    }

    @After
    public void tearDown() {
        if (channel != null) {
            channel.close();
        }
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test
    public void aBoundCallerIsRefusedEveryTool() throws Exception {
        start("team-a");
        String sessionId = initialize();

        JsonNode create = call(sessionId, "tools/call", "{\"name\":\"create_expectation\",\"arguments\":{\"method\":\"GET\",\"path\":\"/x\",\"statusCode\":201}}");
        JsonNode retrieve = call(sessionId, "tools/call", "{\"name\":\"retrieve_recorded_requests\",\"arguments\":{}}");

        assertThat(create.path("error").path("message").asText(), containsString("Forbidden for control plane"));
        assertThat(retrieve.path("error").path("message").asText(), containsString("Forbidden for control plane"));
        assertThat(retrieve.toString(), not(containsString("other-team")));
    }

    @Test
    public void aBoundCallerIsRefusedTheServerStateResourcesButNotTheDocumentation() throws Exception {
        start("team-a");
        String sessionId = initialize();

        for (String uri : new String[]{"mockserver://expectations", "mockserver://requests", "mockserver://logs", "mockserver://configuration", "mockserver://unmatched"}) {
            JsonNode read = call(sessionId, "resources/read", "{\"uri\":\"" + uri + "\"}");
            assertThat(uri, read.path("error").path("message").asText(), containsString("Forbidden for control plane"));
            assertThat(uri, read.toString(), not(containsString("other-team")));
        }
        JsonNode guide = call(sessionId, "resources/read", "{\"uri\":\"mockserver://guide\"}");
        assertThat(guide.path("error").isMissingNode(), is(true));
    }

    @Test
    public void anUnrestrictedCallerKeepsToolsAndResources() throws Exception {
        start("platform-admins");
        String sessionId = initialize();

        JsonNode expectations = call(sessionId, "resources/read", "{\"uri\":\"mockserver://expectations\"}");
        JsonNode create = call(sessionId, "tools/call", "{\"name\":\"create_expectation\",\"arguments\":{\"method\":\"GET\",\"path\":\"/x\",\"statusCode\":201}}");

        assertThat(expectations.toString(), containsString("other-team"));
        assertThat(create.path("error").isMissingNode(), is(true));
    }

    private String initialize() {
        FullHttpResponse init = post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", null);
        String sessionId = init.headers().get("Mcp-Session-Id");
        init.release();
        FullHttpResponse initialized = post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", sessionId);
        if (initialized != null) {
            initialized.release();
        }
        return sessionId;
    }

    private JsonNode call(String sessionId, String method, String params) throws Exception {
        FullHttpResponse response = post("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":" + params + "}", sessionId);
        assertThat(response, notNullValue());
        try {
            return objectMapper.readTree(response.content().toString(StandardCharsets.UTF_8));
        } finally {
            response.release();
        }
    }

    private FullHttpResponse post(String body, String sessionId) {
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mockserver/mcp",
            Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        request.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        if (sessionId != null) {
            request.headers().set("Mcp-Session-Id", sessionId);
        }
        channel.writeInbound(request);
        // tool calls are answered from the MCP executor, not the calling thread
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            FullHttpResponse response = channel.readOutbound();
            if (response != null) {
                return response;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }
}
