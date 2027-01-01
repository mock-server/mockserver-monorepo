package org.mockserver.serialization.serializers.schema;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import com.google.common.collect.ImmutableList;
import io.swagger.v3.oas.models.SpecVersion;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("rawtypes")
public class AbstractSchemaSerializer<T extends Schema> extends StdSerializer<T> {
    private static final long serialVersionUID = 1L;

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.buildObjectMapperWithOnlyConfigurationDefaults();
    private static final List<String> fieldsToRemove = ImmutableList.of(
        "exampleSetFlag",
        "types"
    );
    /** the keywords whose value is one schema, or an array of schemas */
    private static final Set<String> SCHEMA_KEYWORDS = Set.of(
        "additionalProperties", "items", "additionalItems", "prefixItems", "contains", "not", "if", "then", "else",
        "propertyNames", "unevaluatedProperties", "unevaluatedItems", "contentSchema", "allOf", "anyOf", "oneOf"
    );
    /** the keywords whose value maps names to schemas */
    private static final Set<String> SCHEMA_MAP_KEYWORDS = Set.of("properties", "patternProperties", "dependentSchemas");

    public AbstractSchemaSerializer(Class<T> type) {
        super(type);
    }

    @Override
    public void serialize(T schema, JsonGenerator jgen, SerializerProvider provider) throws IOException {
        ObjectNode jsonNodes = OBJECT_MAPPER.convertValue(schema, ObjectNode.class);
        recurse(jsonNodes, AbstractSchemaSerializer::normalise);
        // only an OpenAPI 3.1 schema can hold a boolean schema, so 3.0 and Swagger 2 schemas skip the walk
        if (schema.getSpecVersion() == SpecVersion.V31) {
            String dialect = jsonNodes.get("$schema") instanceof TextNode declared ? declared.textValue() : "";
            // draft 4 to 7 ignore $ref siblings, which swagger-parser merges in, so such a schema is written as before
            if (!dialect.contains("draft-0")) {
                writeBooleanSchemasAsBooleans(jsonNodes, dialect.contains("draft/2020-12"));
            }
        }
        jgen.writeObject(jsonNodes);
    }

    /**
     * The changes made to each object of a converted schema before it is written.
     */
    public static void normalise(JsonNode node) {
        if (node instanceof ObjectNode) {
            ObjectNode objectNode = (ObjectNode) node;
            translateOas31Types(objectNode);
            normalizeExclusiveBounds(objectNode);
            objectNode.remove(fieldsToRemove);
        }
    }

    /**
     * Writes each OpenAPI 3.1 boolean schema below a schema keyword as the boolean it is, as swagger-core's own 3.1
     * serializer does. Converted as a bean it is {@code {"booleanSchemaValue": false}}, an unknown keyword to JSON
     * Schema that allows anything. Only schema keywords are walked, so a value such as an {@code enum} is left as it is.
     * Unless the schema declares 2020-12, the validator reads it as a draft without {@code prefixItems} or
     * {@code minContains}, where {@code items: false} would empty a tuple and {@code contains: false} refuse an array
     * {@code minContains: 0} allows, so {@code items}, {@code additionalItems} and {@code contains} beside them are
     * written as before.
     */
    private static void writeBooleanSchemasAsBooleans(ObjectNode schema, boolean draft2020) {
        boolean tuple = !draft2020 && schema.has("prefixItems");
        boolean countedContains = !draft2020 && schema.has("minContains");
        for (Map.Entry<String, JsonNode> keyword : schema.properties()) {
            String name = keyword.getKey();
            if (tuple && ("items".equals(name) || "additionalItems".equals(name)) || countedContains && "contains".equals(name)) {
                continue;
            }
            if (SCHEMA_KEYWORDS.contains(name)) {
                if (keyword.getValue() instanceof ArrayNode schemas) {
                    for (int i = 0; i < schemas.size(); i++) {
                        schemas.set(i, asSchema(schemas.get(i), draft2020));
                    }
                } else {
                    keyword.setValue(asSchema(keyword.getValue(), draft2020));
                }
            } else if (SCHEMA_MAP_KEYWORDS.contains(name) && keyword.getValue() instanceof ObjectNode schemas) {
                for (Map.Entry<String, JsonNode> named : schemas.properties()) {
                    named.setValue(asSchema(named.getValue(), draft2020));
                }
            }
        }
    }

    /**
     * @return the boolean that a boolean schema is, else the schema with the boolean schemas below it written as booleans
     */
    private static JsonNode asSchema(JsonNode schema, boolean draft2020) {
        if (schema instanceof ObjectNode objectSchema) {
            JsonNode value = objectSchema.get("booleanSchemaValue");
            if (value != null && value.isBoolean()) {
                return BooleanNode.valueOf(value.booleanValue());
            }
            writeBooleanSchemasAsBooleans(objectSchema, draft2020);
        }
        return schema;
    }

    /**
     * Translates an OpenAPI 3.1 {@code types} array into the {@code type} keyword the draft 7
     * validator reads, so the type information is never silently dropped. The redundant
     * {@code types} field is removed afterwards (see {@link #fieldsToRemove}).
     * <ul>
     *   <li>Does nothing if {@code type} is already present.</li>
     *   <li>{@code ["string"]} -> {@code type: "string"}.</li>
     *   <li>Multiple non-null types (e.g. {@code ["string","integer"]}) -> {@code type} as a
     *       JSON-schema array of them.</li>
     *   <li>Non-null types plus {@code "null"} (e.g. {@code ["string","null"]}) -> {@code type} as a
     *       JSON-schema array ending in {@code "null"}, plus {@code nullable: true}.</li>
     * </ul>
     */
    private static void translateOas31Types(ObjectNode objectNode) {
        JsonNode typesNode = objectNode.get("types");
        if (typesNode == null || !typesNode.isArray() || typesNode.isEmpty() || objectNode.has("type")) {
            return;
        }
        ArrayNode nonNullTypes = OBJECT_MAPPER.createArrayNode();
        boolean hasNull = false;
        for (JsonNode typeNode : typesNode) {
            if (typeNode.isNull() || "null".equals(typeNode.asText())) {
                hasNull = true;
            } else {
                nonNullTypes.add(typeNode.asText());
            }
        }
        if (hasNull && !nonNullTypes.isEmpty()) {
            // the validator ignores nullable, so null is a type of its own; nullable is still written for blank values
            objectNode.set("type", nonNullTypes.add("null"));
            if (!objectNode.has("nullable")) {
                objectNode.put("nullable", true);
            }
        } else if (nonNullTypes.size() == 1) {
            objectNode.put("type", nonNullTypes.get(0).asText());
        } else if (nonNullTypes.size() > 1) {
            objectNode.set("type", nonNullTypes);
        }
    }

    private static void normalizeExclusiveBounds(ObjectNode node) {
        normalizeExclusiveBound(node, "exclusiveMinimum", "minimum");
        normalizeExclusiveBound(node, "exclusiveMaximum", "maximum");
    }

    private static void normalizeExclusiveBound(ObjectNode node, String exclusiveField, String boundField) {
        JsonNode exclusiveNode = node.get(exclusiveField);
        if (exclusiveNode != null && exclusiveNode.isBoolean()) {
            if (exclusiveNode.booleanValue()) {
                JsonNode boundNode = node.get(boundField);
                if (boundNode != null && boundNode.isNumber()) {
                    node.set(exclusiveField, boundNode);
                    node.remove(boundField);
                } else {
                    node.remove(exclusiveField);
                }
            } else {
                node.remove(exclusiveField);
            }
        }
    }

    private void recurse(JsonNode node, Consumer<JsonNode> jsonNodeCallable) {
        jsonNodeCallable.accept(node);
        for (JsonNode jsonNode : node) {
            recurse(jsonNode, jsonNodeCallable);
        }
    }
}
