package org.mockserver.serialization.serializers.schema;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.Test;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

/**
 * Verifies that the OpenAPI 3.1 {@code types} array is translated to the Draft-07 / OAS-3.0
 * {@code type} form during schema serialization rather than being silently
 * dropped.
 */
public class AbstractSchemaSerializerTest {

    private final ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private JsonNode serialize(String... types) throws JsonProcessingException {
        Schema schema = new Schema<>();
        schema.setTypes(new LinkedHashSet<>(Arrays.asList(types)));
        return objectMapper.readTree(objectMapper.writeValueAsString(schema));
    }

    @Test
    public void shouldTranslateNullableStringTypeArray() throws JsonProcessingException {
        // when - ["string","null"]
        JsonNode node = serialize("string", "null");

        // then - type:[string,null] (the validator ignores nullable) + nullable:true, types removed
        assertThat(node.get("type").toString(), is("[\"string\",\"null\"]"));
        assertThat(node.get("nullable").booleanValue(), is(true));
        assertThat(node.get("types"), is(nullValue()));
    }

    @Test
    public void shouldTranslateNullableIntegerTypeArray() throws JsonProcessingException {
        // when - ["integer","null"]
        JsonNode node = serialize("integer", "null");

        // then - type:[integer,null] + nullable:true, types removed
        assertThat(node.get("type").toString(), is("[\"integer\",\"null\"]"));
        assertThat(node.get("nullable").booleanValue(), is(true));
        assertThat(node.get("types"), is(nullValue()));
    }

    @Test
    public void shouldPreserveMultipleNonNullTypesAsArray() throws JsonProcessingException {
        // when - ["string","integer"]
        JsonNode node = serialize("string", "integer");

        // then - type:[string,integer] preserved, no nullable, types removed
        assertThat(node.get("type").isArray(), is(true));
        List<String> typeValues = new java.util.ArrayList<>();
        node.get("type").forEach(t -> typeValues.add(t.asText()));
        assertThat(typeValues, contains("string", "integer"));
        assertThat(node.get("nullable"), is(nullValue()));
        assertThat(node.get("types"), is(nullValue()));
    }

    @Test
    public void shouldAddNullableForMultipleNonNullTypesPlusNull() throws JsonProcessingException {
        // when - ["string","integer","null"]
        JsonNode node = serialize("string", "integer", "null");

        // then - type:[string,integer,null] + nullable:true, types removed
        assertThat(node.get("type").isArray(), is(true));
        List<String> typeValues = new java.util.ArrayList<>();
        node.get("type").forEach(t -> typeValues.add(t.asText()));
        assertThat(typeValues, contains("string", "integer", "null"));
        assertThat(node.get("nullable").booleanValue(), is(true));
        assertThat(node.get("types"), is(nullValue()));
    }

    @Test
    public void shouldHandleSingleElementTypeArray() throws JsonProcessingException {
        // when - ["string"] (existing behaviour, regression guard)
        JsonNode node = serialize("string");

        // then - type:string, no nullable, types removed
        assertThat(node.get("type").asText(), is("string"));
        assertThat(node.get("nullable"), is(nullValue()));
        assertThat(node.get("types"), is(nullValue()));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void shouldWriteEachOpenApi31BooleanSchemaAsItsBoolean() throws JsonProcessingException {
        Map<String, Schema> properties = new LinkedHashMap<>();
        properties.put("forbidden", bool(false));
        properties.put("booleanSchemaValue", bool(true));
        Map<String, Object> example = new LinkedHashMap<>();
        example.put("not", Map.of("booleanSchemaValue", true));
        Map<String, Schema> nested = new LinkedHashMap<>();
        nested.put("inner", new JsonSchema().additionalProperties(bool(false)));
        Schema schema = new JsonSchema()
            .additionalProperties(bool(false))
            .items(bool(false))
            .not(bool(true))
            .propertyNames(bool(true))
            .allOf(List.of(bool(true), new JsonSchema().additionalProperties(bool(false))))
            .patternProperties(Map.of("^x", bool(false)))
            .example(example);
        properties.put("nested", new JsonSchema().properties(nested));
        schema.setProperties(properties);
        schema.setEnum(List.of(example));

        JsonNode node = objectMapper.readTree(objectMapper.writeValueAsString(schema));

        assertThat(node.get("additionalProperties").isBoolean() && !node.get("additionalProperties").booleanValue(), is(true));
        assertThat(node.get("items").toString(), is("false"));
        assertThat(node.get("not").toString(), is("true"));
        assertThat(node.get("propertyNames").toString(), is("true"));
        assertThat(node.get("allOf").toString(), is("[true,{\"additionalProperties\":false}]"));
        assertThat(node.get("patternProperties").toString(), is("{\"^x\":false}"));
        assertThat(node.get("properties").toString(), is("{\"forbidden\":false,\"booleanSchemaValue\":true,\"nested\":{\"properties\":{\"inner\":{\"additionalProperties\":false}}}}"));
        // an example or enum is a value, not a schema, so it is written as given
        assertThat(node.get("example").toString(), is("{\"not\":{\"booleanSchemaValue\":true}}"));
        assertThat(node.get("enum").toString(), is("[{\"not\":{\"booleanSchemaValue\":true}}]"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void shouldWriteABooleanSchemaAsItsBooleanUnderEverySchemaKeyword() throws JsonProcessingException {
        // keyword, how to set a false schema on it, and how it is written
        Object[][] keywords = {
            {"additionalProperties", (BiConsumer<Schema, Schema>) Schema::setAdditionalProperties, "false"},
            {"items", (BiConsumer<Schema, Schema>) Schema::setItems, "false"},
            {"additionalItems", (BiConsumer<Schema, Schema>) Schema::setAdditionalItems, "false"},
            {"prefixItems", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setPrefixItems(List.of(value)), "[false]"},
            {"contains", (BiConsumer<Schema, Schema>) Schema::setContains, "false"},
            {"not", (BiConsumer<Schema, Schema>) Schema::setNot, "false"},
            {"if", (BiConsumer<Schema, Schema>) Schema::setIf, "false"},
            {"then", (BiConsumer<Schema, Schema>) Schema::setThen, "false"},
            {"else", (BiConsumer<Schema, Schema>) Schema::setElse, "false"},
            {"propertyNames", (BiConsumer<Schema, Schema>) Schema::setPropertyNames, "false"},
            {"unevaluatedProperties", (BiConsumer<Schema, Schema>) Schema::setUnevaluatedProperties, "false"},
            {"unevaluatedItems", (BiConsumer<Schema, Schema>) Schema::setUnevaluatedItems, "false"},
            {"contentSchema", (BiConsumer<Schema, Schema>) Schema::setContentSchema, "false"},
            {"allOf", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setAllOf(List.of(value)), "[false]"},
            {"anyOf", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setAnyOf(List.of(value)), "[false]"},
            {"oneOf", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setOneOf(List.of(value)), "[false]"},
            {"properties", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setProperties(Map.of("a", value)), "{\"a\":false}"},
            {"patternProperties", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setPatternProperties(Map.of("^a", value)), "{\"^a\":false}"},
            {"dependentSchemas", (BiConsumer<Schema, Schema>) (schema, value) -> schema.setDependentSchemas(Map.of("a", value)), "{\"a\":false}"},
        };
        for (Object[] keyword : keywords) {
            Schema schema = new JsonSchema();
            // a 2020-12 schema is written with its own keywords, not rewritten as draft 7 reads them
            schema.set$schema("https://json-schema.org/draft/2020-12/schema");
            ((BiConsumer<Schema, Schema>) keyword[1]).accept(schema, bool(false));

            JsonNode node = objectMapper.readTree(objectMapper.writeValueAsString(schema));

            assertThat((String) keyword[0], String.valueOf(node.get((String) keyword[0])), is(keyword[2]));
        }
    }

    @Test
    public void shouldNotWalkAnOpenApi30SchemaWhichCannotHoldABooleanSchema() throws JsonProcessingException {
        // the walk is skipped for 3.0 and Swagger 2 schemas, so their writes cost what they did before 3.1 booleans were read;
        // a 3.0 root with a 3.1 boolean below it is built here only to show that, as no parsed spec produces one
        Schema<?> schema = new Schema<>().additionalProperties(bool(false));

        JsonNode node = objectMapper.readTree(objectMapper.writeValueAsString(schema));

        assertThat(node.get("additionalProperties").toString(), is("{\"booleanSchemaValue\":false}"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void shouldWriteKeywordsTheValidatorReadsDifferentlyAsBeforeUnlessTheSchemaDeclares2020() throws JsonProcessingException {
        // without a 2020-12 $schema the validator reads no prefixItems or minContains, so the keywords beside them stay unread
        Schema tuple = new JsonSchema().prefixItems(List.of(bool(false))).items(bool(false));
        tuple.setAdditionalItems(bool(false));
        JsonNode node = objectMapper.readTree(objectMapper.writeValueAsString(new JsonSchema().properties(Map.of("t", tuple))));
        assertThat(node.get("properties").get("t").get("prefixItems").toString(), is("[false]"));
        assertThat(node.get("properties").get("t").get("items").toString(), is("{\"booleanSchemaValue\":false}"));
        assertThat(node.get("properties").get("t").get("additionalItems").toString(), is("{\"booleanSchemaValue\":false}"));
        node = objectMapper.readTree(objectMapper.writeValueAsString(new JsonSchema().contains(bool(false)).minContains(0)));
        assertThat(node.get("contains").toString(), is("{\"booleanSchemaValue\":false}"));

        Schema declared = new JsonSchema().prefixItems(List.of(bool(false))).items(bool(false)).contains(bool(false)).minContains(0);
        declared.set$schema("https://json-schema.org/draft/2020-12/schema");
        node = objectMapper.readTree(objectMapper.writeValueAsString(declared));
        assertThat(node.get("items").toString(), is("false"));
        assertThat(node.get("contains").toString(), is("false"));

        // draft 4 to 7 ignore the $ref siblings swagger-parser merges in, so a schema declaring one is not walked
        Schema draft7 = new JsonSchema().additionalProperties(bool(false));
        draft7.set$schema("http://json-schema.org/draft-07/schema#");
        assertThat(objectMapper.readTree(objectMapper.writeValueAsString(draft7)).get("additionalProperties").toString(), is("{\"booleanSchemaValue\":false}"));
    }

    private static Schema<?> bool(boolean value) {
        return new JsonSchema().booleanSchemaValue(value);
    }
}
