package org.mockserver.client;

import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.mockserver.client.AgentRunCheck.OBJECT_MAPPER;
import static org.mockserver.client.AgentRunCheck.putIfSet;

/**
 * Which recorded run {@link MockServerClient#explainAgentRun(AgentRunExplainRequest)} summarises. Only the fields
 * you set are sent.
 */
public final class AgentRunExplainRequest {

    private String provider;
    private String path;
    private AgentRun run;

    public static AgentRunExplainRequest agentRunExplainRequest() {
        return new AgentRunExplainRequest();
    }

    public AgentRunExplainRequest withProvider(String provider) {
        this.provider = provider;
        return this;
    }

    /**
     * Only model calls whose path matches this, exactly or as a regex, as {@code /mockserver/retrieve} matches a path.
     */
    public AgentRunExplainRequest withPath(String path) {
        this.path = path;
        return this;
    }

    public AgentRunExplainRequest withRun(AgentRun run) {
        this.run = run;
        return this;
    }

    public String toJson() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        putIfSet(node, "provider", provider);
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
