package org.mockserver.client;

import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.mockserver.client.AgentRunCheck.OBJECT_MAPPER;
import static org.mockserver.client.AgentRunCheck.putIfSet;

/**
 * What {@link MockServerClient#verifyToolCall(ToolCallCheck)} counts: the recorded calls to one tool. Only the fields
 * you set are sent; MockServer applies its defaults.
 */
public final class ToolCallCheck {

    private String provider;
    private String toolName;
    private String argumentsRegex;
    private Integer atLeast;
    private Integer atMost;
    private String path;
    private AgentRun run;

    public static ToolCallCheck toolCallCheck() {
        return new ToolCallCheck();
    }

    public ToolCallCheck withProvider(String provider) {
        this.provider = provider;
        return this;
    }

    public ToolCallCheck withToolName(String toolName) {
        this.toolName = toolName;
        return this;
    }

    /**
     * A Java regex the call's argument JSON must match.
     */
    public ToolCallCheck withArgumentsRegex(String argumentsRegex) {
        this.argumentsRegex = argumentsRegex;
        return this;
    }

    public ToolCallCheck withAtLeast(Integer atLeast) {
        this.atLeast = atLeast;
        return this;
    }

    public ToolCallCheck withAtMost(Integer atMost) {
        this.atMost = atMost;
        return this;
    }

    /**
     * Only model calls whose path matches this, exactly or as a regex, as {@code /mockserver/retrieve} matches a path.
     */
    public ToolCallCheck withPath(String path) {
        this.path = path;
        return this;
    }

    public ToolCallCheck withRun(AgentRun run) {
        this.run = run;
        return this;
    }

    public String toJson() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        putIfSet(node, "provider", provider);
        putIfSet(node, "toolName", toolName);
        putIfSet(node, "argumentsRegex", argumentsRegex);
        if (atLeast != null) {
            node.put("atLeast", atLeast);
        }
        if (atMost != null) {
            node.put("atMost", atMost);
        }
        putIfSet(node, "path", path);
        if (run != null) {
            node.set("run", run.toJson(OBJECT_MAPPER));
        }
        return node.toString();
    }

    @Override
    public String toString() {
        return toJson();
    }
}
