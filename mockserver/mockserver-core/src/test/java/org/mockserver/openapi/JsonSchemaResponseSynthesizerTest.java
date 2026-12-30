package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.log.model.LogEntry;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.slf4j.event.Level;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.openapi.examples.ExampleBuilder.SAMPLE_EMAIL_PROPERTY_VALUE;

/**
 * Verifies that {@link JsonSchemaResponseSynthesizer} generates schema-valid bodies from a plain inline
 * JSON Schema by reusing the OpenAPI example-generation engine.
 */
public class JsonSchemaResponseSynthesizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JsonSchemaResponseSynthesizer synthesizer = new JsonSchemaResponseSynthesizer(new MockServerLogger(JsonSchemaResponseSynthesizerTest.class));

    @Test
    public void shouldGenerateScalarStringValue() throws Exception {
        // when
        String body = synthesizer.synthesizeResponse("{\"type\":\"string\"}");

        // then - a bare JSON string
        JsonNode node = MAPPER.readTree(body);
        assertTrue("scalar string", node.isTextual());
    }

    @Test
    public void shouldHonourTypesRequiredEnumDefaultArrayAndNestedObject() throws Exception {
        // given - a single object schema exercising the required generation features
        String schema = "{" +
            "\"type\":\"object\"," +
            "\"required\":[\"id\",\"status\",\"active\"]," +
            "\"properties\":{" +
            "\"id\":{\"type\":\"integer\"}," +
            "\"score\":{\"type\":\"number\"}," +
            "\"active\":{\"type\":\"boolean\"}," +
            "\"status\":{\"type\":\"string\",\"enum\":[\"OPEN\",\"CLOSED\"]}," +
            "\"role\":{\"type\":\"string\",\"default\":\"admin\"}," +
            "\"tags\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"minItems\":2}," +
            "\"owner\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"},\"age\":{\"type\":\"integer\"}}}" +
            "}}";

        // when
        JsonNode body = MAPPER.readTree(synthesizer.synthesizeResponse(schema));

        // then - types
        assertTrue("integer", body.get("id").isInt());
        assertTrue("number", body.get("score").isNumber());
        assertTrue("boolean", body.get("active").isBoolean());
        // enum -> first value
        assertThat(body.get("status").asText(), is("OPEN"));
        // default -> declared default
        assertThat(body.get("role").asText(), is("admin"));
        // array honours minItems and item type
        assertTrue("array", body.get("tags").isArray());
        assertThat(body.get("tags").size(), is(greaterThanOrEqualTo(2)));
        assertTrue("array item string", body.get("tags").get(0).isTextual());
        // nested object
        assertTrue("nested object", body.get("owner").isObject());
        assertTrue("nested string", body.get("owner").get("name").isTextual());
        assertTrue("nested integer", body.get("owner").get("age").isInt());
    }

    @Test
    public void shouldGenerateArrayOfObjectsAtRoot() throws Exception {
        // given - a root array schema of objects
        String schema = "{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"sku\":{\"type\":\"string\"}}}}";

        // when
        JsonNode body = MAPPER.readTree(synthesizer.synthesizeResponse(schema));

        // then - a JSON array of objects
        assertTrue("root array", body.isArray());
        assertTrue("array element object", body.get(0).isObject());
        assertTrue("sku string", body.get(0).get("sku").isTextual());
    }

    @Test
    public void shouldGenerateAMemberOfEachEnumDeclaredWithoutAType() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"nullFirst\":{\"enum\":[null,\"z\"]},"
            + "\"onlyNull\":{\"enum\":[null]},"
            + "\"integer\":{\"enum\":[7,8]},"
            + "\"bool\":{\"enum\":[false]},"
            + "\"object\":{\"enum\":[{\"k\":1}]}"
            + "}}";

        JsonNode body = MAPPER.readTree(synthesizer.synthesizeResponse(schema));

        assertThat(body.toString(), is("{\"nullFirst\":\"z\",\"integer\":7,\"bool\":false,\"object\":{\"k\":1}}"));
    }

    @Test
    public void shouldGenerateAMemberOfEachTypedEnum() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"flag\":{\"type\":\"boolean\",\"enum\":[false]},"
            + "\"pair\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"},\"enum\":[[1,2]]},"
            + "\"shape\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"enum\":[{\"a\":\"x\",\"b\":2}]},"
            + "\"token\":{\"type\":\"string\",\"format\":\"byte\",\"enum\":[\"aGVsbG8=\"]},"
            + "\"at\":{\"type\":\"string\",\"format\":\"date-time\",\"enum\":[\"2020-01-01T00:00:00Z\"]},"
            + "\"big\":{\"type\":\"integer\",\"enum\":[3000000000]},"
            + "\"onlyNull\":{\"type\":\"string\",\"enum\":[null]}"
            + "}}";

        assertThat(MAPPER.readTree(synthesizer.synthesizeResponse(schema)).toString(),
            is("{\"flag\":false,\"pair\":[1,2],\"shape\":{\"a\":\"x\",\"b\":2},\"token\":\"aGVsbG8=\",\"at\":\"2020-01-01T00:00:00Z\",\"big\":3000000000}"));
        assertThat(MAPPER.readTree(synthesizer.synthesizeResponse(schema, SEEDED)).toString(),
            is("{\"flag\":false,\"pair\":[1,2],\"shape\":{\"a\":\"x\",\"b\":2},\"token\":\"aGVsbG8=\",\"at\":\"2020-01-01T00:00:00Z\",\"big\":3000000000}"));
    }

    @Test
    public void shouldKeepNestedNullOfEnumMember() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"typed\":{\"type\":\"object\",\"enum\":[{\"a\":null}]},"
            + "\"untyped\":{\"enum\":[{\"a\":null,\"b\":[null]}]}"
            + "}}";

        assertThat(MAPPER.readTree(synthesizer.synthesizeResponse(schema)).toString(), is("{\"typed\":{\"a\":null},\"untyped\":{\"a\":null,\"b\":[null]}}"));
    }

    @Test
    public void shouldGenerateTheConstValueOfEachSchema() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"untyped\":{\"const\":\"x\"},"
            + "\"typed\":{\"type\":\"string\",\"const\":\"y\"},"
            + "\"empty\":{\"const\":null},"
            + "\"shape\":{\"const\":{\"k\":[1,null]}},"
            + "\"big\":{\"type\":\"integer\",\"const\":30000000000},"
            + "\"merged\":{\"allOf\":[{\"type\":\"string\"}],\"const\":\"z\"},"
            + "\"list\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":{\"kind\":{\"type\":\"string\",\"const\":\"fixed\"}}}},"
            + "\"name\":{\"type\":\"string\"}"
            + "}}";
        String withoutConst = schema.replaceAll(",?\\\"const\\\":(\\\"[a-z]+\\\"|null|30000000000|\\{\\\"k\\\":\\[1,null]})", "");

        assertThat(MAPPER.readTree(synthesizer.synthesizeResponse(schema)).toString(),
            is("{\"untyped\":\"x\",\"typed\":\"y\",\"empty\":null,\"shape\":{\"k\":[1,null]},\"big\":30000000000,\"merged\":\"z\",\"list\":[{\"kind\":\"fixed\"}],\"name\":\"some_string_value\"}"));
        assertThat(synthesizer.synthesizeResponse("{\"const\":\"top\"}"), is("\"top\""));
        // the value drawn for a const schema is still drawn, so the realistic values after it do not move
        assertThat(MAPPER.readTree(synthesizer.synthesizeResponse(schema, SEEDED)).get("name"), is(MAPPER.readTree(synthesizer.synthesizeResponse(withoutConst, SEEDED)).get("name")));
    }

    @Test
    public void shouldKeepTheEnumOfAnAllOf() throws Exception {
        assertThat(synthesizer.synthesizeResponse("{\"allOf\":[{\"type\":\"string\"}],\"enum\":[\"ia\",\"ib\"]}"), is("\"ia\""));
    }

    @Test
    public void shouldGenerateAnEmptyObjectForAPlainObject() {
        assertValidAgainstItsSchema("{\"type\":\"object\"}", "{}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"description\":\"any object\",\"maxProperties\":0}", "{}");
    }

    @Test
    public void shouldGenerateTheSmallestObjectValidAgainstAPlainObjectsConstraints() {
        assertValidAgainstItsSchema("{\"type\":\"object\",\"minProperties\":2}", "{\"additionalProp1\":{},\"additionalProp2\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"id\",\"name\"]}", "{\"id\":{},\"name\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"id\"],\"minProperties\":2}", "{\"id\":{},\"additionalProp1\":{}}");
        // the OpenAPI wrapper drops patternProperties, so this body is kept only after it is checked against them
        assertValidAgainstItsSchema("{\"type\":\"object\",\"patternProperties\":{\"^x-\":{\"type\":\"object\"}},\"required\":[\"x-a\"]}", "{\"x-a\":{}}");
    }

    @Test
    public void shouldGenerateTheSmallestObjectForAPlainObjectThatRequiresGeneratedNames() {
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"additionalProp1\"]}", "{\"additionalProp1\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"additionalProp1\",\"additionalProp2\"]}", "{\"additionalProp1\":{},\"additionalProp2\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"additionalProp2\"],\"minProperties\":3}", "{\"additionalProp2\":{},\"additionalProp1\":{},\"additionalProp3\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"required\":[\"id\",\"additionalProp1\"],\"minProperties\":3,\"maxProperties\":3}", "{\"additionalProp1\":{},\"id\":{},\"additionalProp2\":{}}");
    }

    @Test
    public void shouldGenerateAPlainObjectThatRequiresGeneratedNamesWhenItsNamesExactlyFillTheBudget() {
        String schema = "{\"type\":\"object\",\"required\":[\"additionalProp1\",\"additionalProp2\"],\"minProperties\":3}";
        String expected = "{\"additionalProp1\":{},\"additionalProp2\":{},\"additionalProp3\":{}}";
        // three names of 15 characters, and the object with its three values
        String body = synthesizer.synthesizeResponse(schema, new GenerationOptions(null, null, Boolean.FALSE, 4, 45));
        assertThat(body, is(expected));
        assertThat(new JsonSchemaValidator(new MockServerLogger(JsonSchemaResponseSynthesizerTest.class), schema).isValid(body, false), is(""));
        assertThat(synthesizer.synthesizeResponse(schema, new GenerationOptions(null, null, Boolean.FALSE, 4, 44)), is(nullValue()));
    }

    @Test
    public void shouldGenerateNoBodyForAPlainObjectWhoseConstraintsCannotBeMet() {
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"minProperties\":2,\"maxProperties\":1}"), is(nullValue()));
    }

    @Test
    public void shouldKeepTheBodyOfAnObjectWithAdditionalPropertiesThatAlreadyMeetsItsBounds() {
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"integer\"}}"), is("{\"additionalProp1\":0,\"additionalProp2\":0,\"additionalProp3\":0}"));
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"integer\"},\"minProperties\":2}", "{\"additionalProp1\":0,\"additionalProp2\":0,\"additionalProp3\":0}");
    }

    @Test
    public void shouldGiveAnObjectWithAdditionalPropertiesItsRequiredAndMinProperties() {
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":true,\"minProperties\":1}", "{\"additionalProp1\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":true,\"required\":[\"a\"]}", "{\"a\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},\"required\":[\"id\"]}", "{\"id\":\"some_string_value\"}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},\"required\":[\"id\"],\"maxProperties\":1}", "{\"id\":\"some_string_value\"}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":{},\"minProperties\":2}", "{\"additionalProp1\":{},\"additionalProp2\":{}}");
        assertValidAgainstItsSchema("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"object\"},\"required\":[\"id\"]}", "{\"id\":{}}");
    }

    @Test
    public void shouldGiveNoBodyForAnObjectThatAllowsNoPropertyButNeedsOne() {
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"a\"]}"), is(nullValue()));
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"additionalProperties\":false,\"minProperties\":1}"), is(nullValue()));
    }

    @Test
    public void shouldGiveNoBodyForAMapWhoseValueSchemaWouldNeedItsOwnMinimalObject() {
        // a known limit: {"a": {"b": {}}} is valid, but a map value is not made a minimal object itself
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"object\",\"additionalProperties\":true,\"required\":[\"b\"]},\"required\":[\"a\"]}"), is(nullValue()));
    }

    @Test
    public void shouldGiveNoBodyForAPlainObjectWithMoreMinPropertiesThanTheGenerationBudget() {
        assertThat(synthesizer.synthesizeResponse("{\"type\":\"object\",\"minProperties\":1000000000}"), is(nullValue()));
    }

    @Test
    public void shouldGiveAPlainObjectWhoseKeywordsTheOpenAPIWrapperDropsAValidBodyOrNone() {
        String draft202012 = "\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",";
        for (String schema : List.of(
            "{\"type\":\"object\",\"patternProperties\":{\"^x-\":{\"type\":\"integer\"}},\"required\":[\"x-a\"]}",
            "{\"type\":\"object\",\"patternProperties\":{\".*\":{\"type\":\"integer\"}},\"minProperties\":1}",
            "{\"type\":\"object\",\"propertyNames\":{\"maxLength\":1},\"minProperties\":1}",
            "{\"type\":\"object\",\"propertyNames\":{\"enum\":[\"q\"]},\"required\":[\"z\"]}",
            "{\"type\":\"object\",\"dependencies\":{\"a\":[\"b\"]},\"required\":[\"a\"]}",
            "{" + draft202012 + "\"type\":\"object\",\"dependentRequired\":{\"a\":[\"b\"]},\"required\":[\"a\"]}",
            "{" + draft202012 + "\"type\":\"object\",\"unevaluatedProperties\":false,\"required\":[\"a\"]}"
        )) {
            String body = synthesizer.synthesizeResponse(schema);
            if (body != null) {
                assertThat(schema, new JsonSchemaValidator(new MockServerLogger(JsonSchemaResponseSynthesizerTest.class), schema).isValid(body, false), is(""));
            }
        }
    }

    private void assertValidAgainstItsSchema(String schema, String expectedBody) {
        String body = synthesizer.synthesizeResponse(schema);
        assertThat(schema, body, is(expectedBody));
        assertThat(schema, new JsonSchemaValidator(new MockServerLogger(JsonSchemaResponseSynthesizerTest.class), schema).isValid(body, false), is(""));
    }

    @Test
    public void shouldReturnNullForBlankSchema() {
        assertThat(synthesizer.synthesizeResponse("   "), is(nullValue()));
        assertThat(synthesizer.synthesizeResponse(null), is(nullValue()));
    }

    private static JsonSchemaResponseSynthesizer synthesizerWithRealisticValues(boolean realisticValues) {
        return new JsonSchemaResponseSynthesizer(new MockServerLogger(JsonSchemaResponseSynthesizerTest.class), configuration().generateRealisticExampleValues(realisticValues));
    }

    @Test
    public void shouldHonourRealisticValuesSetOnConfigurationInstance() throws Exception {
        // given - only the instance enables realistic values; the static store keeps its default
        String email = MAPPER.readTree(synthesizerWithRealisticValues(true).synthesizeResponse("{\"type\":\"string\",\"format\":\"email\"}")).asText();

        // then
        assertThat(email, not(SAMPLE_EMAIL_PROPERTY_VALUE));
        assertThat(email, containsString("@"));
    }

    @Test
    public void shouldHonourRealisticValuesDisabledOnConfigurationInstance() throws Exception {
        String email = MAPPER.readTree(synthesizerWithRealisticValues(false).synthesizeResponse("{\"type\":\"string\",\"format\":\"email\"}")).asText();

        assertThat(email, is(SAMPLE_EMAIL_PROPERTY_VALUE));
    }

    @Test
    public void shouldLetExplicitGenerationOptionsBeatConfigurationInstance() throws Exception {
        String email = MAPPER.readTree(synthesizerWithRealisticValues(true).synthesizeResponse("{\"type\":\"string\",\"format\":\"email\"}", new GenerationOptions(null, null, false))).asText();

        assertThat(email, is(SAMPLE_EMAIL_PROPERTY_VALUE));
    }

    @Test(timeout = 30_000)
    public void shouldKeepGenerationBudgetWhenRealisticValuesComeFromConfigurationInstance() {
        // arrays nested ten deep, five items each, would need about ten million values
        StringBuilder schema = new StringBuilder("{\"type\":\"integer\"}");
        for (int i = 0; i < 10; i++) {
            schema.insert(0, "{\"type\":\"array\",\"minItems\":5,\"items\":").append("}");
        }

        JsonSchemaResponseSynthesisException exception = assertThrows(JsonSchemaResponseSynthesisException.class,
            () -> synthesizerWithRealisticValues(true).synthesizeResponse(schema.toString()));
        assertThat(exception.getCause() instanceof GeneratedExampleTooLargeException, is(true));
    }

    @Test(expected = JsonSchemaResponseSynthesisException.class)
    public void shouldThrowSynthesisExceptionForUnparseableSchema() {
        synthesizer.synthesizeResponse("this is not valid json <<<");
    }

    // valid JSON Schema that breaks OpenAPI 3.0 rules; the unique description keeps it out of the shared parse cache
    private static String jsonSchemaOutsideOpenAPI30() {
        return "{" +
            "\"$schema\":\"http://json-schema.org/draft-07/schema#\"," +
            "\"description\":\"" + UUID.randomUUID() + "\"," +
            "\"type\":\"object\"," +
            "\"properties\":{" +
            "\"kind\":{\"const\":\"pet\"}," +
            "\"name\":{\"type\":[\"string\",\"null\"]}" +
            "}}";
    }

    private static List<LogEntry> logged(MockServerLogger logger, Level level) {
        ArgumentCaptor<LogEntry> entries = ArgumentCaptor.forClass(LogEntry.class);
        verify(logger, atLeast(0)).logEvent(entries.capture());
        return entries.getAllValues().stream().filter(entry -> entry.getLogLevel() == level).collect(Collectors.toList());
    }

    private static MockServerLogger loggerEnabledForEveryLevel() {
        MockServerLogger logger = mock(MockServerLogger.class);
        when(logger.isEnabledForInstance(any())).thenReturn(true);
        return logger;
    }

    @Test
    public void shouldNotWarnAboutAnOpenAPISpecForAnInlineJsonSchema() throws Exception {
        MockServerLogger logger = loggerEnabledForEveryLevel();

        JsonNode body = MAPPER.readTree(new JsonSchemaResponseSynthesizer(logger).synthesizeResponse(jsonSchemaOutsideOpenAPI30()));

        assertTrue("object", body.isObject());
        assertThat(logged(logger, Level.WARN), is(empty()));
        List<LogEntry> debug = logged(logger, Level.DEBUG);
        assertThat(debug, hasSize(1));
        assertThat(debug.get(0).getMessageFormat(), containsString("inline JSON Schema"));
        assertThat((String) debug.get(0).getArguments()[0], containsString("#/components/schemas/GeneratedResponse/"));
    }

    @Test
    public void shouldStillWarnWhenTheSameDocumentIsLoadedAsAnOpenAPISpec() throws Exception {
        String jsonSchema = jsonSchemaOutsideOpenAPI30();
        MockServerLogger synthesizerLogger = loggerEnabledForEveryLevel();
        MockServerLogger specLogger = loggerEnabledForEveryLevel();

        new JsonSchemaResponseSynthesizer(synthesizerLogger).synthesizeResponse(jsonSchema);
        OpenAPIParser.buildOpenAPI(JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(jsonSchema), specLogger, null);

        assertThat(logged(synthesizerLogger, Level.WARN), is(empty()));
        List<LogEntry> warnings = logged(specLogger, Level.WARN);
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).getMessageFormat(), containsString("loaded OpenAPI spec with problems"));
    }

    private static final GenerationOptions SEEDED = new GenerationOptions(42L, null, Boolean.TRUE);
    // limits well above the defaults, so only the maxChars passed to the synthesizer bounds the body
    private static final GenerationOptions SEEDED_UNBOUNDED = new GenerationOptions(42L, null, Boolean.TRUE, 10_000_000L, 10_000_000L);

    @Test
    public void shouldStopSerializingOncePastMaxChars() {
        String schema = "{\"type\":\"string\",\"minLength\":50,\"maxLength\":50}";

        assertThat(synthesizer.synthesizeResponse(schema, SEEDED, 52).length(), is(52));
        JsonSchemaResponseSynthesisException exception = assertThrows(JsonSchemaResponseSynthesisException.class,
            () -> synthesizer.synthesizeResponse(schema, SEEDED, 51));
        assertThat(exception.getCause() instanceof GeneratedExampleTooLargeException, is(true));
    }

    @Test(timeout = 30_000)
    public void shouldBoundTheSerializationOfTheDefaultOverload() {
        // 900,000 generated U+0001 characters are within the default generation budget, but escape to 5,400,000
        String schema = "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\",\"pattern\":\"^[\\u0001]{900000}$\"}},\"required\":[\"x\"]}";

        JsonSchemaResponseSynthesisException exception = assertThrows(JsonSchemaResponseSynthesisException.class,
            () -> synthesizer.synthesizeResponse(schema));
        assertThat(exception.getCause() instanceof GeneratedExampleTooLargeException, is(true));
        assertThat(exception.getCause().getMessage(), containsString("exceeds the limit of 4000000 characters"));
    }

    @Test(timeout = 10_000)
    public void shouldBoundTheSerializationOfASharedSubtree() {
        // the mapping names the root component, so each array position serializes the whole root again
        String mapped = "{\"oneOf\":[{\"type\":\"object\"}],\"discriminator\":{\"propertyName\":\"k\",\"mapping\":{\"a\":\"#/GeneratedResponse\"}}}";
        for (int depth = 2; depth <= 4; depth++) {
            String items = mapped;
            for (int i = 0; i < depth; i++) {
                items = "{\"type\":\"array\",\"minItems\":5,\"items\":" + items + "}";
            }
            String schema = "{\"type\":\"object\",\"properties\":{\"big\":{\"type\":\"string\",\"minLength\":100000},"
                + "\"n\":" + items + "},\"required\":[\"big\"]}";

            if (depth == 2) {
                assertThat(synthesizer.synthesizeResponse(schema, SEEDED_UNBOUNDED).length(), greaterThanOrEqualTo(2_500_000));
                // the default generation budget bounds the overload without maxChars
                JsonSchemaResponseSynthesisException defaultLimits = assertThrows(JsonSchemaResponseSynthesisException.class,
                    () -> synthesizer.synthesizeResponse(schema, SEEDED));
                assertThat(defaultLimits.getCause() instanceof GeneratedExampleTooLargeException, is(true));
            }
            JsonSchemaResponseSynthesisException exception = assertThrows(JsonSchemaResponseSynthesisException.class,
                () -> synthesizer.synthesizeResponse(schema, SEEDED_UNBOUNDED, 600_000));
            assertThat("depth " + depth, exception.getCause() instanceof GeneratedExampleTooLargeException, is(true));
        }
    }
}
