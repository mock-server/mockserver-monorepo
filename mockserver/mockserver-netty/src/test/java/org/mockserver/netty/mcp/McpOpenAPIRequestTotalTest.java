package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * The OpenAPI specs one MCP HTTP request loads, a JSON-RPC batch included, share one limit for the schema text their
 * request matchers write, as the specs of one REST control-plane request do.
 */
public class McpOpenAPIRequestTotalTest {

    // the tool reports a failed import without its reason
    private static final String FAILED_IMPORT = "Failed to create expectations from OpenAPI";

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private HttpState httpState;
    private McpRequestProcessor processor;
    private String sessionId;

    private static String reusedAtEveryLevel(int index, int levels) {
        String schemas = IntStream.rangeClosed(0, levels)
            .mapToObj(level -> "\"L" + level + "\":{\"type\":\"object\",\"properties\":" + (level < levels
                ? "{\"a\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\",\"description\":\"a\"},\"b\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\",\"description\":\"b\"}}"
                : "{\"leaf\":{\"type\":\"string\"}}") + "}")
            .collect(Collectors.joining(","));
        return "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"reuse" + index + "\",\"version\":\"1\"},\"paths\":{\"/reuse" + index + "\":{\"post\":{\"operationId\":\"reuse" + index + "\"," +
            "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}}}," +
            "\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"components\":{\"schemas\":{" + schemas + "}}}";
    }

    @Before
    public void createProcessor() {
        httpState = new HttpState(configuration(), new MockServerLogger(), mock(Scheduler.class));
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        when(server.getLocalPorts()).thenReturn(List.of(1080));
        when(server.isRunning()).thenReturn(true);
        processor = new McpRequestProcessor(httpState, server, new McpSessionManager(httpState.getMockServerLogger()));
        sessionId = processor.handlePost("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", null).getSessionId();
        processor.handlePost("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", sessionId);
    }

    @After
    public void stopHttpState() {
        httpState.stop();
    }

    private ObjectNode openAPICall(int id, String spec) {
        ObjectNode call = objectMapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call");
        ObjectNode params = call.putObject("params").put("name", "create_expectation_from_openapi");
        params.putObject("arguments").put("specUrlOrPayload", spec);
        return call;
    }

    private String post(Object body) throws Exception {
        return new String(processor.handlePost(objectMapper.writeValueAsString(body), sessionId).getBody(), StandardCharsets.UTF_8);
    }

    @Test(timeout = 60_000)
    public void shouldShareOneLimitAcrossAJsonRpcBatch() throws Exception {
        // given - each spec is within its own limit
        ArrayNode batch = objectMapper.createArrayNode();
        int specs = 200;
        for (int index = 0; index < specs; index++) {
            batch.add(openAPICall(10 + index, reusedAtEveryLevel(index, 10)));
        }

        // when
        String response = post(batch);

        // then
        assertThat(response, containsString(FAILED_IMPORT));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), allOf(greaterThan(0), lessThan(specs)));
    }

    @Test(timeout = 60_000)
    public void shouldLoadOneSuchSpecPerRequest() throws Exception {
        // when
        StringBuilder responses = new StringBuilder();
        for (int index = 0; index < 3; index++) {
            responses.append(post(openAPICall(10 + index, reusedAtEveryLevel(index, 10))));
        }

        // then
        assertThat(responses.toString().contains(FAILED_IMPORT), is(false));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(3));
    }
}
