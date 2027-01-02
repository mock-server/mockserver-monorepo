package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.mockserver.client.AgentRunCheck.OBJECT_MAPPER;
import static org.mockserver.client.AgentRunCheck.putIfSet;

/**
 * What {@link MockServerClient#verifyStructuredOutput(StructuredOutputCheck)} validates: the output text of the
 * recorded model responses, against a JSON Schema. Only the fields you set are sent.
 */
public final class StructuredOutputCheck {

    private String provider;
    private JsonNode schema;
    private String path;
    private AgentRun run;

    public static StructuredOutputCheck structuredOutputCheck() {
        return new StructuredOutputCheck();
    }

    public StructuredOutputCheck withProvider(String provider) {
        this.provider = provider;
        return this;
    }

    /**
     * The JSON Schema, as a {@link JsonNode}, JSON text or an object Jackson can write, such as a {@code Map}.
     */
    public StructuredOutputCheck withSchema(Object schema) {
        this.schema = AgentRunCheck.json(schema);
        return this;
    }

    /**
     * Only model calls whose path matches this, exactly or as a regex, as {@code /mockserver/retrieve} matches a path.
     */
    public StructuredOutputCheck withPath(String path) {
        this.path = path;
        return this;
    }

    public StructuredOutputCheck withRun(AgentRun run) {
        this.run = run;
        return this;
    }

    public String toJson() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        putIfSet(node, "provider", provider);
        if (schema != null) {
            node.set("schema", schema);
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
