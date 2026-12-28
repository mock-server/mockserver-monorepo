package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.ExecutionConfig;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.sameInstance;

/**
 * Differential check of {@link CappedErrorsExecutionContext} against networknt's own context: across a corpus of
 * schemas that use every keyword which evaluates subschemas into temporary error lists, or compares error counts,
 * each input must pass or fail the same way and give the same number of errors, however few errors the context
 * keeps, and the context must never keep more errors than its limit. With no errors dropped, the errors themselves
 * must be the same.
 */
public class CappedErrorsExecutionContextTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int[] KEPT = {0, 1, 2, 5};

    static final String[][] SCHEMAS = {
        {"7", "{\"type\":\"array\",\"items\":{\"type\":\"string\"}}"},
        {"7", "{\"oneOf\":[{\"type\":\"array\",\"items\":{\"type\":\"string\"}},{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}]}"},
        {"7", "{\"anyOf\":[{\"type\":\"array\",\"items\":{\"type\":\"string\"}},{\"type\":\"object\",\"additionalProperties\":{\"type\":\"integer\"}}]}"},
        {"7", "{\"allOf\":[{\"type\":\"array\"},{\"items\":{\"type\":[\"string\",\"null\"]}},{\"maxItems\":30}]}"},
        {"7", "{\"not\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}}"},
        {"7", "{\"not\":{\"items\":{\"not\":{\"type\":\"integer\"}}}}"},
        {"7", "{\"if\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},\"then\":{\"maxItems\":3},\"else\":{\"items\":{\"type\":\"string\"}}}"},
        {"7", "{\"type\":\"array\",\"contains\":{\"type\":\"object\",\"required\":[\"a\"]},\"items\":{\"oneOf\":[{\"type\":\"integer\"},{\"type\":\"object\"}]}}"},
        {"7", "{\"type\":\"object\",\"propertyNames\":{\"maxLength\":2},\"additionalProperties\":{\"type\":\"string\"}}"},
        {"7", "{\"type\":\"object\",\"patternProperties\":{\"^a\":{\"type\":\"integer\"},\"^b\":{\"anyOf\":[{\"type\":\"string\"},{\"type\":\"array\",\"items\":{\"type\":\"boolean\"}}]}},\"additionalProperties\":false}"},
        {"7", "{\"definitions\":{\"n\":{\"anyOf\":[{\"type\":\"integer\"},{\"type\":\"array\",\"items\":{\"$ref\":\"#/definitions/n\"}}]}},\"$ref\":\"#/definitions/n\"}"},
        {"7", "{\"type\":[\"array\",\"object\"],\"items\":{\"type\":\"number\",\"minimum\":3},\"dependencies\":{\"a\":{\"required\":[\"b\"]}}}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"}},\"patternProperties\":{\"^b\":{\"type\":\"string\"}},\"unevaluatedProperties\":false}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"anyOf\":[{\"properties\":{\"a\":{\"type\":\"integer\"}}},{\"properties\":{\"b\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}}}}],\"unevaluatedProperties\":false}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"type\":\"array\",\"items\":[{\"type\":\"integer\"},{\"type\":\"string\"}],\"unevaluatedItems\":{\"type\":\"boolean\"}}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"type\":\"array\",\"contains\":{\"type\":\"integer\"},\"minContains\":2,\"maxContains\":4,\"unevaluatedItems\":{\"type\":\"string\"}}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"if\":{\"properties\":{\"k\":{\"const\":1}},\"required\":[\"k\"]},\"then\":{\"properties\":{\"v\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}}},\"else\":{\"properties\":{\"v\":{\"type\":\"string\"}}},\"unevaluatedProperties\":false}"},
        {"2019", "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"oneOf\":[{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"unevaluatedItems\":false}],\"dependentSchemas\":{\"x\":{\"required\":[\"y\"]}}}"},
        {"4", "{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"type\":\"array\",\"items\":{\"oneOf\":[{\"type\":\"string\",\"maxLength\":1},{\"type\":\"integer\",\"maximum\":5}]},\"uniqueItems\":true}"},
    };

    @Test
    public void shouldPassOrFailTheSameWayAndCountTheSameErrorsWhateverIsKept() throws Exception {
        List<JsonNode> inputs = inputs();
        int compared = 0;
        int failing = 0;
        int dropped = 0;
        for (String[] schemaAndDialect : SCHEMAS) {
            Schema schema = schema(schemaAndDialect[0], schemaAndDialect[1]);
            for (JsonNode input : inputs) {
                String json = OBJECT_MAPPER.writeValueAsString(input);
                List<Error> plain = schema.validate(json, InputFormat.JSON);
                failing += plain.isEmpty() ? 0 : 1;

                List<Error> unlimited = schema.validate(new CappedErrorsExecutionContext(ExecutionConfig.builder().build(), Integer.MAX_VALUE), json, InputFormat.JSON);
                assertThat(describe(schemaAndDialect[1], json, Integer.MAX_VALUE), texts(unlimited), is(texts(plain)));

                for (int kept : KEPT) {
                    List<Error> capped = schema.validate(new CappedErrorsExecutionContext(ExecutionConfig.builder().build(), kept), json, InputFormat.JSON);
                    String description = describe(schemaAndDialect[1], json, kept);
                    assertThat(description, capped.isEmpty(), is(plain.isEmpty()));
                    assertThat(description, capped.size(), is(plain.size()));
                    assertThat(description, keptErrors(capped), lessThanOrEqualTo((long) kept));
                    dropped += capped.stream().filter(error -> error == CappedErrorsExecutionContext.NOT_KEPT).count() > 0 ? 1 : 0;
                    compared++;
                }
            }
        }
        // the corpus must exercise both outcomes and actually drop errors, or the comparison proves nothing
        assertThat(compared, greaterThan(SCHEMAS.length * KEPT.length * 50));
        assertThat(failing, greaterThan(SCHEMAS.length * 10));
        assertThat(dropped, greaterThan(SCHEMAS.length * 10));
    }

    @Test
    public void shouldKeepTheConfiguredNumberOfErrorsAcrossEveryListAndCountTheRest() {
        CappedErrorsExecutionContext context = new CappedErrorsExecutionContext(ExecutionConfig.builder().build(), 3);
        Error[] error = errors(11);
        List<Error> root = context.getErrors();
        List<Error> nested = new ArrayList<>();

        context.setErrors(nested);
        context.addError(error[0]);
        context.addError(error[1]);
        context.setErrors(root);
        context.addError(error[2]);
        root.addAll(nested);
        root.addAll(nested);
        for (int i = 3; i < 10; i++) {
            context.addError(error[i]);
        }
        context.setErrors(nested);
        context.addError(error[10]);

        assertThat(root.size(), is(12));
        assertThat(keptErrors(root), is(3L));
        assertThat(root.subList(0, 5), contains(error[2], error[0], error[1], error[0], error[1]));
        assertThat(nested.size(), is(3));
        assertThat(nested.get(2), sameInstance(CappedErrorsExecutionContext.NOT_KEPT));
    }

    @Test
    public void shouldKeepEveryErrorUpToTheErrorsAlwaysKept() {
        CappedErrorsExecutionContext context = new CappedErrorsExecutionContext(ExecutionConfig.builder().build());
        for (Error error : errors(CappedErrorsExecutionContext.ALWAYS_KEPT)) {
            context.addError(error);
        }

        assertThat(keptErrors(context.getErrors()), is((long) CappedErrorsExecutionContext.ALWAYS_KEPT));
    }

    @Test
    public void shouldNeverKeepFewerThanTheErrorsAlwaysKept() {
        assertThat(CappedErrorsExecutionContext.keptErrors(1), is(CappedErrorsExecutionContext.ALWAYS_KEPT));
        assertThat(CappedErrorsExecutionContext.keptErrors(JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS), is((int) (JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS / CappedErrorsExecutionContext.MIN_CHARACTERS_PER_ERROR)));
        assertThat(CappedErrorsExecutionContext.keptErrors(Long.MAX_VALUE), is(Integer.MAX_VALUE));
    }

    private static Schema schema(String dialect, String schema) {
        SpecificationVersion version = "2019".equals(dialect) ? SpecificationVersion.DRAFT_2019_09 : "4".equals(dialect) ? SpecificationVersion.DRAFT_4 : SpecificationVersion.DRAFT_7;
        return SchemaRegistry.withDefaultDialect(version).getSchema(schema, InputFormat.JSON);
    }

    private static Error[] errors(int count) {
        Error[] errors = new Error[count];
        for (int i = 0; i < count; i++) {
            errors[i] = Error.builder().keyword("type").message("error " + i).build();
        }
        return errors;
    }

    private static long keptErrors(List<Error> errors) {
        Set<Error> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Error error : errors) {
            if (error != CappedErrorsExecutionContext.NOT_KEPT) {
                kept.add(error);
            }
        }
        return kept.size();
    }

    private static List<String> texts(List<Error> errors) {
        return errors.stream().map(String::valueOf).collect(Collectors.toList());
    }

    private static String describe(String schema, String json, int kept) {
        return "schema " + schema + " input " + (json.length() > 300 ? json.substring(0, 300) + "..." : json) + " kept " + kept;
    }

    static List<JsonNode> inputs() throws Exception {
        List<JsonNode> inputs = new ArrayList<>();
        for (String fixed : new String[]{
            "[]", "{}", "null", "1", "\"s\"", "true",
            "[1,2,3]", "[\"a\",\"b\"]", "[1,\"a\",null,true,{}]", "[{\"a\":1},{\"b\":2},3]",
            "{\"a\":1}", "{\"a\":\"x\",\"b\":[true,1]}", "{\"abc\":1,\"b\":\"s\",\"c\":null}", "{\"k\":1,\"v\":[1,2]}",
            "{\"k\":1,\"v\":[\"x\",2]}", "{\"k\":2,\"v\":\"s\"}", "{\"x\":1}", "{\"x\":1,\"y\":2}", "[[1,[2,\"a\"]],3]",
            "[1,\"a\",false]", "[1,1,2]", "[\"a\",\"bb\",6]"
        }) {
            inputs.add(OBJECT_MAPPER.readTree(fixed));
        }
        Random random = new Random(20_261_227L);
        for (int i = 0; i < 60; i++) {
            inputs.add(randomValue(random, 0));
        }
        for (int size : new int[]{8, 40}) {
            ArrayNode mixed = JsonNodeFactory.instance.arrayNode();
            ArrayNode numbers = JsonNodeFactory.instance.arrayNode();
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            for (int i = 0; i < size; i++) {
                mixed.add(randomValue(random, 2));
                numbers.add(i);
                object.put((i % 2 == 0 ? "a" : "bcd") + i, i % 3 == 0 ? "s" + i : null);
            }
            inputs.add(mixed);
            inputs.add(numbers);
            inputs.add(object);
        }
        return inputs;
    }

    private static JsonNode randomValue(Random random, int depth) {
        JsonNodeFactory factory = JsonNodeFactory.instance;
        switch (depth > 2 ? random.nextInt(4) : random.nextInt(6)) {
            case 0:
                return factory.numberNode(random.nextInt(8));
            case 1:
                return factory.textNode(random.nextBoolean() ? "a" : "bcd");
            case 2:
                return random.nextBoolean() ? factory.booleanNode(random.nextBoolean()) : factory.nullNode();
            case 3:
                return factory.numberNode(random.nextDouble() * 10);
            case 4: {
                ArrayNode array = factory.arrayNode();
                int size = random.nextInt(7);
                for (int i = 0; i < size; i++) {
                    array.add(randomValue(random, depth + 1));
                }
                return array;
            }
            default: {
                ObjectNode object = factory.objectNode();
                int size = random.nextInt(5);
                for (int i = 0; i < size; i++) {
                    String[] names = {"a", "b", "bb", "k", "v", "x", "y", "abc"};
                    object.set(names[random.nextInt(names.length)], randomValue(random, depth + 1));
                }
                return object;
            }
        }
    }
}
