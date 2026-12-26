package org.mockserver.async;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.async.asyncapi.AsyncApiMessage;
import org.mockserver.async.validation.AsyncApiSchemaValidator;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Synthesis from a schema is bounded: a schema asking for a huge example is refused with an error naming the limit,
 * however the size arises (one keyword, nesting, or {@code $ref} fan-out), and a recursive schema terminates.
 */
public class MessageExampleGeneratorLimitsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final MessageExampleGenerator generator = new MessageExampleGenerator();

    private String generate(String schema) throws Exception {
        return generator.generateExample(new AsyncApiMessage("big", MAPPER.readTree(schema), List.of(), null, null));
    }

    private IllegalArgumentException refused(String schema) {
        return assertThrows(IllegalArgumentException.class, () -> generate(schema));
    }

    @Test
    public void shouldRefuseMinItemsAboveTheArrayLimit() {
        IllegalArgumentException e = refused("{\"type\":\"array\",\"items\":{\"type\":\"integer\"},\"minItems\":1000000000}");
        assertThat(e.getMessage(), allOf(containsString("MAX_SYNTHESIZED_ARRAY_ITEMS"), containsString("message 'big'"),
            containsString("minItems 1000000000")));
    }

    @Test
    public void shouldAllowMinItemsAtTheArrayLimit() throws Exception {
        String example = generate("{\"type\":\"array\",\"items\":{\"type\":\"integer\"},\"minItems\":"
            + MessageExampleGenerator.MAX_SYNTHESIZED_ARRAY_ITEMS + "}");
        assertThat(MAPPER.readTree(example).size(), is(MessageExampleGenerator.MAX_SYNTHESIZED_ARRAY_ITEMS));
    }

    @Test
    public void shouldRefuseMinLengthAboveTheStringLimit() {
        IllegalArgumentException e = refused("{\"type\":\"object\",\"properties\":{\"blob\":{\"type\":\"string\",\"minLength\":2000000000}}}");
        assertThat(e.getMessage(), allOf(containsString("MAX_SYNTHESIZED_STRING_LENGTH"), containsString("$.blob")));
    }

    @Test
    public void shouldRefuseNestedArraysWhoseTotalExceedsTheValueLimit() {
        // each array is within the per-array limit; together they would hold a million values
        IllegalArgumentException e = refused("{\"type\":\"array\",\"minItems\":1000,\"items\":"
            + "{\"type\":\"array\",\"minItems\":1000,\"items\":{\"type\":\"integer\"}}}");
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_NODES"));
    }

    @Test
    public void shouldRefuseManyLongStringsWhoseTotalExceedsTheCharacterLimit() {
        IllegalArgumentException e = refused("{\"type\":\"array\",\"minItems\":1000,\"items\":{\"type\":\"string\",\"minLength\":60000}}");
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_CHARACTERS"));
    }

    @Test
    public void shouldRefuseRefFanOutWhoseTotalExceedsTheValueLimit() {
        // ten properties per level, each referring to the next level: 10^8 values from a tiny schema
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("$ref", "#/components/schemas/L0");
        ObjectNode schemas = schema.putObject("components").putObject("schemas");
        for (int level = 0; level < 8; level++) {
            ObjectNode properties = schemas.putObject("L" + level).put("type", "object").putObject("properties");
            for (int p = 0; p < 10; p++) {
                if (level == 7) {
                    properties.putObject("p" + p).put("type", "integer");
                } else {
                    properties.putObject("p" + p).put("$ref", "#/components/schemas/L" + (level + 1));
                }
            }
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> generator.generateExample(new AsyncApiMessage("big", schema, List.of(), null, null)));
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_NODES"));
    }

    @Test
    public void shouldRefuseLargeDefaultsCopiedThroughRefFanOut() {
        ObjectNode schema = MAPPER.createObjectNode();
        ObjectNode properties = schema.put("type", "object").putObject("properties");
        for (int p = 0; p < 200; p++) {
            properties.putObject("p" + p).put("$ref", "#/components/schemas/Big");
        }
        schema.putObject("components").putObject("schemas").putObject("Big")
            .put("type", "string").put("default", "x".repeat(10_000));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> generator.generateExample(new AsyncApiMessage("big", schema, List.of(), null, null)));
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_CHARACTERS"));
    }

    @Test
    public void shouldRefuseSchemasNestedDeeperThanTheDepthLimit() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("$ref", "#/components/schemas/S0");
        ObjectNode schemas = schema.putObject("components").putObject("schemas");
        for (int i = 0; i < 100; i++) {
            schemas.putObject("S" + i).put("type", "object").putObject("properties")
                .putObject("next").put("$ref", "#/components/schemas/S" + (i + 1));
        }
        schemas.putObject("S100").put("type", "integer");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> generator.generateExample(new AsyncApiMessage("deep", schema, List.of(), null, null)));
        assertThat(e.getMessage(), containsString("MAX_SCHEMA_DEPTH"));
    }

    @Test
    public void shouldStopAtARecursiveRefAndStillProduceAConformingExample() throws Exception {
        String schema = "{\"$ref\":\"#/components/schemas/Node\",\"components\":{\"schemas\":{\"Node\":{"
            + "\"type\":\"object\",\"required\":[\"name\"],\"properties\":{"
            + "\"name\":{\"type\":\"string\"},"
            + "\"parent\":{\"$ref\":\"#/components/schemas/Node\"},"
            + "\"children\":{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/Node\"}}}}}}}";
        String example = generate(schema);
        JsonNode node = MAPPER.readTree(example);
        assertThat(node.get("name").asText(), is("string"));
        assertThat("the recursive property is left out", node.has("parent"), is(false));
        assertThat(node.get("children").size(), is(0));
        assertThat(new AsyncApiSchemaValidator().validate(example, MAPPER.readTree(schema)).isValid(), is(true));
    }

    // "[" does not compile, so running it would throw or skip the hint; the generator does not run it
    @Test
    public void shouldNotRunASchemaPattern() throws Exception {
        String schema = MAPPER.createObjectNode().put("type", "string").put("pattern", "[").toString();
        assertThat(generate(schema), is("\"string\""));
    }

    @Test
    public void shouldNotRunASchemaPatternWhenBuildingHttpExpectations() {
        String spec = "{\"asyncapi\":\"2.6.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{\"c\":"
            + "{\"subscribe\":{\"message\":{\"payload\":{\"type\":\"string\",\"pattern\":\"[\"}}}}}}";
        assertThat(new org.mockserver.async.controlplane.AsyncApiHttpExpectationGenerator().generateSerialized(spec),
            containsString("\\\"string\\\""));
    }

    // 90,000 items reach one 400,000-character pointer: resolved, and charged, once per example rather than once per item
    @Test(timeout = 10_000)
    public void shouldResolveEachRefOncePerExample() throws Exception {
        String key = "k".repeat(40_000);
        String pointer = "#/x" + ("/" + key).repeat(10);
        String chain = ("{\"" + key + "\":").repeat(10) + "{\"type\":\"boolean\"}" + "}".repeat(10);
        String schema = "{\"type\":\"array\",\"minItems\":300,\"items\":{\"type\":\"array\",\"minItems\":300,"
            + "\"items\":{\"$ref\":\"" + pointer + "\"}},\"x\":" + chain + "}";
        assertThat(MAPPER.readTree(generate(schema)).get(299).get(299).asBoolean(), is(false));
    }

    @Test
    public void shouldChargeTheLengthOfEachRefResolved() {
        String key = "k".repeat(40_000);
        String pointer = "#/x" + ("/" + key).repeat(30);
        String chain = ("{\"" + key + "\":").repeat(30) + "{\"type\":\"boolean\"}" + "}".repeat(30);
        IllegalArgumentException e = refused("{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"" + pointer + "\"}},\"x\":" + chain + "}");
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_CHARACTERS"));
    }

    @Test
    public void shouldRefuseAMinLengthBeyondTheIntRangeRatherThanWrapIt() {
        IllegalArgumentException e = refused("{\"type\":\"string\",\"minLength\":4294967297}");
        assertThat(e.getMessage(), containsString("MAX_SYNTHESIZED_STRING_LENGTH"));
    }

    @Test
    public void shouldReadAMaxLengthBeyondTheIntRangeAsUnbounded() throws Exception {
        assertThat(generate("{\"type\":\"string\",\"maxLength\":4294967297}"), is("\"string\""));
    }

    @Test
    public void shouldTruncateALongPathInTheLimitMessage() {
        String key = "k".repeat(10_000);
        IllegalArgumentException e = refused("{\"type\":\"object\",\"properties\":{\"" + key
            + "\":{\"type\":\"string\",\"minLength\":70000}}}");
        assertThat(e.getMessage(), allOf(containsString("MAX_SYNTHESIZED_STRING_LENGTH"), containsString("...")));
        assertThat(e.getMessage().length(), lessThan(1_000));
    }

    @Test
    public void shouldNotApplyLimitsToAnExplicitExample() throws Exception {
        JsonNode bigExample = MAPPER.getNodeFactory().textNode("x".repeat(MessageExampleGenerator.MAX_SYNTHESIZED_CHARACTERS + 1));
        String example = generator.generateExample(new AsyncApiMessage("explicit",
            MAPPER.readTree("{\"type\":\"string\",\"minLength\":2000000000}"), List.of(bigExample), null, null));
        assertThat(example.length(), is(MessageExampleGenerator.MAX_SYNTHESIZED_CHARACTERS + 3));
    }

    @Test
    public void shouldCutALongMessageNameInALimitError() {
        ObjectNode schema = MAPPER.createObjectNode();
        ObjectNode properties = schema.put("type", "object").putObject("properties");
        for (int p = 0; p < 200; p++) {
            properties.putObject("p" + p).put("$ref", "#/components/schemas/Big");
        }
        schema.putObject("components").putObject("schemas").putObject("Big")
            .put("type", "string").put("default", "x".repeat(10_000));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> generator.generateExample(new AsyncApiMessage("n".repeat(20_000), schema, List.of(), null, null)));
        assertThat(e.getMessage(), containsString("...(20000 chars)"));
        assertThat(e.getMessage().length(), lessThan(2_000));
    }

    @Test
    public void shouldLogAtMostTenExamplesThatFailToSerializePerBudget() {
        // Jackson refuses to write more than 1,000 nested levels
        JsonNode deep = MAPPER.createArrayNode();
        for (int depth = 0; depth < 1_100; depth++) {
            deep = MAPPER.createArrayNode().add(deep);
        }
        List<String> warnings = new java.util.ArrayList<>();
        MessageExampleGenerator.Budget budget = new MessageExampleGenerator.Budget(warnings::add);

        for (int i = 0; i < 50; i++) {
            assertThat(generator.generateExample(new AsyncApiMessage("m".repeat(1_000), null, List.of(deep), null, null), budget), is("{}"));
        }

        assertThat(warnings, hasSize(11));
        assertThat(warnings.get(0), startsWith("Failed to serialize payload example for message 'mmm"));
        for (String warning : warnings) {
            assertThat(warning.length(), lessThan(400));
        }
        assertThat(warnings.get(10), is("More examples of this spec fail to serialize, not logged"
            + " (MessageExampleGenerator.MAX_LOGGED_SERIALISATION_FAILURES)"));
    }
}
