package org.mockserver.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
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

    /** The error compiling and validating {@code document} against {@code schema} with the early check bypassed. */
    private static String bypassingTheEarlyCheck(String schema, String document) throws Exception {
        try {
            return StructuredOutputTemplate.validationErrors(StructuredOutputTemplate.compileValidator(MAPPER.readTree(schema)), document);
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }

    @Test
    public void shouldNotLoadAnyResourceFromTheValidatorEvenWithoutTheEarlyCheck() throws Exception {
        String document = "{\"answer\":\"text\"}";
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(300);
            String http = "http://127.0.0.1:" + listener.getLocalPort();
            Map<String, String> schemas = new LinkedHashMap<>();
            schemas.put("classpath", "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"" + CP + "\"}}}");
            schemas.put("file", "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"file:///etc/hosts\"}}}");
            schemas.put("http", "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"" + http + "/answer.json\"}}}");
            schemas.put("resource", "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"resource:/org/mockserver/model/schema/body.json\"}}}");
            schemas.put("$id-relative", "{\"$id\":\"" + http + "/root.json\",\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"answer.json\"}}}");

            for (Map.Entry<String, String> entry : schemas.entrySet()) {
                String[] error = new String[1];
                List<String> read = resourcesReadDuring(() -> error[0] = bypassingTheEarlyCheck(entry.getValue(), document));

                assertThat(entry.getKey(), anyContains(read, "body.json") || anyContains(read, "hosts"), is(false));
                assertThat(entry.getKey(), error[0], containsString("is not allowed to be loaded"));
            }
            try {
                listener.accept().close();
                fail("validation must not open a connection");
            } catch (SocketTimeoutException expected) {
                // nothing connected
            }
        }

        // a registry without that loader does read it, so the recorder would see a lookup
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"" + CP + "\"}}}";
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

    private static String nestedArrays(int depth) {
        String schema = "{\"type\":\"integer\"}";
        for (int i = 0; i < depth; i++) {
            schema = "{\"type\":\"array\",\"minItems\":5,\"items\":" + schema + "}";
        }
        return "{\"type\":\"object\",\"properties\":{" + ANS + ",\"n\":" + schema + "},\"required\":[\"answer\"]}";
    }

    @Test(timeout = 20_000)
    public void shouldRejectSchemasWhoseGeneratedDocumentWouldBeTooLarge() {
        String freeForm = "{\"type\":\"integer\"}";
        for (int i = 0; i < 6; i++) {
            freeForm = "{\"type\":\"object\",\"minProperties\":10,\"additionalProperties\":" + freeForm + "}";
        }
        StringBuilder longStrings = new StringBuilder(ANS);
        for (int i = 0; i < 2; i++) {
            longStrings.append(",\"s").append(i).append("\":{\"type\":\"string\",\"minLength\":400000}");
        }
        String[] schemas = {
            nestedArrays(10),
            nestedArrays(9),
            "{\"type\":\"object\",\"properties\":{" + ANS + ",\"code\":{\"type\":\"string\",\"pattern\":\"^a{5000000}$\"}},\"required\":[\"answer\"]}",
            "{\"type\":\"object\",\"properties\":{" + ANS + ",\"code\":{\"type\":\"string\",\"pattern\":\"^((a{100}){100}){100}$\"}},\"required\":[\"answer\"]}",
            "{\"type\":\"object\",\"properties\":{" + ANS + ",\"n\":" + freeForm + "},\"required\":[\"answer\"]}",
            "{\"type\":\"object\",\"properties\":{" + longStrings + "}}"
        };
        for (String schema : schemas) {
            StructuredOutputTemplate.clearCache();
            assertThat(schema.substring(0, Math.min(120, schema.length())),
                assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null)).getMessage(),
                containsString("a document generated from it could be larger than 10000 nodes or 600000 characters"));
        }
    }

    @Test
    public void shouldAcceptModeratelyNestedArraysAndPatterns() {
        assertThat(StructuredOutputTemplate.forSchema(nestedArrays(4), null).paddedField(), is("/answer"));
        String patterned = "{\"type\":\"object\",\"properties\":{" + ANS + ",\"code\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{3}-[0-9]{4}(-[a-z]{2,8})?$\"}},\"required\":[\"answer\",\"code\"]}";
        assertThat(StructuredOutputTemplate.forSchema(patterned, null).paddedField(), is("/answer"));
    }

    private static final String TOO_LARGE = "a document generated from it could be larger than 10000 nodes or 600000 characters";

    private static String rejection(String schema) {
        StructuredOutputTemplate.clearCache();
        return assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null)).getMessage();
    }

    private static String withField(String field) {
        return "{\"type\":\"object\",\"properties\":{" + ANS + ",\"x\":" + field + "},\"required\":[\"answer\"]}";
    }

    private static String arrays(int depth, String leaf) {
        String schema = leaf;
        for (int i = 0; i < depth; i++) {
            schema = "{\"type\":\"array\",\"minItems\":5,\"items\":" + schema + "}";
        }
        return schema;
    }

    private static String repeat(String text, int times) {
        StringBuilder repeated = new StringBuilder();
        for (int i = 0; i < times; i++) {
            repeated.append(text);
        }
        return repeated.toString();
    }

    @Test(timeout = 10_000)
    public void shouldNotLetANegativeLengthOffsetTheEstimate() {
        String schema = "{\"type\":\"object\",\"properties\":{" + ANS + ",\"poison\":{\"type\":\"string\",\"minLength\":-10000000000},"
            + "\"n\":" + arrays(2, "{\"type\":\"string\",\"minLength\":590000}") + "},\"required\":[\"answer\"]}";

        assertThat(rejection(schema), containsString(TOO_LARGE));
    }

    @Test(timeout = 10_000)
    public void shouldRejectAQuantifierThatIsNotANonNegativeInteger() {
        for (String quantifier : new String[]{"{NaN}", "{-10000000000}", "{1e9}", "{,5}", "{"}) {
            // the validator's regex compiler may refuse it first; either way it is rejected
            assertThat(quantifier, rejection(withField("{\"type\":\"string\",\"pattern\":\"^a" + quantifier + "$\"}")),
                containsString("cannot use its outputSchema"));
            assertThat(quantifier, assertThrows(IllegalArgumentException.class,
                () -> StructuredOutputTemplate.estimatePatternLength("^a" + quantifier + "$")).getMessage(), containsString("quantifier"));
        }
    }

    @Test(timeout = 10_000)
    public void shouldCountMaxLengthTowardsTheEstimate() {
        assertThat(rejection(withField("{\"type\":\"string\",\"maxLength\":2000000}")), containsString(TOO_LARGE));
        assertThat(rejection(withField(arrays(2, "{\"type\":\"string\",\"maxLength\":100000}"))), containsString(TOO_LARGE));
    }

    @Test(timeout = 10_000)
    public void shouldRejectBackreferencesAndQuoting() {
        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"^(a{50000})\\\\1\\\\1$\"}")), containsString("uses a backreference"));
        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"^(?<g>a{50000})\\\\k<g>$\"}")), containsString("uses a backreference"));
        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"^\\\\Q{NaN}\\\\E$\",\"default\":\"{NaN}\"}")), containsString("uses \\Q quoting"));
    }

    @Test(timeout = 10_000)
    public void shouldCountPropertyNamesTowardsTheEstimate() {
        String key = repeat("k", 49_000);
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            properties.append(i == 0 ? "" : ",").append("\"").append(key).append(i).append("\":{\"type\":\"integer\"}");
        }
        assertThat(rejection(withField(arrays(1, "{\"type\":\"object\",\"properties\":{" + properties + "}}"))), containsString(TOO_LARGE));
    }

    @Test(timeout = 10_000)
    public void shouldRejectATemplateThatIsTooLargeOnlyOnceEscaped() {
        // 120,000 generated U+0001 characters pass the estimate, but each serialises as a six-character escape
        String schema = "{\"type\":\"object\",\"properties\":{" + ANS + ",\"x\":{\"type\":\"string\",\"pattern\":\"^[\\u0001]{120000}$\"}},"
            + "\"required\":[\"answer\",\"x\"]}";

        String rejection = rejection(schema);
        assertThat(rejection, containsString(TOO_LARGE));
        assertThat(rejection.contains("no schema-valid document"), is(false));
    }

    @Test(timeout = 10_000)
    public void shouldEstimateUnboundedRepeatsAsTheGeneratorDoes() {
        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"^(((a{15})*)*)*$\"}")), containsString(TOO_LARGE));
    }

    @Test(timeout = 1_000)
    public void shouldScanLongPatternsInLinearTime() {
        assertThat(assertThrows(IllegalArgumentException.class,
            () -> StructuredOutputTemplate.estimatePatternLength("^\\Q" + repeat("{", 400_000) + "\\E$")).getMessage(), containsString("uses \\Q quoting"));
        assertThat(assertThrows(IllegalArgumentException.class,
            () -> StructuredOutputTemplate.estimatePatternLength("^a" + repeat("{", 400_000) + "$")).getMessage(), containsString("quantifier"));
        assertThat(StructuredOutputTemplate.estimatePatternLength("^" + repeat("a{2}", 200_000) + "$"), is(400_000.0));
        assertThat(StructuredOutputTemplate.estimatePatternLength("^" + repeat("(b", 50_000) + repeat(")", 50_000) + "$"), is(50_000.0));
    }

    @Test(timeout = 20_000)
    public void shouldRejectASkeletonTheEstimateMissesAfterSynthesis() {
        StringBuilder example = new StringBuilder();
        for (int i = 0; i < 3_000; i++) {
            example.append(i == 0 ? "" : ",").append(1);
        }
        String schema = withField("{\"type\":\"array\",\"minItems\":5,\"items\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"},"
            + "\"example\":[" + example + "]}}");

        assertThat(rejection(schema), containsString(TOO_LARGE));
    }

    private static String discriminatorMappingToTheRoot(int depth, String branch, String required) {
        String mapped = "{\"type\":\"object\",\"oneOf\":[" + branch + "],\"discriminator\":{\"propertyName\":\"k\",\"mapping\":{\"a\":\"#/GeneratedResponse\"}}}";
        return "{\"type\":\"object\",\"properties\":{" + ANS + ",\"big\":{\"type\":\"string\",\"minLength\":100000},"
            + "\"n\":" + arrays(depth, mapped) + "},\"required\":[" + required + "]}";
    }

    @Test(timeout = 10_000)
    public void shouldNotExpandTheRootWhereADiscriminatorMapsToIt() throws Exception {
        // with n required and a branch the synthesizer fills, dropping oneOf on retry cannot give a valid document
        String[][] cases = {
            {"{\"type\":\"object\"}", "\"answer\""},
            {"{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"integer\"}},\"required\":[\"v\"]}", "\"answer\",\"n\""}
        };
        for (String[] each : cases) {
            for (int depth = 2; depth <= 4; depth++) {
                String schema = discriminatorMappingToTheRoot(depth, each[0], each[1]);
                StructuredOutputTemplate.clearCache();
                String document = StructuredOutputTemplate.forSchema(schema, null).render(50, new Random(1));

                assertThat("depth " + depth, document.length() < 200_000, is(true));
                assertThat("depth " + depth, StructuredOutputTemplate.validationErrors(
                    StructuredOutputTemplate.compileValidator(MAPPER.readTree(schema)), document), is((String) null));
            }
        }
    }

    @Test(timeout = 10_000)
    public void shouldRejectAPatternThatTakesTooLongToCheck() {
        long started = System.nanoTime();

        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"^([a-z]{1,100}){200}$\"}")),
            containsString("its patterns take too long to check"));
        assertThat(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(StructuredOutputTemplate.BUILD_MILLIS + 2_000), is(true));
    }

    @Test(timeout = 10_000)
    public void shouldRememberAPatternThatTakesTooLongToCheck() {
        String schema = withField("{\"type\":\"string\",\"pattern\":\"^([a-z]{1,100}){200}$\"}");
        String first = rejection(schema);

        assertThat(StructuredOutputTemplate.isCached(schema), is(true));
        String second = assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null)).getMessage();

        assertThat(second, is(first));
    }

    @Test(timeout = 10_000)
    public void shouldQuoteALongPatternWithoutSplittingAnEmojiAtTheCut() {
        String pattern = "^(" + repeat("a", 37) + "\uD83D\uDE00" + repeat("a", 10) + ")\\\\1$";

        assertThat(rejection(withField("{\"type\":\"string\",\"pattern\":\"" + pattern + "\"}")),
            containsString("pattern \"^(" + repeat("a", 37) + "...\" uses a backreference"));
    }

    @Test(timeout = 10_000)
    public void shouldCapValidationErrorsWithoutSplittingAnEmojiAtTheCut() throws Exception {
        Set<Integer> lengths = new HashSet<>();
        // one more ASCII character shifts every emoji by one, so one of the two cuts falls inside an emoji
        for (String pad : new String[]{"", "p"}) {
            String schema = "{\"type\":\"string\",\"pattern\":\"^" + pad + repeat("\uD83D\uDE00", 400) + "$\"}";

            String errors = StructuredOutputTemplate.validationErrors(StructuredOutputTemplate.compileValidator(MAPPER.readTree(schema)), "\"q\"");

            assertThat(errors.endsWith("..."), is(true));
            assertThat(Character.isHighSurrogate(errors.charAt(errors.length() - 4)), is(false));
            lengths.add(errors.length());
        }
        assertThat(lengths, is(new HashSet<>(Arrays.asList(500, 499))));
    }
}
