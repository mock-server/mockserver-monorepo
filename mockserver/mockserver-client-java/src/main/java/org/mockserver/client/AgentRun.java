package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * One agent run: the recorded requests whose header, query parameter or cookie {@code name} carries exactly
 * {@code value}. Give each run its own value, for example {@code AgentRun.header("x-eval-run", "paris-3")}.
 *
 * @param source {@code header}, {@code queryParameter} or {@code cookie}
 * @param name   the header, query parameter or cookie name
 * @param value  the value that marks this run's requests
 */
public record AgentRun(String source, String name, String value) {

    public static AgentRun header(String name, String value) {
        return new AgentRun("header", name, value);
    }

    public static AgentRun queryParameter(String name, String value) {
        return new AgentRun("queryParameter", name, value);
    }

    public static AgentRun cookie(String name, String value) {
        return new AgentRun("cookie", name, value);
    }

    ObjectNode toJson(ObjectMapper objectMapper) {
        ObjectNode node = objectMapper.createObjectNode();
        AgentRunCheck.putIfSet(node, "source", source);
        AgentRunCheck.putIfSet(node, "name", name);
        AgentRunCheck.putIfSet(node, "value", value);
        return node;
    }

    static AgentRun fromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new AgentRun(AgentRunVerdict.text(node, "source"), AgentRunVerdict.text(node, "name"), AgentRunVerdict.text(node, "value"));
    }
}
