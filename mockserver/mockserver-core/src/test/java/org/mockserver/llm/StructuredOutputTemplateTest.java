package org.mockserver.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.cache.LRUCache;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Completion;
import org.mockserver.model.CompletionGeneration;
import org.mockserver.openapi.JsonSchemaResponseSynthesizer;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.CompletionGeneration.generation;
import static org.mockserver.model.LogNormal.logNormal;

public class StructuredOutputTemplateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String answerSchema(String answerConstraints) {
        return "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"" + answerConstraints + "}},"
            + "\"required\":[\"answer\"],\"additionalProperties\":false}";
    }

    private static CompletionGeneration fixedLength(double median) {
        return generation().withOutputTokens(logNormal().withMedian(median).withSigma(0.0));
    }

    private static Completion prepared(String schema, CompletionGeneration generation) {
        return LlmCompletionGenerator.prepareStructuredOutput(
            completion().withOutputSchema(schema).withGenerate(generation), null);
    }

    /** Generates for {@code seed}, asserts the text matches {@code schema} and returns it parsed. */
    private static JsonNode generateValid(String schema, CompletionGeneration generation, long seed) throws Exception {
        Completion generated = LlmCompletionGenerator.generate(prepared(schema, generation), generation, 10, seed, false);
        String text = generated.getText();
        assertThat(text, new JsonSchemaValidator(new MockServerLogger(), schema).isValid(text, false), is(""));
        assertThat(generated.getUsage().getOutputTokens(), is(TokenCounter.estimateTokens(text)));
        return MAPPER.readTree(text);
    }

    private static String generateValidAnswer(String schema, CompletionGeneration generation, long seed) throws Exception {
        return generateValid(schema, generation, seed).get("answer").asText();
    }

    private static String rejection(String schema) {
        return assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(schema, null)).getMessage();
    }

    /** Records every resource name looked up through the thread context class loader while {@code action} runs. */
    static List<String> resourcesReadDuring(Callable<?> action) throws Exception {
        List<String> names = Collections.synchronizedList(new ArrayList<>());
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        thread.setContextClassLoader(new ClassLoader(original) {
            @Override
            public URL getResource(String name) {
                names.add(name);
                return super.getResource(name);
            }

            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                names.add(name);
                return super.getResources(name);
            }
        });
        try {
            action.call();
        } catch (IllegalArgumentException expected) {
            // a rejection; the caller checks what was read
        } finally {
            thread.setContextClassLoader(original);
        }
        return names;
    }

    static boolean anyContains(List<String> names, String fragment) {
        synchronized (names) {
            return names.stream().anyMatch(name -> name.contains(fragment));
        }
    }

    @Test
    public void shouldRejectAPlainObjectBecauseItHasNoStringFieldForTheText() {
        assertThat(rejection("{\"type\":\"object\"}"), containsString("a document matching it has no string field to carry generated text"));
    }

    // --- outputSchema must be self-contained ---

    @Test
    public void shouldRejectFileReference() {
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"file:///etc/hosts\"}}}"),
            containsString("outputSchema must be self-contained"));
    }

    @Test
    public void shouldRejectClasspathReference() {
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"classpath:org/mockserver/model/schema/body.json\"}}}"),
            containsString("outputSchema must be self-contained"));
    }

    @Test
    public void shouldRejectRelativePathReferences() {
        for (String reference : new String[]{"other.json", "other.json#/$defs/answer", "../schemas/answer.json", "/answer.json"}) {
            assertThat(reference, rejection("{\"$ref\":\"" + reference + "\"}"), containsString("is not a local #fragment"));
        }
    }

    @Test
    public void shouldRejectHttpReferenceWithoutConnecting() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(300);
            String url = "http://127.0.0.1:" + listener.getLocalPort() + "/answer.json";

            for (String keyword : new String[]{"$ref", "$dynamicRef", "$recursiveRef", "$id"}) {
                assertThat(rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"" + keyword + "\":\"" + url + "\",\"type\":\"string\"}}}"),
                    containsString("outputSchema must be self-contained"));
            }
            assertThat(rejection("{\"$schema\":\"" + url + "\",\"type\":\"string\"}"), containsString("outputSchema must be self-contained"));

            try {
                listener.accept().close();
                fail("building a template must not open a connection");
            } catch (SocketTimeoutException expected) {
                // nothing connected
            }
        }
    }

    @Test
    public void shouldRejectSchemaGivenAsAPathRatherThanJson() {
        // a real classpath resource: a validator built from this string would read it
        for (String path : new String[]{"org/mockserver/model/schema/body.json", "schema.json", "  answer.json  "}) {
            assertThat(path, rejection(path), containsString("is not well-formed JSON"));
        }
    }

    @Test
    public void shouldRejectMetaSchemaOutsideTheStandardListWithoutReadingIt() throws Exception {
        String[] metaSchemas = {
            "https://json-schema.org/org/mockserver/model/schema/body.json",
            "http://json-schema.org/META-INF/MANIFEST.MF",
            "https://json-schema.org/draft-07/schema/../../org/mockserver/model/schema/body.json",
            "https://json-schema.org/draft-07/schema##",
            "http://json-schema.org/draft-03/schema#"
        };
        for (String metaSchema : metaSchemas) {
            String schema = "{\"$schema\":\"" + metaSchema + "\"," + answerSchema("").substring(1);
            StructuredOutputTemplate.clearCache();
            List<String> read = resourcesReadDuring(() -> StructuredOutputTemplate.forSchema(schema, null));

            assertThat(metaSchema, rejection(schema), containsString("outputSchema must be self-contained, but $schema \"" + metaSchema
                + "\" is not a supported meta-schema"));
            assertThat(metaSchema, anyContains(read, "body.json") || anyContains(read, "MANIFEST.MF"), is(false));
        }
    }

    @Test
    public void shouldCheckARefTargetAsASchemaEvenWhenItIsDataOrNames() throws Exception {
        String draft4 = "{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"type\":\"object\",\"properties\":{";
        String[] schemas = {
            // a $ref into instance data under default, enum and examples
            draft4 + "\"answer\":{\"type\":\"string\",\"default\":{\"id\":\"org/mockserver/model/schema/body.json\",\"type\":\"string\"}},"
                + "\"other\":{\"$ref\":\"#/properties/answer/default\"}}}",
            draft4 + "\"answer\":{\"type\":\"string\",\"enum\":[{\"id\":\"classpath:org/mockserver/model/schema/body.json\"}]},"
                + "\"other\":{\"$ref\":\"#/properties/answer/enum/0\"}}}",
            draft4 + "\"answer\":{\"type\":\"string\",\"examples\":[{\"id\":\"org/mockserver/model/schema/body.json\"}]},"
                + "\"other\":{\"$ref\":\"#/properties/answer/examples/0\"}}}",
            // a $ref to a $defs map, whose keys the walk reads as names
            "{\"type\":\"object\",\"$defs\":{\"$id\":\"classpath:org/mockserver/model/schema/body.json\","
                + "\"$schema\":\"classpath:org/mockserver/model/schema/body.json\"},"
                + "\"properties\":{\"answer\":{\"type\":\"string\"},\"other\":{\"$ref\":\"#/$defs\"}}}"
        };
        for (String schema : schemas) {
            StructuredOutputTemplate.clearCache();
            List<String> read = resourcesReadDuring(() -> StructuredOutputTemplate.forSchema(schema, null));

            assertThat(schema, rejection(schema), containsString("outputSchema must be self-contained"));
            assertThat(schema, anyContains(read, "body.json"), is(false));
        }
    }

    @Test
    public void shouldDetectAMetaSchemaReadThroughTheContextClassLoader() throws Exception {
        // shows the recording loader sees the reads the rejection above prevents
        String schema = "{\"$schema\":\"https://json-schema.org/org/mockserver/model/schema/body.json\",\"type\":\"string\"}";
        List<String> read = resourcesReadDuring(() -> new JsonSchemaValidator(new MockServerLogger(), schema, MAPPER.readTree(schema)).isValid("\"a\"", false));

        assertThat(anyContains(read, "org/mockserver/model/schema/body.json"), is(true));
    }

    @Test
    public void shouldAcceptEveryStandardMetaSchema() {
        for (String scheme : new String[]{"http", "https"}) {
            for (String path : new String[]{"draft-04/schema", "draft-06/schema", "draft-07/schema", "draft/2019-09/schema", "draft/2020-12/schema"}) {
                for (String suffix : new String[]{"", "#"}) {
                    String metaSchema = scheme + "://json-schema.org/" + path + suffix;
                    String schema = "{\"$schema\":\"" + metaSchema + "\"," + answerSchema(",\"maxLength\":50").substring(1);
                    assertThat(metaSchema, StructuredOutputTemplate.forSchema(schema, null).paddedField(), is("/answer"));
                }
            }
        }
    }

    @Test
    public void shouldRejectKeywordsThatMustBeStrings() {
        for (String keyword : new String[]{"$ref", "$dynamicRef", "$recursiveRef", "$id", "$schema"}) {
            assertThat(keyword, rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\",\"" + keyword + "\":{\"a\":1}}}}"),
                containsString(keyword + " must be a string, but is object"));
            assertThat(keyword, rejection("{\"" + keyword + "\":7," + answerSchema("").substring(1)), containsString(keyword + " must be a string, but is number"));
        }
    }

    @Test
    public void shouldRejectMinLengthAboveTheLongestGeneratableText() {
        assertThat(rejection(answerSchema(",\"minLength\":2000000000")), containsString("minLength 2000000000 is above the longest text that can be generated"));
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"},"
            + "\"other\":{\"type\":\"string\",\"minLength\":1e12}}}"), containsString("is above the longest text that can be generated"));
    }

    @Test
    public void shouldOnlyResolveRefsInSchemaPositions() throws Exception {
        // under properties "$ref" is a property name, and under const, enum or examples it is instance data
        JsonNode schema = MAPPER.readTree("{\"$defs\":{\"a\":{\"type\":\"integer\"}},\"type\":\"object\",\"properties\":{"
            + "\"$ref\":\"./$defs/a\","
            + "\"answer\":{\"type\":\"string\",\"examples\":[{\"$ref\":\"#/$defs/a\"}]},"
            + "\"fixed\":{\"const\":{\"$ref\":\"#/$defs/a\"},\"enum\":[{\"$ref\":\"#/$defs/a\"}]},"
            + "\"count\":{\"$ref\":\"#/$defs/a\"}}}");

        JsonNode properties = StructuredOutputTemplate.inlineLocalRefs(schema).get("properties");

        assertThat(properties.get("$ref"), is(MAPPER.readTree("\"./$defs/a\"")));
        assertThat(properties.get("answer"), is(schema.at("/properties/answer")));
        assertThat(properties.get("fixed"), is(schema.at("/properties/fixed")));
        assertThat(properties.get("count"), is(MAPPER.readTree("{\"type\":\"integer\"}")));
    }

    @Test
    public void shouldNotPadADiscriminatorProperty() throws Exception {
        String schema = "{\"type\":\"object\",\"discriminator\":{\"propertyName\":\"kind\"},\"properties\":{"
            + "\"kind\":{\"type\":\"string\"},\"answer\":{\"type\":\"string\",\"maxLength\":30}},\"required\":[\"kind\",\"answer\"]}";

        assertThat(StructuredOutputTemplate.forSchema(schema, null).paddedField(), is("/answer"));
    }

    @Test
    public void shouldRejectMalformedOrNonObjectSchema() {
        assertThat(rejection("{\"type\":\"string\"} trailing"), containsString("is not well-formed JSON"));
        assertThat(rejection("{\"type\":\"string\",\"type\":\"object\"}"), containsString("is not well-formed JSON"));
        assertThat(rejection("[{\"type\":\"string\"}]"), containsString("must be a JSON object"));
        assertThat(rejection("\"string\""), containsString("must be a JSON object"));
    }

    @Test
    public void shouldRejectUnsupportedLocalReferenceForms() {
        assertThat(rejection("{\"$defs\":{\"a\":{\"$anchor\":\"a\",\"type\":\"string\"}},\"$ref\":\"#a\"}"), containsString("names an anchor"));
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"child\":{\"$recursiveRef\":\"#\"}}}"), containsString("$recursiveRef is not supported"));
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"child\":{\"$ref\":\"#\"}}}"), containsString("is recursive"));
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"#/$defs/missing\"}}}"), containsString("does not resolve"));
    }

    @Test
    public void shouldRejectNonFragmentIdButAllowIdAsDataOrPropertyName() throws Exception {
        assertThat(rejection("{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"id\":\"answer.json\",\"type\":\"string\"}"),
            containsString("id \"answer.json\" is not a local #fragment"));

        String schema = "{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"type\":\"object\","
            + "\"properties\":{\"id\":{\"type\":\"string\",\"default\":\"x\"},\"answer\":{\"type\":\"string\","
            + "\"examples\":[{\"id\":\"https://example.com/not-a-schema\"}]}},\"required\":[\"id\",\"answer\"]}";
        generateValid(schema, fixedLength(50), 1L);
    }

    @Test
    public void shouldCheckSchemasUnderPropertyNamesThatAreAlsoKeywords() {
        for (String name : new String[]{"default", "enum", "const", "examples"}) {
            assertThat(name, rejection("{\"type\":\"object\",\"properties\":{\"" + name + "\":"
                + "{\"$id\":\"classpath:answer.json\",\"type\":\"string\"}}}"), containsString("outputSchema must be self-contained"));
        }
    }

    @Test
    public void shouldRejectDiscriminatorMappingOutsideTheSchema() {
        assertThat(rejection("{\"type\":\"object\",\"properties\":{\"kind\":{\"type\":\"string\"}},"
            + "\"discriminator\":{\"propertyName\":\"kind\",\"mapping\":{\"a\":\"answer.json\"}}}"),
            containsString("outputSchema must be self-contained"));
    }

    @Test
    public void shouldRejectRefsThatExpandBeyondTheNodeLimit() {
        StringBuilder schema = new StringBuilder("{\"$defs\":{");
        for (int level = 0; level < 5; level++) {
            schema.append(level == 0 ? "" : ",").append("\"l").append(level).append("\":{\"type\":\"object\",\"properties\":{");
            for (int i = 0; i < 12; i++) {
                schema.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":")
                    .append(level == 4 ? "{\"type\":\"string\"}" : "{\"$ref\":\"#/$defs/l" + (level + 1) + "\"}");
            }
            schema.append("}}");
        }
        schema.append("},\"$ref\":\"#/$defs/l0\"}");

        assertThat(rejection(schema.toString()), containsString("larger than " + StructuredOutputTemplate.MAX_SCHEMA_NODES + " nodes"));
    }

    @Test
    public void shouldRejectMoreStringFieldsThanCanBeChecked() {
        StringBuilder properties = new StringBuilder();
        StringBuilder required = new StringBuilder();
        for (int i = 0; i <= StructuredOutputTemplate.MAX_STRING_FIELDS; i++) {
            properties.append(i == 0 ? "" : ",").append("\"f").append(i).append("\":{\"type\":\"string\"}");
            required.append(i == 0 ? "" : ",").append("\"f").append(i).append("\"");
        }
        String schema = "{\"type\":\"object\",\"properties\":{" + properties + "},\"required\":[" + required + "]}";

        assertThat(rejection(schema), containsString("more than the " + StructuredOutputTemplate.MAX_STRING_FIELDS));
    }

    // --- only a field limited by type, minLength and maxLength is padded ---

    @Test
    public void shouldRejectOneOfOverTheFieldLength() {
        assertThat(rejection("{\"type\":\"string\",\"oneOf\":[{\"maxLength\":100},{\"minLength\":50}]}"),
            containsString("(the whole document) (oneOf)"));
    }

    @Test
    public void shouldRejectAnyOfOverTheFieldLength() {
        assertThat(rejection(answerSchema(",\"anyOf\":[{\"maxLength\":10},{\"minLength\":100}]")),
            containsString("/answer (anyOf)"));
    }

    @Test
    public void shouldRejectContentConstraints() {
        assertThat(rejection(answerSchema(",\"pattern\":\"^(?!the ).*\"")), containsString("/answer (pattern)"));
        assertThat(rejection(answerSchema(",\"not\":{\"maxLength\":3}")), containsString("/answer (not)"));
        assertThat(rejection(answerSchema(",\"const\":\"fixed\"")), containsString("/answer (const)"));
        assertThat(rejection(answerSchema(",\"enum\":[\"a\"]")), containsString("/answer (enum)"));
        assertThat(rejection(answerSchema(",\"if\":{\"maxLength\":5},\"then\":{\"pattern\":\"^a\"}")), containsString("/answer (if)"));
    }

    @Test
    public void shouldRejectEnclosingCompositionOverTheField() {
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],"
            + "\"oneOf\":[{\"properties\":{\"answer\":{\"maxLength\":100}}},{\"properties\":{\"answer\":{\"minLength\":50}}}]}";

        assertThat(rejection(schema), containsString("/answer (oneOf on an enclosing schema)"));
    }

    @Test
    public void shouldRejectFormatFieldsUnderEveryDraft() {
        for (String draft : new String[]{"http://json-schema.org/draft-07/schema#",
            "https://json-schema.org/draft/2019-09/schema", "https://json-schema.org/draft/2020-12/schema"}) {
            String schema = "{\"$schema\":\"" + draft + "\",\"type\":\"object\","
                + "\"properties\":{\"id\":{\"type\":\"string\",\"format\":\"uuid\"}},\"required\":[\"id\"]}";
            assertThat(draft, rejection(schema), containsString("/id (format)"));
        }
    }

    @Test
    public void shouldPadAPlainFieldAlongsideFormatEnumAndPatternFields() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"id\":{\"type\":\"string\",\"format\":\"uuid\"},"
            + "\"at\":{\"type\":\"string\",\"format\":\"date-time\"},"
            + "\"email\":{\"type\":\"string\",\"format\":\"email\"},"
            + "\"code\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{3}-[0-9]{4}$\"},"
            + "\"label\":{\"type\":\"string\",\"enum\":[\"yes\",\"no\"]},"
            + "\"answer\":{\"type\":\"string\"}},"
            + "\"required\":[\"id\",\"at\",\"email\",\"code\",\"label\",\"answer\"],\"additionalProperties\":false}";

        JsonNode document = generateValid(schema, fixedLength(200), 3L);

        // the other fields take part of the 200-token budget; the padded field takes the rest
        assertThat(document.get("answer").asText().split(" ").length, greaterThanOrEqualTo(100));
        assertThat(Math.abs(TokenCounter.estimateTokens(MAPPER.writeValueAsString(document)) - 200), lessThanOrEqualTo(10));
        assertThat(Pattern.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", document.get("id").asText()), is(true));
        assertThat(document.get("email").asText(), containsString("@"));
        assertThat(Pattern.matches("[A-Z]{3}-[0-9]{4}", document.get("code").asText()), is(true));
    }

    @Test
    public void shouldPadAFieldBesideASiblingWithOneOf() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"kind\":{\"oneOf\":[{\"type\":\"integer\"},{\"type\":\"boolean\"}]},"
            + "\"answer\":{\"type\":\"string\",\"maxLength\":400}},"
            + "\"required\":[\"kind\",\"answer\"]}";

        assertThat(generateValidAnswer(schema, fixedLength(300), 1L).length(), lessThanOrEqualTo(400));
    }

    @Test
    public void shouldPadWhenAnEnclosingAnyOfDoesNotConstrainTheField() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"},\"note\":{\"type\":\"integer\"}},"
            + "\"anyOf\":[{\"required\":[\"answer\"]},{\"required\":[\"note\"]}],\"required\":[\"answer\",\"note\"]}";

        assertThat(generateValidAnswer(schema, fixedLength(100), 1L).split(" ").length, greaterThanOrEqualTo(80));
    }

    @Test
    public void shouldIntersectLengthsAcrossAllOf() throws Exception {
        String schema = "{\"type\":\"object\",\"allOf\":["
            + "{\"properties\":{\"answer\":{\"type\":\"string\",\"maxLength\":300}},\"required\":[\"answer\"]},"
            + "{\"properties\":{\"answer\":{\"type\":\"string\",\"minLength\":100}}}]}";

        assertThat(generateValidAnswer(schema, fixedLength(2), 1L).length(), greaterThanOrEqualTo(100));
        assertThat(generateValidAnswer(schema, fixedLength(2000), 1L).length(), lessThanOrEqualTo(300));
    }

    @Test
    public void shouldPadNestedObjectAndArrayFields() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"meta\":{\"type\":\"object\",\"properties\":{\"summary\":{\"type\":\"string\",\"maxLength\":50}},\"required\":[\"summary\"]},"
            + "\"items\":{\"type\":\"array\",\"minItems\":1,\"items\":{\"type\":\"object\","
            + "\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}}},"
            + "\"required\":[\"meta\",\"items\"]}";

        Completion completion = prepared(schema, fixedLength(400));
        JsonNode document = generateValid(schema, fixedLength(400), 1L);

        assertThat(completion.structuredOutputTemplate().paddedField(), is("/items/0/text"));
        assertThat(document.at("/items/0/text").asText().split(" ").length, greaterThanOrEqualTo(300));
    }

    @Test
    public void shouldResolveLocalRefsUnderDefsAndDefinitions() throws Exception {
        String defs = "{\"$schema\":\"https://json-schema.org/draft/2019-09/schema\","
            + "\"$defs\":{\"answer\":{\"type\":\"string\",\"minLength\":40}},"
            + "\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"#/$defs/answer\",\"maxLength\":60}},"
            + "\"required\":[\"answer\"],\"additionalProperties\":false}";
        String definitions = "{\"$schema\":\"http://json-schema.org/draft-07/schema#\","
            + "\"definitions\":{\"text\":{\"type\":\"string\",\"minLength\":40}},"
            + "\"type\":\"object\",\"properties\":{\"answer\":{\"$ref\":\"#/definitions/text\"}},"
            + "\"required\":[\"answer\"],\"additionalProperties\":false}";

        String fromDefs = generateValidAnswer(defs, fixedLength(500), 1L);
        assertThat(fromDefs.length(), greaterThanOrEqualTo(40));
        assertThat(fromDefs.length(), lessThanOrEqualTo(60));
        assertThat(generateValidAnswer(definitions, fixedLength(2), 1L).length(), greaterThanOrEqualTo(40));
    }

    @Test
    public void shouldRejectUnsatisfiableLengthRange() {
        assertThat(rejection(answerSchema(",\"minLength\":10,\"maxLength\":5")), containsString("minLength 10 is above maxLength 5"));
        assertThat(rejection(answerSchema(",\"maxLength\":0")), containsString("/answer (maxLength 0)"));
    }

    @Test
    public void shouldRejectFieldThatFailsTheFullSchemaWhenPadded() {
        // the field itself is plain, but the document must have at most 1 property and has 2
        String schema = "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"},\"b\":{\"type\":\"string\"}},"
            + "\"required\":[\"a\",\"b\"],\"maxProperties\":1}";

        assertThat(rejection(schema), containsString("does not match outputSchema when padded"));
    }

    // --- lengths ---

    @Test
    public void shouldKeepTextWithinMaxLengthWhenSampledLengthIsLonger() throws Exception {
        String answer = generateValidAnswer(answerSchema(",\"maxLength\":1000"), fixedLength(500), 1L);

        // 500 words would be about 2,400 characters: the field is cut to its maxLength instead
        assertThat(answer.length(), lessThanOrEqualTo(1000));
        assertThat(answer.length(), greaterThanOrEqualTo(990));
    }

    @Test
    public void shouldExtendTextToMinLengthWhenSampledLengthIsShorter() throws Exception {
        assertThat(generateValidAnswer(answerSchema(",\"minLength\":1000"), fixedLength(5), 1L).length(), greaterThanOrEqualTo(1000));
    }

    @Test
    public void shouldHitAnExactLengthWhenMinEqualsMax() throws Exception {
        String schema = answerSchema(",\"minLength\":137,\"maxLength\":137");

        assertThat(generateValidAnswer(schema, fixedLength(3), 1L).length(), is(137));
        assertThat(generateValidAnswer(schema, fixedLength(3000), 2L).length(), is(137));
    }

    @Test
    public void shouldStayWithinRangeAcrossAWideDistribution() throws Exception {
        String schema = answerSchema(",\"minLength\":200,\"maxLength\":1000");
        CompletionGeneration generation = generation().withOutputTokens(logNormal().withMedian(100.0).withSigma(1.5));

        for (long seed = 0; seed < 50; seed++) {
            String answer = generateValidAnswer(schema, generation, seed);
            assertThat(answer.length(), greaterThanOrEqualTo(200));
            assertThat(answer.length(), lessThanOrEqualTo(1000));
        }
    }

    @Test
    public void shouldPadTheFieldThatAcceptsTheLongestText() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"title\":{\"type\":\"string\",\"maxLength\":20},"
            + "\"answer\":{\"type\":\"string\"}},"
            + "\"required\":[\"title\",\"answer\"],\"additionalProperties\":false}";

        assertThat(generateValidAnswer(schema, fixedLength(300), 1L).split(" ").length, greaterThanOrEqualTo(250));
    }

    @Test
    public void shouldHonourASmallMaxLengthWhenItIsTheOnlyStringField() throws Exception {
        String schema = "{\"type\":\"string\",\"maxLength\":3}";
        Completion generated = LlmCompletionGenerator.generate(prepared(schema, fixedLength(50)), fixedLength(50), 10, 1L, false);

        assertThat(new JsonSchemaValidator(new MockServerLogger(), schema).isValid(generated.getText(), false), is(""));
    }

    @Test
    public void shouldCutFillerAtAWordBoundaryWhenThatStaysInRange() {
        String text = StructuredOutputTemplate.fillerWithin(500, 10, 40, new Random(3));

        assertThat(text.length(), lessThanOrEqualTo(40));
        assertThat(text.length(), greaterThanOrEqualTo(10));
        assertThat(text.endsWith(" "), is(false));
    }

    // --- caching and determinism ---

    @Test
    public void shouldDropTheTemplateWhenTheOutputSchemaChanges() {
        Completion completion = prepared(answerSchema(",\"maxLength\":40"), fixedLength(20));
        StructuredOutputTemplate template = completion.structuredOutputTemplate();

        completion.withOutputSchema(answerSchema(",\"maxLength\":40"));
        assertThat(completion.structuredOutputTemplate(), sameInstance(template));

        completion.withOutputSchema(answerSchema(",\"pattern\":\"^a\""));
        assertThat(completion.structuredOutputTemplate(), nullValue());
        assertThat(LlmCompletionGenerator.missingStructuredOutputTemplate(completion), is(true));
    }

    @Test
    public void shouldClearOnlyItsOwnCache() {
        LRUCache<String, String> other = new LRUCache<>(new MockServerLogger(), 4, 60_000);
        other.put("key", "value");

        StructuredOutputTemplate.clearCache();

        assertThat(other.get("key"), is("value"));
    }

    @Test
    public void shouldReuseOneTemplatePerSchema() {
        String schema = answerSchema(",\"maxLength\":321");

        assertThat(StructuredOutputTemplate.forSchema(schema, null), sameInstance(StructuredOutputTemplate.forSchema(schema, null)));
    }

    @Test
    public void shouldGenerateTheSameTextForTheSameSeedAcrossACacheClear() {
        String schema = "{\"type\":\"object\",\"properties\":{"
            + "\"code\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{3}-[0-9]{4}$\"},"
            + "\"id\":{\"type\":\"string\",\"format\":\"uuid\"},"
            + "\"answer\":{\"type\":\"string\"}},\"required\":[\"code\",\"id\",\"answer\"]}";
        String first = prepared(schema, fixedLength(60)).structuredOutputTemplate().render(60, new Random(7));

        StructuredOutputTemplate.clearCache();
        // other schema synthesis in between must not change this schema's skeleton
        new JsonSchemaResponseSynthesizer(new MockServerLogger()).synthesizeResponse("{\"type\":\"string\",\"pattern\":\"^[a-z]{5}$\"}");
        String second = prepared(schema, fixedLength(60)).structuredOutputTemplate().render(60, new Random(7));

        assertThat(second, is(first));
        assertThat(prepared(schema, fixedLength(60)).structuredOutputTemplate().render(60, new Random(8)), not(is(first)));
    }

    @Test
    public void shouldRebuildAnIdenticalTemplateAfterEviction() {
        String schema = answerSchema(",\"minLength\":30");
        StructuredOutputTemplate original = StructuredOutputTemplate.forSchema(schema, null);
        String before = original.render(80, new Random(5));

        for (int i = 0; i < 70; i++) {
            StructuredOutputTemplate.forSchema(answerSchema(",\"maxLength\":" + (1000 + i)), null);
        }
        StructuredOutputTemplate rebuilt = StructuredOutputTemplate.forSchema(schema, null);

        assertThat(rebuilt, not(sameInstance(original)));
        assertThat(rebuilt.render(80, new Random(5)), is(before));
    }
}
