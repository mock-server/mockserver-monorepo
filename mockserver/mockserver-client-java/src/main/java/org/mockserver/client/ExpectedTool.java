package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A tool the run should call.
 */
public final class ExpectedTool {
    private final String name;
    private JsonNode arguments;
    private Integer minCalls;
    private Integer maxCalls;

    private ExpectedTool(String name) {
        this.name = name;
    }

    public static ExpectedTool expectedTool(String name) {
        return new ExpectedTool(name);
    }

    /**
     * A JSON object the call's arguments must contain, or a JSON, JSON_SCHEMA, JSON_PATH or REGEX body matcher,
     * as a {@link JsonNode}, JSON text or an object Jackson can write, such as a {@code Map}.
     */
    public ExpectedTool withArguments(Object arguments) {
        this.arguments = AgentRunCheck.json(arguments);
        return this;
    }

    public ExpectedTool withMinCalls(Integer minCalls) {
        this.minCalls = minCalls;
        return this;
    }

    public ExpectedTool withMaxCalls(Integer maxCalls) {
        this.maxCalls = maxCalls;
        return this;
    }

    ObjectNode toJson() {
        ObjectNode node = AgentRunCheck.OBJECT_MAPPER.createObjectNode();
        AgentRunCheck.putIfSet(node, "name", name);
        if (arguments != null) {
            node.set("arguments", arguments);
        }
        if (minCalls != null) {
            node.put("minCalls", minCalls);
        }
        if (maxCalls != null) {
            node.put("maxCalls", maxCalls);
        }
        return node;
    }
}
