package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import org.junit.Test;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

/**
 * Every schema {@link JsonSchemaDefinitionChecker} refuses already could not work when it was matched before the
 * check existed: it did not compile, or no request matched it, each one either failing or undecided. And every schema
 * that did not compile is refused. The matcher here is the one {@link JsonSchemaValidator} built before the check: the
 * registry its {@code $schema} picks, and the schema as written, with no fallback for an unsupported {@code $schema}.
 * The corpus puts each kind of mistake at each place in a schema, and matches it against requests of every JSON type.
 */
public class JsonSchemaDefinitionCheckerDifferentialTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();

    private static final Map<String, String> DEFECTS = new LinkedHashMap<>();
    private static final Map<String, UnaryOperator<String>> POSITIONS = new LinkedHashMap<>();
    private static final String[] REQUESTS = {
        "null", "true", "false", "0", "1", "-1", "1.5", "\"\"", "\"a\"", "\"abc\"", "\"([a-z\"", "[]", "[1]", "[\"a\"]", "[{}]",
        "{}", "{\"id\":1}", "{\"id\":\"a\"}", "{\"id\":null}", "{\"id\":[]}", "{\"id\":{}}", "{\"a\":1}", "{\"a\":\"x\"}", "{\"b\":1}"
    };

    static {
        DEFECTS.put("unknown type", "{\"type\":\"integr\"}");
        DEFECTS.put("unknown types", "{\"type\":[\"integr\",\"strng\"]}");
        DEFECTS.put("one unknown type", "{\"type\":[\"string\",\"integr\"]}");
        DEFECTS.put("bad pattern", "{\"pattern\":\"([a-z\"}");
        DEFECTS.put("dangling ref", "{\"$ref\":\"#/definitions/missing\"}");
        DEFECTS.put("remote ref", "{\"$ref\":\"http://192.0.2.1/x.json\"}");
        DEFECTS.put("relative ref", "{\"$ref\":\"other.json\"}");
        DEFECTS.put("ref loop", "{\"$ref\":\"#/definitions/loop\"}");
        DEFECTS.put("string minLength", "{\"minLength\":\"3\"}");
        DEFECTS.put("string required", "{\"required\":\"id\"}");
        DEFECTS.put("boolean required", "{\"required\":true}");
        DEFECTS.put("boolean exclusiveMinimum", "{\"minimum\":1,\"exclusiveMinimum\":true}");
        DEFECTS.put("string minimum", "{\"minimum\":\"1\"}");
        DEFECTS.put("empty enum", "{\"enum\":[]}");
        DEFECTS.put("unknown keyword", "{\"requird\":[\"id\"]}");
        DEFECTS.put("missing classpath ref", "{\"$ref\":\"resource:/does/not/exist.json\"}");
        DEFECTS.put("ref deeper than the schema", "{\"$ref\":\"#/definitions/" + "a/".repeat(1_001) + "a\"}");

        POSITIONS.put("root", f -> f);
        POSITIONS.put("root with a type", f -> merge("{\"type\":\"string\"}", f));
        POSITIONS.put("root of 2019-09 with a type", f -> merge("{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\",\"type\":\"string\"}", f));
        POSITIONS.put("property", f -> "{\"type\":\"object\",\"properties\":{\"id\":" + f + "}}");
        POSITIONS.put("required property", f -> "{\"type\":\"object\",\"properties\":{\"id\":" + f + "},\"required\":[\"id\"]}");
        POSITIONS.put("items", f -> "{\"items\":" + f + "}");
        POSITIONS.put("only allOf", f -> "{\"allOf\":[" + f + "]}");
        POSITIONS.put("second allOf", f -> "{\"allOf\":[{\"type\":\"object\"}," + f + "]}");
        POSITIONS.put("first anyOf", f -> "{\"anyOf\":[" + f + ",{\"type\":\"string\"}]}");
        POSITIONS.put("second anyOf", f -> "{\"anyOf\":[{\"type\":\"object\"}," + f + "]}");
        POSITIONS.put("second oneOf", f -> "{\"oneOf\":[{\"type\":\"string\"}," + f + "]}");
        POSITIONS.put("not", f -> "{\"not\":" + f + "}");
        POSITIONS.put("if", f -> "{\"if\":" + f + ",\"then\":{\"type\":\"string\"}}");
        POSITIONS.put("then", f -> "{\"if\":{\"type\":\"string\"},\"then\":" + f + "}");
        POSITIONS.put("beside a draft-07 ref", f -> merge("{\"definitions\":{\"s\":{\"type\":\"string\"}},\"$ref\":\"#/definitions/s\"}", f));
        POSITIONS.put("unused definition", f -> "{\"definitions\":{\"d\":" + f + "}}");
        POSITIONS.put("definition the root refers to", f -> "{\"definitions\":{\"d\":" + f + "},\"$ref\":\"#/definitions/d\"}");
        POSITIONS.put("definition a property refers to", f -> "{\"definitions\":{\"d\":" + f + "},\"properties\":{\"id\":{\"$ref\":\"#/definitions/d\"}}}");
        POSITIONS.put("additionalProperties", f -> "{\"additionalProperties\":" + f + "}");
        POSITIONS.put("patternProperties", f -> "{\"patternProperties\":{\"^a\":" + f + "}}");
    }

    private enum Outcome { NOT_COMPILED, MATCHED, NOT_MATCHED, UNDECIDED }

    @Test
    public void shouldOnlyRefuseSchemasThatCouldNotWorkAndRefuseEverySchemaThatDidNotCompile() throws Exception {
        List<String> refusedButWorked = new ArrayList<>();
        List<String> notCompiledButSaved = new ArrayList<>();
        int refused = 0;
        int warned = 0;
        for (Map.Entry<String, String> defect : DEFECTS.entrySet()) {
            for (Map.Entry<String, UnaryOperator<String>> position : POSITIONS.entrySet()) {
                String schema = withLoopDefinition(position.getValue().apply(defect.getValue()));
                String name = defect.getKey() + " at " + position.getKey() + ": " + schema;
                JsonSchemaDefinitionChecker.Result result = JsonSchemaDefinitionChecker.check(schema, false);
                Map<String, Outcome> outcomes = matchedBeforeTheCheck(schema);
                boolean matchedSome = outcomes.containsValue(Outcome.MATCHED);
                boolean compiled = !outcomes.containsValue(Outcome.NOT_COMPILED);
                if (!result.getProblems().isEmpty()) {
                    refused++;
                    if (matchedSome) {
                        refusedButWorked.add(name + " refused with " + result.getProblems() + " but matched " + outcomes);
                    }
                } else if (!result.getWarnings().isEmpty()) {
                    warned++;
                }
                if (!compiled && result.getProblems().isEmpty()) {
                    notCompiledButSaved.add(name);
                }
            }
        }

        assertThat(String.join("\n", refusedButWorked), refusedButWorked, empty());
        assertThat(String.join("\n", notCompiledButSaved), notCompiledButSaved, empty());
        // the corpus exercises both sides of the split
        assertThat(refused, greaterThan(50));
        assertThat(warned, greaterThan(50));
    }

    @Test
    public void shouldSaveWithAWarningASchemaThatMatchedSomeRequests() throws Exception {
        String[] workedForSome = {
            "{\"type\":\"object\",\"properties\":{\"id\":{\"$ref\":\"#/definitions/missing\"}}}",
            "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integr\"}}}",
            "{\"minLength\":\"3\"}",
            "{\"required\":true}"
        };
        for (String schema : workedForSome) {
            assertThat(schema, matchedBeforeTheCheck(schema).containsValue(Outcome.MATCHED), is(true));
            assertThat(schema, JsonSchemaDefinitionChecker.check(schema, false).getProblems(), empty());
        }
    }

    private static Map<String, Outcome> matchedBeforeTheCheck(String schema) throws Exception {
        Map<String, Outcome> outcomes = new LinkedHashMap<>();
        JsonNode schemaNode = OBJECT_MAPPER.readTree(schema);
        Schema compiled;
        try {
            String dialect = schemaNode.has("$schema") ? schemaNode.get("$schema").asText() : "";
            compiled = JsonSchemaValidator.createSchemaRegistry(JsonSchemaValidator.registryVersion(dialect), false).getSchema(schemaNode.toString(), InputFormat.JSON);
        } catch (RuntimeException notCompiled) {
            outcomes.put("*", Outcome.NOT_COMPILED);
            return outcomes;
        }
        for (String request : REQUESTS) {
            try {
                List<Error> errors = compiled.validate(JsonSchemaValidator.executionContext(compiled), request, InputFormat.JSON);
                outcomes.put(request, errors.isEmpty() ? Outcome.MATCHED : Outcome.NOT_MATCHED);
            } catch (RuntimeException | StackOverflowError undecided) {
                outcomes.put(request, Outcome.UNDECIDED);
            }
        }
        return outcomes;
    }

    private static String merge(String into, String fragment) {
        try {
            ObjectNode merged = (ObjectNode) OBJECT_MAPPER.readTree(into);
            merged.setAll((ObjectNode) OBJECT_MAPPER.readTree(fragment));
            return merged.toString();
        } catch (Exception invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    // the definition the ref-loop defect refers to, which refers to itself
    private static String withLoopDefinition(String schema) {
        if (!schema.contains("#/definitions/loop")) {
            return schema;
        }
        try {
            ObjectNode root = (ObjectNode) OBJECT_MAPPER.readTree(schema);
            ObjectNode definitions = root.has("definitions") ? (ObjectNode) root.get("definitions") : root.putObject("definitions");
            definitions.putObject("loop").put("$ref", "#/definitions/loop");
            return root.toString();
        } catch (Exception invalid) {
            throw new IllegalStateException(invalid);
        }
    }
}
