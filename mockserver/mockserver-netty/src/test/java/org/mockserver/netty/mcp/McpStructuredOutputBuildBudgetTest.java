package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * One MCP HTTP request, a JSON-RPC batch included, shares one budget for building structured-output
 * templates, as a REST control-plane request does.
 */
public class McpStructuredOutputBuildBudgetTest {

    private static final String RAN_OUT = "for building outputSchema templates in one request ran out";
    // without a shared budget, every one of these schemas takes at least 250 ms of matching
    private static final long GENEROUS_MILLIS = 8_000;
    // a too-slow schema is remembered for a minute, so every schema in this JVM is new
    private static final AtomicInteger NEXT_VARIANT = new AtomicInteger();

    // the tool result reports a generic message, so the reason is read from the logged exception
    private final Queue<String> loggedErrors = new ConcurrentLinkedQueue<>();
    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private HttpState httpState;
    private McpRequestProcessor processor;
    private String sessionId;

    @Before
    public void createProcessor() {
        MockServerLogger logger = new MockServerLogger() {
            @Override
            public void logEvent(LogEntry logEntry) {
                if (logEntry.getThrowable() != null) {
                    loggedErrors.add(String.valueOf(logEntry.getThrowable().getMessage()));
                }
                super.logEvent(logEntry);
            }
        };
        httpState = new HttpState(configuration(), logger, mock(Scheduler.class));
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

    private ObjectNode slowSchemaExpectation() {
        int variant = NEXT_VARIANT.getAndIncrement();
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"},"
            + "\"p\":{\"type\":\"string\",\"pattern\":\"^([a-z]{1," + (100 + variant) + "}){200}$\"}},\"required\":[\"answer\",\"p\"]}";
        ObjectNode expectation = objectMapper.createObjectNode();
        expectation.putObject("httpRequest").put("path", "/v1/chat/completions/" + variant);
        ObjectNode completion = expectation.putObject("httpLlmResponse").put("provider", "OPENAI").putObject("completion");
        completion.put("outputSchema", schema);
        completion.putObject("generate").putObject("outputTokens").put("median", 20);
        return expectation;
    }

    private ObjectNode rawExpectationCall(int id, com.fasterxml.jackson.databind.JsonNode expectation) {
        ObjectNode call = objectMapper.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call");
        ObjectNode params = call.putObject("params").put("name", "raw_expectation");
        params.putObject("arguments").set("expectation", expectation);
        return call;
    }

    private String post(com.fasterxml.jackson.databind.JsonNode body) throws Exception {
        McpRequestProcessor.McpResult result = processor.handlePost(objectMapper.writeValueAsString(body), sessionId);
        return new String(result.getBody(), StandardCharsets.UTF_8);
    }

    @Test(timeout = 60_000)
    public void shouldShareOneBudgetAcrossAToolCallCreatingManySchemas() throws Exception {
        ArrayNode expectations = objectMapper.createArrayNode();
        for (int i = 0; i < 40; i++) {
            expectations.add(slowSchemaExpectation());
        }
        long started = System.nanoTime();

        String response = post(rawExpectationCall(2, expectations));

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat("took " + elapsedMillis + " ms", elapsedMillis < GENEROUS_MILLIS, is(true));
        assertThat(response, containsString("Failed to create raw expectation"));
        assertThat(String.join("\n", loggedErrors), containsString(RAN_OUT));
    }

    @Test(timeout = 60_000)
    public void shouldShareOneBudgetAcrossAJsonRpcBatch() throws Exception {
        ArrayNode batch = objectMapper.createArrayNode();
        for (int i = 0; i < 40; i++) {
            batch.add(rawExpectationCall(10 + i, slowSchemaExpectation()));
        }
        long started = System.nanoTime();

        String response = post(batch);

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat("took " + elapsedMillis + " ms", elapsedMillis < GENEROUS_MILLIS, is(true));
        assertThat(response, containsString("Failed to create raw expectation"));
        assertThat(String.join("\n", loggedErrors), containsString(RAN_OUT));
    }
}
