package org.mockserver.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.Assert.assertThrows;
import static org.mockserver.llm.StructuredOutputTemplateTest.anyContains;
import static org.mockserver.llm.StructuredOutputTemplateTest.resourcesReadDuring;

/**
 * outputSchema must be self-contained: whatever it contains, building a template reads no
 * resource the schema names. Each schema below names {@code body.json}, a real classpath resource.
 */
public class StructuredOutputTemplateSelfContainedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String D4 = "\"$schema\":\"http://json-schema.org/draft-04/schema#\",";
    private static final String D7 = "\"$schema\":\"http://json-schema.org/draft-07/schema#\",";
    private static final String D2020 = "\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",";
    private static final String CP = "classpath:org/mockserver/model/schema/body.json";
    private static final String ANS = "\"answer\":{\"type\":\"string\"}";
    private static final String T = "{\"allOf\":[{\"$ref\":\"#/definitions/t\"}]}";
    private static final String TID = "{\"id\":\"" + CP + "\",\"allOf\":[{\"$ref\":\"#/definitions/t\"}]}";
    private static final String DEFS_T = "\"definitions\":{\"t\":{\"type\":\"string\"}},";
    // valid schemas: a fragment id is allowed, and "a+b" is the same key to every pointer decoder
    private static final Set<String> ACCEPTED_WITHOUT_READING = new HashSet<>(Arrays.asList("fragment id resource root", "plus reversed"));

    private static Map<String, String> schemasNamingAResource() {
        Map<String, String> schemas = new LinkedHashMap<>();
        // a $ref to instance data or to a properties-style map
        schemas.put("default", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"id\":\"" + CP + "\",\"type\":\"string\"}},\"other\":{\"$ref\":\"#/properties/answer/default\"}}}");
        schemas.put("enum", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"enum\":[{\"id\":\"" + CP + "\"}]},\"other\":{\"$ref\":\"#/properties/answer/enum/0\"}}}");
        schemas.put("examples", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"examples\":[{\"id\":\"" + CP + "\"}]},\"other\":{\"$ref\":\"#/properties/answer/examples/0\"}}}");
        schemas.put("const", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"},\"k\":{\"const\":{\"id\":\"" + CP + "\"}},\"other\":{\"$ref\":\"#/properties/k/const\"}}}");
        schemas.put("example", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"example\":{\"id\":\"" + CP + "\"}},\"other\":{\"$ref\":\"#/properties/answer/example\"}}}");
        schemas.put("defs map", "{\"type\":\"object\",\"$defs\":{\"$id\":\"" + CP + "\",\"$schema\":\"" + CP + "\"},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/$defs\"}}}");
        schemas.put("dependentSchemas map", "{" + D2020 + "\"type\":\"object\",\"dependentSchemas\":{\"$id\":\"" + CP + "\"},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/dependentSchemas\"}}}");
        schemas.put("patternProperties map", "{" + D2020 + "\"type\":\"object\",\"patternProperties\":{\"$id\":\"" + CP + "\"},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/patternProperties\"}}}");
        schemas.put("ref to ref", "{" + D4 + "\"type\":\"object\",\"definitions\":{\"hop\":{\"$ref\":\"#/properties/answer/default\"}},\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"id\":\"" + CP + "\"}},\"other\":{\"$ref\":\"#/definitions/hop\"}}}");
        // an id on an ancestor of a clean $ref target
        schemas.put("ancestor default", "{" + D4 + "\"type\":\"object\",\"definitions\":{\"t\":{\"type\":\"string\"}},\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"id\":\"" + CP + "\",\"x\":{\"$ref\":\"#/definitions/t\"}}},\"other\":{\"$ref\":\"#/properties/answer/default/x\"}}}");
        schemas.put("ancestor default relative", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"id\":\"org/mockserver/model/schema/body.json\",\"x\":" + T + "}},\"other\":{\"$ref\":\"#/properties/answer/default/x\"}}}");
        schemas.put("ancestor enum", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"enum\":[{\"id\":\"" + CP + "\",\"x\":" + T + "}]},\"other\":{\"$ref\":\"#/properties/answer/enum/0/x\"}}}");
        schemas.put("ancestor examples", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/examples/0/x\"}},\"examples\":[{\"id\":\"" + CP + "\",\"x\":" + T + "}]}");
        schemas.put("ancestor defs key 2020-12", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"$id\":\"" + CP + "\",\"s\":{\"$ref\":\"#/$defs/t\"},\"t\":{\"type\":\"string\"}},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/$defs/s\"}}}");
        schemas.put("ancestor definitions key draft-07", "{" + D7 + "\"type\":\"object\",\"definitions\":{\"$id\":\"" + CP + "\",\"s\":{\"$ref\":\"#/definitions/t\"},\"t\":{\"type\":\"string\"}},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/definitions/s\"}}}");
        schemas.put("ancestor definitions key draft-04", "{" + D4 + "\"type\":\"object\",\"definitions\":{\"id\":\"" + CP + "\",\"s\":{\"$ref\":\"#/definitions/t\"},\"t\":{\"type\":\"string\"}},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/definitions/s\"}}}");
        schemas.put("ancestor properties key", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"t\":{\"type\":\"string\"}},\"properties\":{\"$id\":\"" + CP + "\"," + ANS + ",\"x\":{\"$ref\":\"#/$defs/t\"},\"other\":{\"$ref\":\"#/properties/x\"}}}");
        schemas.put("fragment id resource root", "{" + D4 + DEFS_T + "\"type\":\"object\",\"default\":{\"x\":" + T + "},\"properties\":{" + ANS + ",\"r\":{\"id\":\"#r\",\"default\":{\"x\":" + TID + "},\"properties\":{\"q\":{\"$ref\":\"#/default/x\"}}}}}");
        // pointers that resolve to different nodes under different decoding rules
        schemas.put("escaped tilde", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a/b\":{\"id\":\"" + CP + "\"}}},\"other\":{\"$ref\":\"#/properties/answer/default/a~1b\"}}}");
        schemas.put("percent space", "{" + D4 + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a b\":{\"id\":\"" + CP + "\"}}},\"other\":{\"$ref\":\"#/properties/answer/default/a%20b\"}}}");
        schemas.put("percent tilde", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a/b\":" + T + ",\"a~1b\":" + TID + "}},\"other\":{\"$ref\":\"#/properties/answer/default/a%7E1b\"}}}");
        schemas.put("percent slash", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a\":{\"b\":" + T + "},\"a/b\":" + TID + "}},\"other\":{\"$ref\":\"#/properties/answer/default/a%2Fb\"}}}");
        schemas.put("plus", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a b\":" + T + ",\"a+b\":" + TID + "}},\"other\":{\"$ref\":\"#/properties/answer/default/a+b\"}}}");
        schemas.put("plus reversed", "{" + D4 + DEFS_T + "\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"default\":{\"a+b\":" + T + ",\"a b\":" + TID + "}},\"other\":{\"$ref\":\"#/properties/answer/default/a+b\"}}}");
        // a nested $schema switching dialect
        schemas.put("nested draft-04 under 2020-12", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"t\":{\"type\":\"string\"}},\"properties\":{" + ANS + ",\"other\":{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"id\":\"" + CP + "\",\"allOf\":[{\"$ref\":\"#/$defs/t\"}]}}}");
        schemas.put("nested draft-04 without root $schema", "{\"type\":\"object\"," + DEFS_T + "\"properties\":{" + ANS + ",\"other\":{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"id\":\"" + CP + "\",\"allOf\":[{\"$ref\":\"#/definitions/t\"}]}}}");
        schemas.put("nested draft-04 through $ref", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"t\":{\"type\":\"string\"},\"d4\":{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"id\":\"" + CP + "\",\"allOf\":[{\"$ref\":\"#/$defs/t\"}]}},\"properties\":{" + ANS + ",\"other\":{\"$ref\":\"#/$defs/d4\"}}}");
        // other unsupported forms
        schemas.put("nested $id", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"a\":{\"$id\":\"" + CP + "\",\"type\":\"string\"}},\"properties\":{" + ANS + "}}");
        schemas.put("draft-03", "{\"$schema\":\"http://json-schema.org/draft-03/schema#\",\"type\":\"object\",\"properties\":{" + ANS + ",\"x\":{\"id\":\"" + CP + "\"}}}");
        return schemas;
    }

    private static Map<String, String> selfContainedSchemas() {
        Map<String, String> schemas = new LinkedHashMap<>();
        schemas.put("$defs", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"s\":{\"type\":\"string\",\"maxLength\":300}},\"properties\":{\"answer\":{\"$ref\":\"#/$defs/s\"}},\"required\":[\"answer\"]}");
        schemas.put("definitions chain", "{" + D7 + "\"type\":\"object\",\"definitions\":{\"s\":{\"$ref\":\"#/definitions/t\"},\"t\":{\"type\":\"string\"}},\"properties\":{\"answer\":{\"$ref\":\"#/definitions/s\"}},\"required\":[\"answer\"]}");
        schemas.put("draft-04 id property", "{" + D4 + "\"type\":\"object\",\"definitions\":{\"s\":{\"type\":\"string\"}},\"properties\":{\"id\":{\"type\":\"integer\"},\"answer\":{\"$ref\":\"#/definitions/s\"}},\"required\":[\"id\",\"answer\"]}");
        schemas.put("escaped pointer", "{" + D2020 + "\"type\":\"object\",\"$defs\":{\"a/b\":{\"type\":\"string\"}},\"properties\":{\"answer\":{\"$ref\":\"#/$defs/a~1b\"}},\"required\":[\"answer\"]}");
        return schemas;
    }

    @Test
    public void shouldRejectEverySchemaNamingAResourceWithoutReadingIt() throws Exception {
        for (Map.Entry<String, String> entry : schemasNamingAResource().entrySet()) {
            StructuredOutputTemplate.clearCache();
            String schema = entry.getValue();
            List<String> read = resourcesReadDuring(() -> StructuredOutputTemplate.forSchema(schema, null));

            assertThat(entry.getKey(), anyContains(read, "body.json"), is(false));
            if (!ACCEPTED_WITHOUT_READING.contains(entry.getKey())) {
                assertThrows(entry.getKey(), IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null));
            }
        }
    }

    @Test
    public void shouldAcceptSelfContainedSchemasWithoutReadingAnything() throws Exception {
        for (Map.Entry<String, String> entry : selfContainedSchemas().entrySet()) {
            StructuredOutputTemplate.clearCache();
            String schema = entry.getValue();
            StructuredOutputTemplate[] built = new StructuredOutputTemplate[1];
            List<String> read = resourcesReadDuring(() -> built[0] = StructuredOutputTemplate.forSchema(schema, null));

            assertThat(entry.getKey(), anyContains(read, "body.json"), is(false));
            assertThat(entry.getKey(), built[0], notNullValue());
            assertThat(entry.getKey(), built[0].paddedField(), is("/answer"));
        }
    }

    @Test
    public void shouldRejectANestedSchemaKeywordAndPercentEncodedPointers() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(
                schemasNamingAResource().get("nested draft-04 without root $schema"), null)).getMessage(),
            containsString("$schema is only supported at the root of outputSchema"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(
                schemasNamingAResource().get("percent slash"), null)).getMessage(),
            containsString("is percent-encoded"));
    }

    @Test
    public void shouldNotLoadAnyResourceFromTheValidatorEvenWithoutTheEarlyCheck() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"" + CP + "\"}}}";
        String document = "{\"answer\":\"text\"}";

        String[] error = new String[1];
        List<String> read = resourcesReadDuring(() -> error[0] = StructuredOutputTemplate.validationErrors(
            StructuredOutputTemplate.compileValidator(MAPPER.readTree(schema)), document));

        assertThat(anyContains(read, "body.json"), is(false));
        assertThat(error[0], containsString("is not allowed to be loaded"));

        // a registry without that loader does read it, so the recorder would see a lookup
        List<String> readByDefault = resourcesReadDuring(() -> SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7)
            .getSchema(schema, InputFormat.JSON).validate(document, InputFormat.JSON));
        assertThat(anyContains(readByDefault, "body.json"), is(true));
    }

    @Test
    public void shouldAcceptEveryBundledMetaSchemaThroughTheValidator() throws Exception {
        for (String metaSchema : new String[]{"http://json-schema.org/draft-04/schema#", "http://json-schema.org/draft-06/schema#",
            "http://json-schema.org/draft-07/schema#", "https://json-schema.org/draft/2019-09/schema", "https://json-schema.org/draft/2020-12/schema"}) {
            JsonNode schema = MAPPER.readTree("{\"$schema\":\"" + metaSchema + "\",\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"" + metaSchema + "\"}}}");
            Schema validator = StructuredOutputTemplate.compileValidator(schema);

            assertThat(metaSchema, StructuredOutputTemplate.validationErrors(validator, "{\"answer\":{\"type\":\"string\"}}"), is((String) null));
        }
    }

    @Test
    public void shouldCountInstanceDataReachedThroughRefsAgainstTheNodeLimit() {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 2_500; i++) {
            values.append(i == 0 ? "" : ",").append(i);
        }
        StringBuilder properties = new StringBuilder(ANS);
        for (int i = 0; i < 5; i++) {
            properties.append(",\"p").append(i).append("\":{\"$ref\":\"#/$defs/big\"}");
        }
        String schema = "{\"type\":\"object\",\"$defs\":{\"big\":{\"type\":\"array\",\"default\":[" + values + "]}},"
            + "\"properties\":{" + properties + "}}";

        assertThat(assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null)).getMessage(),
            containsString("larger than 10000 nodes"));
    }
}
