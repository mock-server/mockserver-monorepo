package org.mockserver.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What {@link MockServerClient#verifyAgentRun(AgentRunCheck)} checks about one agent run: the tools it should call,
 * in what order and how often, and what its model calls may cost. Only the fields you set are sent, and MockServer
 * applies its defaults and checks the values, for example:
 * <pre>
 * agentRunCheck()
 *     .withRun(AgentRun.header("x-eval-run", "paris-3"))
 *     .withExpectedTools(expectedTool("search").withArguments("{\"city\": \"Paris\"}"), expectedTool("book").withMaxCalls(1))
 *     .withMaxToolCalls(4)
 *     .withMaxCostUsd(new BigDecimal("0.05"))
 * </pre>
 */
public final class AgentRunCheck {

    static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * How the expected tools are compared with the calls.
     */
    public enum Order {
        STRICT, IN_ORDER, ANY_ORDER
    }

    private String provider;
    private AgentRun run;
    private String order;
    private List<ExpectedTool> expectedTools;
    private Integer maxToolCalls;
    private BigDecimal maxCostUsd;
    private String path;
    private String model;

    public static AgentRunCheck agentRunCheck() {
        return new AgentRunCheck();
    }

    public static ExpectedTool expectedTool(String name) {
        return ExpectedTool.expectedTool(name);
    }

    /**
     * The LLM provider, such as {@code OPENAI} or {@code ANTHROPIC}, or {@code AUTO}.
     */
    public AgentRunCheck withProvider(String provider) {
        this.provider = provider;
        return this;
    }

    public AgentRunCheck withRun(AgentRun run) {
        this.run = run;
        return this;
    }

    public AgentRunCheck withOrder(Order order) {
        this.order = order != null ? order.name() : null;
        return this;
    }

    /**
     * The order by name, for one this client does not list.
     */
    public AgentRunCheck withOrder(String order) {
        this.order = order;
        return this;
    }

    public AgentRunCheck withExpectedTools(ExpectedTool... expectedTools) {
        this.expectedTools = expectedTools != null ? new ArrayList<>(Arrays.asList(expectedTools)) : null;
        return this;
    }

    public AgentRunCheck withMaxToolCalls(Integer maxToolCalls) {
        this.maxToolCalls = maxToolCalls;
        return this;
    }

    public AgentRunCheck withMaxCostUsd(BigDecimal maxCostUsd) {
        this.maxCostUsd = maxCostUsd;
        return this;
    }

    /**
     * Only model calls whose path matches this, exactly or as a regex, as {@code /mockserver/retrieve} matches a path.
     */
    public AgentRunCheck withPath(String path) {
        this.path = path;
        return this;
    }

    /**
     * The model to price every call at, instead of the model each request names.
     */
    public AgentRunCheck withModel(String model) {
        this.model = model;
        return this;
    }

    public String toJson() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        putIfSet(node, "provider", provider);
        if (run != null) {
            node.set("run", run.toJson(OBJECT_MAPPER));
        }
        putIfSet(node, "order", order);
        if (expectedTools != null) {
            ArrayNode tools = node.putArray("expectedTools");
            for (ExpectedTool tool : expectedTools) {
                tools.add(tool.toJson());
            }
        }
        if (maxToolCalls != null) {
            node.put("maxToolCalls", maxToolCalls);
        }
        if (maxCostUsd != null) {
            node.put("maxCostUsd", maxCostUsd);
        }
        putIfSet(node, "path", path);
        putIfSet(node, "model", model);
        return node.toString();
    }

    @Override
    public String toString() {
        return toJson();
    }

    static void putIfSet(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    /**
     * Any JSON value given as a {@link JsonNode}, JSON text, or an object Jackson can write, such as a {@code Map}.
     */
    static JsonNode json(Object value) {
        if (value == null || value instanceof JsonNode) {
            return (JsonNode) value;
        }
        if (value instanceof String) {
            try {
                return OBJECT_MAPPER.readTree((String) value);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("not JSON: " + value, e);
            }
        }
        return OBJECT_MAPPER.valueToTree(value);
    }
}
