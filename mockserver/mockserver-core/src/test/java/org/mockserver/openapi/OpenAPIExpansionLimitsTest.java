package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.ser.DefaultSerializerProvider;
import com.sun.net.httpserver.HttpServer;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.ResolverCache;
import io.swagger.v3.parser.core.models.ParseOptions;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpResponse.response;

public class OpenAPIExpansionLimitsTest {

    private static final String SCHEMA_TOO_LARGE = "Unable to load API spec, its request matchers would write out more than ";
    private static final int SMALL_WIDTH = 1_000;
    private static final String REFERENCES_TOO_LARGE = "Unable to load API spec, resolving its $ref references would build more than ";
    private static final ObjectWriter MATCHER_WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writerWithDefaultPrettyPrinter();
    private static final String[] REPOSITORY_SPECS = {
        "org/mockserver/openapi/openapi_petstore_example.json",
        "org/mockserver/openapi/openapi_parameters_example.yaml",
        "org/mockserver/openapi/openapi_circular_reference_example.json",
        "org/mockserver/openapi/openapi_31_features.yaml",
        "org/mockserver/openapi/openapi_31_webhooks_only.yaml",
        "org/mockserver/openapi/mock-server-openapi-embedded-model.yaml"
    };

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenAPIExpansionLimitsTest.class);

    /**
     * Schemas L0..Ln where each but the last has two properties referencing the next, under {@code prefix}.
     */
    static String chainedSchemas(int levels, String prefix) {
        return IntStream.rangeClosed(0, levels)
            .mapToObj(level -> "\"L" + level + "\":{\"type\":\"object\",\"properties\":" + (level < levels
                ? "{\"a\":{\"$ref\":\"" + prefix + "#/components/schemas/L" + (level + 1) + "\",\"description\":\"a\"},\"b\":{\"$ref\":\"" + prefix + "#/components/schemas/L" + (level + 1) + "\",\"description\":\"b\"}}"
                : "{\"leaf\":{\"type\":\"string\"}}") + "}")
            .collect(Collectors.joining(","));
    }

    static String spec(String version, String operations, String schemas) {
        return "{\"openapi\":\"" + version + "\",\"info\":{\"title\":\"limits\",\"version\":\"1\"},\"paths\":{" + operations + "},\"components\":{\"schemas\":{" + schemas + "}}}";
    }

    static String requestBodyOperation(String path, String reference) {
        return "\"" + path + "\":{\"post\":{\"operationId\":\"op" + path.substring(1) + "\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"" + reference + "\"}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}";
    }

    private OpenAPIParser.LoadedSpec load(String spec, Configuration configuration) {
        try {
            return OpenAPIParser.loadOpenAPI(spec, mockServerLogger, configuration);
        } finally {
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test
    public void shouldRejectSpecWhoseRequestMatchersWouldWriteTooMuch() {
        // given
        String spec = spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/L0"), chainedSchemas(30, ""));

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration()));

        // then
        assertThat(exception.getMessage(), startsWith(SCHEMA_TOO_LARGE + "2000000 characters"));
        assertThat(exception.getMessage(), containsString("raise maxOpenAPISchemaGrowth or minOpenAPIGrowthCharacters"));
    }

    @Test
    public void shouldCountEveryOperationAgainstOneLimit() {
        // given - each operation alone is well within the limit
        String schemas = chainedSchemas(10, "");
        String one = spec("3.0.3", requestBodyOperation("/x0", "#/components/schemas/L0"), schemas);
        String many = spec("3.0.3", IntStream.range(0, 60).mapToObj(index -> requestBodyOperation("/x" + index, "#/components/schemas/L0")).collect(Collectors.joining(",")), schemas);

        // then
        assertThat(load(one, configuration()).openAPI(), notNullValue());
        assertThat(assertThrows(IllegalArgumentException.class, () -> load(many, configuration())).getMessage(), startsWith(SCHEMA_TOO_LARGE));
    }

    @Test
    public void shouldNotLetManySmallSchemasRaiseTheLimitBeyondTheirSize() {
        // given - padding the spec with trivial schemas raises the limit only in proportion to their size
        String padding = IntStream.range(0, 2000).mapToObj(index -> "\"p" + index + "\":{}").collect(Collectors.joining(","));
        String operation = "\"/x\":{\"post\":{\"operationId\":\"x\",\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{\"c\":{\"$ref\":\"#/components/schemas/L0\"}," + padding + "}}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}";

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec("3.0.3", operation, chainedSchemas(18, "")), configuration()));

        // then
        assertThat(exception.getMessage(), startsWith(SCHEMA_TOO_LARGE));
    }

    @Test
    public void shouldNotCountMultipartBodiesWhichTheMatcherDoesNotWrite() {
        // given
        String operation = "\"/upload\":{\"post\":{\"operationId\":\"upload\",\"requestBody\":{\"content\":{\"multipart/form-data\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}}},\"responses\":{\"200\":{\"description\":\"ok\"}}}}";

        // then
        assertThat(load(spec("3.0.3", operation, chainedSchemas(18, "")), configuration()).openAPI(), notNullValue());
    }

    @Test
    public void shouldUseTheLimitsSetOnTheConfiguration() {
        // given
        String spec = FileReader.readFileFromClassPathOrPath("org/mockserver/openapi/openapi_petstore_example.json");

        // then - its request matchers write a little more than its own size
        assertThat(load(spec, configuration().maxOpenAPISchemaGrowth(2L).minOpenAPIGrowthCharacters(1L)).openAPI(), notNullValue());
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPISchemaGrowth(1L).minOpenAPIGrowthCharacters(1L)));
        assertThat(exception.getMessage(), startsWith(SCHEMA_TOO_LARGE));
        assertThat(exception.getMessage(), containsString("maxOpenAPISchemaGrowth (1)"));
    }

    @Test
    public void shouldLetEverySpecGrowToTheMinimumSetOnTheConfiguration() {
        // given
        String spec = FileReader.readFileFromClassPathOrPath("org/mockserver/openapi/openapi_petstore_example.json");

        // then
        assertThat(load(spec, configuration().maxOpenAPISchemaGrowth(1L).minOpenAPIGrowthCharacters(1_000L)).openAPI(), notNullValue());
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPISchemaGrowth(1L).minOpenAPIGrowthCharacters(100L)));
        assertThat(exception.getMessage(), containsString("minOpenAPIGrowthCharacters (100)"));
    }

    @Test
    public void shouldMeasureWhatTheMatcherWrites() throws Exception {
        for (String location : REPOSITORY_SPECS) {
            OpenAPI openAPI = load(FileReader.readFileFromClassPathOrPath(location), configuration()).openAPI();
            OpenAPISchemaExpansion expansion = new OpenAPISchemaExpansion();
            Map<Schema<?>, Boolean> measured = new IdentityHashMap<>();
            long estimated = 0;
            long written = 0;
            for (Schema<?> schema : operationSchemas(openAPI)) {
                if (measured.put(schema, true) == null) {
                    estimated += expansion.characters(schema);
                    written += MATCHER_WRITER.writeValueAsString(schema).length();
                }
            }
            assertThat(location, (double) estimated, closeTo(written, written * 0.05));
        }
    }

    private static List<Schema<?>> operationSchemas(OpenAPI openAPI) {
        java.util.List<io.swagger.v3.oas.models.PathItem> pathItems = new java.util.ArrayList<>();
        if (openAPI.getPaths() != null) {
            pathItems.addAll(openAPI.getPaths().values());
        }
        if (openAPI.getWebhooks() != null) {
            pathItems.addAll(openAPI.getWebhooks().values());
        }
        return pathItems.stream()
            .flatMap(pathItem -> OpenAPIParser.mapOperations(pathItem).stream())
            .flatMap(operation -> {
                java.util.stream.Stream<Schema<?>> parameters = operation.getValue().getParameters() == null ? java.util.stream.Stream.empty()
                    : operation.getValue().getParameters().stream().map(OpenAPISchemaExpansion::parameterSchema).filter(java.util.Objects::nonNull);
                java.util.stream.Stream<Schema<?>> bodies = operation.getValue().getRequestBody() == null || operation.getValue().getRequestBody().getContent() == null ? java.util.stream.Stream.empty()
                    : operation.getValue().getRequestBody().getContent().values().stream().map(MediaType::getSchema).filter(java.util.Objects::nonNull).map(schema -> (Schema<?>) schema);
                java.util.stream.Stream<Schema<?>> responses = operation.getValue().getResponses() == null ? java.util.stream.Stream.empty()
                    : operation.getValue().getResponses().values().stream().filter(response -> response.getContent() != null)
                    .flatMap(response -> response.getContent().values().stream()).map(MediaType::getSchema).filter(java.util.Objects::nonNull).map(schema -> (Schema<?>) schema);
                return java.util.stream.Stream.concat(parameters, java.util.stream.Stream.concat(bodies, responses));
            })
            .collect(Collectors.toList());
    }

    @Test
    public void shouldLoadSpecsInTheRepository() {
        for (String location : REPOSITORY_SPECS) {
            assertThat(location, load(FileReader.readFileFromClassPathOrPath(location), configuration()).openAPI(), notNullValue());
        }
    }

    @Test
    public void shouldFailValidationAgainstASchemaTooLargeToWrite() {
        // given - a response schema is only written when a response is validated
        String operation = "\"/x\":{\"get\":{\"operationId\":\"x\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}}}}}}";
        String spec = spec("3.0.3", operation, chainedSchemas(30, ""));
        HttpResponse httpResponse = response().withStatusCode(200).withHeader("content-type", "application/json").withBody("{}");

        try {
            // when
            List<String> errors = OpenAPIResponseValidator.validate(spec, "x", httpResponse, mockServerLogger, configuration());

            // then
            assertThat(errors, hasSize(1));
            assertThat(errors.get(0), containsString("the schema would take more than 2000000 characters to write out"));
        } finally {
            OpenAPIParser.clearCache(spec);
        }
    }

    @Test
    public void shouldRejectOpenAPI31SpecWhoseReferencesWouldResolveTooFar() {
        // given
        String spec = spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/L0"), chainedSchemas(30, ""));

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration()));

        // then
        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
        assertThat(exception.getMessage(), containsString("the larger of 16 times maxOpenAPIReferenceGrowth (64) times its own size of"));
        assertThat(exception.getMessage(), containsString("raise maxOpenAPIReferenceGrowth or minOpenAPIGrowthCharacters"));
    }

    @Test
    public void shouldCountTheDocumentsAnOpenAPI31SpecReferences() throws Exception {
        // given
        Path directory = temporaryFolder.getRoot().toPath();
        Files.writeString(directory.resolve("chain.json"), spec("3.1.0", "", chainedSchemas(30, "")));
        Path main = directory.resolve("main.json");
        Files.writeString(main, spec("3.1.0", requestBodyOperation("/x", "chain.json#/components/schemas/L0"), "\"Z\":{\"type\":\"string\"}"));

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(main.toAbsolutePath().toString(), configuration()));

        // then
        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
    }

    @Test
    public void shouldResolveTheDocumentsAnOpenAPI31SpecReferences() throws Exception {
        // given
        Path directory = temporaryFolder.getRoot().toPath();
        Files.writeString(directory.resolve("chain.json"), spec("3.1.0", "", chainedSchemas(3, "")));
        Path main = directory.resolve("main.json");
        Files.writeString(main, spec("3.1.0", requestBodyOperation("/x", "chain.json#/components/schemas/L0"), "\"Z\":{\"type\":\"string\"}"));

        // when
        OpenAPI openAPI = load(main.toAbsolutePath().toString(), configuration()).openAPI();

        // then
        Schema<?> body = openAPI.getPaths().get("/x").getPost().getRequestBody().getContent().get("application/json").getSchema();
        assertThat(property(property(property(property(body, "a"), "b"), "a"), "leaf").getTypes(), contains("string"));
    }

    private static Schema<?> property(Schema<?> schema, String name) {
        return (Schema<?>) schema.getProperties().get(name);
    }

    @Test
    public void shouldUseTheReferenceLimitSetOnTheConfiguration() {
        // given
        String spec = spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/L0"), chainedSchemas(5, ""));

        // then
        assertThat(load(spec, configuration().maxOpenAPIReferenceGrowth(64L).minOpenAPIGrowthCharacters(1L)).openAPI(), notNullValue());
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPIReferenceGrowth(1L).minOpenAPIGrowthCharacters(1L)));
        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
        assertThat(exception.getMessage(), containsString("maxOpenAPIReferenceGrowth (1)"));
    }

    private static String nestedAliases(String header, int levels) {
        StringBuilder yaml = new StringBuilder(header).append("x-a0: &a0 [\"value\"]\n");
        for (int level = 1; level <= levels; level++) {
            yaml.append("x-a").append(level).append(": &a").append(level).append(" [*a").append(level - 1).append(", *a").append(level - 1).append("]\n");
        }
        return yaml.toString();
    }

    /**
     * A YAML scalar of {@code scalar} characters aliased {@code aliases} times in one schema, which {@code uses}
     * properties of a request body reference.
     */
    private static String schemaPaddedByAliases(String version, int aliases, int scalar, int uses) {
        StringBuilder spec = new StringBuilder("openapi: " + version + "\ninfo: {title: t, version: '1'}\nx-s: &s \"" + "x".repeat(scalar) + "\"\n");
        spec.append("paths: {/x: {post: {operationId: x, requestBody: {content: {application/json: {schema: {$ref: '#/components/schemas/B'}}}}, responses: {'200': {description: ok}}}}}\n");
        spec.append("components:\n  schemas:\n    P:\n      type: string\n      x-pad: [");
        spec.append(IntStream.range(0, aliases).mapToObj(alias -> "*s").collect(Collectors.joining(",")));
        spec.append("]\n    B:\n      type: object\n      properties:\n");
        for (int use = 0; use < uses; use++) {
            spec.append("        p").append(use).append(": {$ref: '#/components/schemas/P'}\n");
        }
        return spec.toString();
    }

    @Test
    public void shouldNotLetYamlAliasesRaiseTheLimitOfWhatRequestMatchersWrite() {
        // given: a schema the aliases expand to almost two million characters, used sixty-three times
        String spec = schemaPaddedByAliases("3.0.3", 1_900, 1_000, 63);

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration()));

        // then: its own size is based on the document as read
        assertThat(exception.getMessage(), startsWith(SCHEMA_TOO_LARGE));
        assertThat(exception.getMessage(), containsString("times its own size of " + OpenAPISchemaExpansion.DOCUMENT_VERBOSITY * spec.length() + " characters"));
    }

    @Test
    public void shouldNotLetYamlAliasesRaiseTheLimitOfAnOpenAPI31SpecsResolution() {
        // given: schemas that resolve past the limit, in a document padded by three thousand aliases of a long scalar
        StringBuilder schemas = new StringBuilder();
        for (int level = 0; level < 4; level++) {
            schemas.append("\"S").append(level).append("\":{\"type\":\"object\",\"properties\":{");
            for (int property = 0; property < 200; property++) {
                schemas.append(property > 0 ? "," : "").append("\"p").append(property).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/S").append(level + 1).append("\"}],\"title\":\"t").append(property).append("\"}");
            }
            schemas.append("}},");
        }
        schemas.append("\"S4\":{\"type\":\"string\"}");
        String spec = "openapi: 3.1.0\nx-big: &s \"" + "x".repeat(1_000) + "\"\nx-pad: [" + IntStream.range(0, 3_000).mapToObj(alias -> "*s").collect(Collectors.joining(",")) + "]\n" +
            "info: {\"title\": \"t\", \"version\": \"1\"}\n" +
            "paths: {" + requestBodyOperation("/x", "#/components/schemas/S0") + "}\n" +
            "components: {\"schemas\":{" + schemas + "}}\n";

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration()));

        // then: its own size is based on the document as read
        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
        assertThat(exception.getMessage(), containsString("times its own size of " + spec.length() + " characters"));
    }

    @Test
    public void shouldRejectYamlWhoseAliasesWouldExpandIt() {
        // given
        String yaml = nestedAliases("openapi: 3.0.3\ninfo:\n  title: t\n  version: '1'\n", 40) + "paths:\n  /x:\n    get:\n      responses:\n        '200':\n          description: ok\n";

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(yaml, configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, its YAML aliases would grow it past an estimated 32000000 bytes of memory to build"));
        assertThat(exception.getMessage(), containsString("maxOpenAPIReferenceGrowth"));
    }

    @Test
    public void shouldCountACopiedValueByTheCharactersSwaggerParserWritesItAsInJson() throws Exception {
        // given: swagger-parser writes each copy an alias makes out as JSON with a default ObjectMapper, and a
        // character above U+00FF takes two bytes rather than one
        ObjectMapper objectMapper = new ObjectMapper();
        List<String> values = new ArrayList<>(List.of(new String(Character.toChars(0x1F600)), ""));
        for (int character = 0; character <= Character.MAX_VALUE; character++) {
            values.add("a" + (char) character);
        }

        // then
        for (String value : values) {
            long wide = value.chars().filter(character -> character > 0xFF).count();
            assertThat("code point " + value.codePoints().max().orElse(-1), OpenAPIYamlCheck.copiedLength(value), is(objectMapper.writeValueAsString(value).length() - 2 + wide));
        }
    }

    @Test
    public void shouldWeighEachCharacterAReferenceKeepsAsTheReadCheckWeighsACopiedCharacter() {
        // given: each character class the read check counts differently
        List<String> characters = List.of("x", String.valueOf((char) 0x4E2D), new String(Character.toChars(0x1F600)), "\0", "\n", "\"");

        for (String character : characters) {
            String shorter = character.repeat(1_000);
            String longer = character.repeat(2_000);

            // when: a further build of a referenced document keeps a part holding the text
            long added = OpenAPI31ResolutionBudget.weightedCharacters(Map.of("example", longer), Long.MAX_VALUE) - OpenAPI31ResolutionBudget.weightedCharacters(Map.of("example", shorter), Long.MAX_VALUE);

            // then
            assertThat("code point " + character.codePointAt(0), added, is(OpenAPIYamlCheck.COPIED_CHARACTER_WEIGHT * (OpenAPIYamlCheck.copiedLength(longer) - OpenAPIYamlCheck.copiedLength(shorter))));
        }
    }

    @Test
    public void shouldRejectSwagger2YamlReadFromAFileWhoseAliasesWouldExpandIt() throws Exception {
        // given
        Path spec = temporaryFolder.getRoot().toPath().resolve("swagger2.yaml");
        Files.writeString(spec, nestedAliases("swagger: '2.0'\ninfo:\n  title: t\n  version: '1'\n", 40) + "paths:\n  /x:\n    get:\n      responses:\n        '200':\n          description: ok\n");

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec.toUri().toString(), configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, its YAML"));
        assertThat(exception.getMessage(), containsString("maxOpenAPI"));
    }

    private static String operationsAliasingOneBody(int operations) {
        StringBuilder yaml = new StringBuilder("openapi: 3.0.3\ninfo:\n  title: t\n  version: '1'\npaths:\n");
        for (int operation = 0; operation < operations; operation++) {
            yaml.append("  /x").append(operation).append(":\n    post:\n      operationId: op").append(operation)
                .append("\n      requestBody:\n        content:\n          application/json:\n            schema:")
                .append(operation == 0 ? " &body\n              type: object\n              required: [id]\n              properties:\n                id:\n                  type: integer\n" : " *body\n")
                .append("      responses:\n        '200':\n          description: ok\n");
        }
        return yaml.toString();
    }

    @Test
    public void shouldReadYamlThatUsesManyAliases() {
        // when
        OpenAPI openAPI = load(operationsAliasingOneBody(600), configuration()).openAPI();

        // then
        Schema<?> lastBody = openAPI.getPaths().get("/x599").getPost().getRequestBody().getContent().get("application/json").getSchema();
        assertThat(lastBody.getRequired(), contains("id"));
    }

    @Test
    public void shouldRejectFlowStyleYamlWhoseAliasesWouldExpandIt() {
        // given - a document starting with '[' is still read as YAML
        StringBuilder yaml = new StringBuilder("[&a0 [\"value\"]");
        for (int level = 1; level <= 40; level++) {
            yaml.append(", &a").append(level).append(" [*a").append(level - 1).append(", *a").append(level - 1).append("]");
        }
        yaml.append("]");

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(yaml.toString(), configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, its YAML aliases would grow it past an estimated 32000000 bytes of memory to build"));
    }

    @Test
    public void shouldRejectYamlWhoseAliasesWouldExpandToMoreMappingsThanSwaggerParserReads() {
        // given - many small mappings, so the mappings run out long before the characters do
        StringBuilder yaml = new StringBuilder("openapi: 3.0.3\ninfo:\n  title: t\n  version: '1'\nx-a0: &a0 [{}, {}, {}, {}, {}, {}, {}, {}, {}, {}]\n");
        for (int level = 1; level <= 8; level++) {
            yaml.append("x-a").append(level).append(": &a").append(level).append(" [").append(String.join(", ", java.util.Collections.nCopies(10, "*a" + (level - 1)))).append("]\n");
        }
        yaml.append("paths: {}\n");

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(yaml.toString(), configuration().minOpenAPIGrowthCharacters(2_000_000_000L)));
        assertThat(exception.getMessage(), is("Unable to load API spec, its YAML aliases would expand it to more than 10000000 mappings and sequences, the most swagger-parser reads with its aliases; raise the maxYamlReferences system property to load it"));
    }

    private static final String REFERENCING_SPEC = "openapi: 3.0.3\ninfo:\n  title: t\n  version: '1'\npaths:\n  /x:\n    post:\n      operationId: x\n" +
        "      requestBody:\n        content:\n          application/json:\n            schema:\n              $ref: 'referenced.yaml#/components/schemas/X'\n" +
        "      responses:\n        '200':\n          description: ok\n";
    private static final String REFERENCING_SWAGGER_2_SPEC = "swagger: '2.0'\ninfo:\n  title: t\n  version: '1'\npaths:\n  /x:\n    post:\n      operationId: x\n" +
        "      consumes:\n        - application/json\n      parameters:\n        - in: body\n          name: body\n          schema:\n            $ref: 'referenced.yaml#/definitions/X'\n" +
        "      responses:\n        '200':\n          description: ok\n";

    private Path referencingSpec(String spec, String referenced) throws Exception {
        Path directory = temporaryFolder.newFolder().toPath();
        Files.writeString(directory.resolve("referenced.yaml"), referenced);
        Path main = directory.resolve("main.yaml");
        Files.writeString(main, spec);
        return main;
    }

    @Test
    public void shouldRejectAReferencedYamlDocumentWhoseAliasesWouldExpandIt() throws Exception {
        // given
        Path main = referencingSpec(REFERENCING_SPEC, nestedAliases("", 40) + "components:\n  schemas:\n    X:\n      type: string\n");

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(main.toAbsolutePath().toString(), configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, its YAML aliases would grow it past an estimated 32000000 bytes of memory to build"));
    }

    @Test
    public void shouldRejectADocumentReferencedByASwagger2SpecWhoseAliasesWouldExpandIt() throws Exception {
        // given
        Path main = referencingSpec(REFERENCING_SWAGGER_2_SPEC, nestedAliases("", 40) + "definitions:\n  X:\n    type: string\n");

        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(main.toAbsolutePath().toString(), configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, its YAML aliases would grow it past an estimated 32000000 bytes of memory to build"));
    }

    private static String manyAliasedProperties(String header, String indent) {
        StringBuilder yaml = new StringBuilder("x-shared: &shared\n  type: integer\n  minimum: 3\n").append(header);
        yaml.append(indent).append("type: object\n").append(indent).append("properties:\n");
        for (int property = 0; property < 600; property++) {
            yaml.append(indent).append("  p").append(property).append(": *shared\n");
        }
        return yaml.toString();
    }

    @Test
    public void shouldReadAReferencedYamlDocumentThatUsesManyAliases() throws Exception {
        // given
        Path main = referencingSpec(REFERENCING_SPEC, manyAliasedProperties("components:\n  schemas:\n    X:\n", "      "));

        // when
        OpenAPI openAPI = load(main.toAbsolutePath().toString(), configuration()).openAPI();

        // then
        Schema<?> body = openAPI.getPaths().get("/x").getPost().getRequestBody().getContent().get("application/json").getSchema();
        assertThat(property(body, "p599").getMinimum().intValue(), is(3));
    }

    @Test
    public void shouldReadADocumentReferencedByASwagger2SpecThatUsesManyAliases() throws Exception {
        // given
        Path main = referencingSpec(REFERENCING_SWAGGER_2_SPEC, manyAliasedProperties("definitions:\n  X:\n", "    "));

        // when
        OpenAPI openAPI = load(main.toAbsolutePath().toString(), configuration()).openAPI();

        // then
        Schema<?> body = openAPI.getPaths().get("/x").getPost().getRequestBody().getContent().get("application/json").getSchema();
        assertThat(property(body, "p599").getMinimum().intValue(), is(3));
    }

    private static String combinedAtEveryLevel(int levels) {
        // each level combines two schemas that both include the next level
        StringBuilder schemas = new StringBuilder();
        for (int level = 0; level < levels; level++) {
            schemas.append("\"L").append(level).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/P").append(level + 1).append("\"},{\"$ref\":\"#/components/schemas/Q").append(level + 1).append("\"}]},")
                .append("\"P").append(level + 1).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/L").append(level + 1).append("\"},{\"type\":\"object\",\"example\":\"p").append(level).append("\"}]},")
                .append("\"Q").append(level + 1).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/L").append(level + 1).append("\"},{\"type\":\"object\",\"example\":\"q").append(level).append("\"}]},");
        }
        schemas.append("\"L").append(levels).append("\":{\"type\":\"object\",\"example\":{\"z\":1}}");
        return spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/L0"), schemas.toString());
    }

    @Test
    public void shouldRejectSchemasThatWouldTakeTooLongToCombine() {
        // then
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(combinedAtEveryLevel(20), configuration()));
        assertThat(exception.getMessage(), startsWith("Unable to load API spec, combining its allOf, anyOf and oneOf schemas would take more than 2000000 steps"));
        assertThat(exception.getMessage(), containsString("maxOpenAPIReferenceGrowth"));
    }

    @Test
    public void shouldCombineSchemasThatShareFewLevels() {
        // then
        assertThat(load(combinedAtEveryLevel(4), configuration()).openAPI(), notNullValue());
    }

    @Test
    public void shouldStillResolveYamlAliasesOfOrdinarySpecs() {
        // given
        String yaml = "openapi: 3.0.3\ninfo:\n  title: t\n  version: '1'\npaths:\n  /x:\n    get:\n      operationId: x\n      parameters:\n" +
            "        - name: a\n          in: query\n          schema: &id\n            type: integer\n            minimum: 3\n" +
            "        - name: b\n          in: query\n          schema: *id\n      responses:\n        '200':\n          description: ok\n";

        // when
        OpenAPI openAPI = load(yaml, configuration()).openAPI();

        // then
        assertThat(openAPI.getPaths().get("/x").getGet().getParameters().get(1).getSchema().getMinimum().intValue(), is(3));
    }

    private static String reusedSchemas(int width, String use) {
        StringBuilder schemas = new StringBuilder();
        for (int level = 0; level < 2; level++) {
            schemas.append("\"W").append(level).append("\":{\"type\":\"object\",\"properties\":{");
            for (int property = 0; property < width; property++) {
                schemas.append(property > 0 ? "," : "").append("\"p").append(property).append("\":").append(use.replace("REF", "{\"$ref\":\"#/components/schemas/W" + (level + 1) + "\"}"));
            }
            schemas.append("}},");
        }
        schemas.append("\"W2\":{\"type\":\"string\"}");
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/W0"), schemas.toString());
    }

    /**
     * One schema with {@code width} identical properties, each an array of a referenced schema with twenty inline
     * properties of its own.
     */
    private static String identicalArraysWithInlineProperties(int width) {
        String inline = IntStream.range(0, 20).mapToObj(property -> "\"f" + property + "\":{\"type\":\"string\",\"maxLength\":" + (property + 1) + "}").collect(Collectors.joining(","));
        String array = "{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/A1\"},\"properties\":{" + inline + "}}";
        String properties = IntStream.range(0, width).mapToObj(property -> "\"p" + property + "\":" + array).collect(Collectors.joining(","));
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/A0"), "\"A0\":{\"type\":\"object\",\"properties\":{" + properties + "}},\"A1\":{\"type\":\"string\"}");
    }

    /**
     * Loads the spec, counting the schema comparisons resolving makes: work that, unlike time, does not depend on what
     * else the machine is doing.
     */
    private Resolution resolutionOf(String spec, Configuration configuration) {
        Thread parsing = Thread.currentThread();
        AtomicLong comparisons = new AtomicLong();
        OpenAPI31ResolutionBudget.comparisonObserver = made -> {
            if (Thread.currentThread() == parsing) {
                comparisons.addAndGet(made);
            }
        };
        String refusal = null;
        try {
            load(spec, configuration);
        } catch (IllegalArgumentException exception) {
            refusal = exception.getMessage();
        } finally {
            OpenAPI31ResolutionBudget.comparisonObserver = null;
        }
        return new Resolution(comparisons.get(), refusal);
    }

    private record Resolution(long comparisons, String refusal) {
    }

    private record Shape(String description, String small, String fourTimesLarger, Configuration configuration) {
    }

    @Test
    public void shouldRejectASpecThatReusesResolvedSchemasInTimeInProportionToItsSize() {
        List<Shape> shapes = new ArrayList<>();
        for (String use : List.of("REF", "{\"type\":\"array\",\"items\":REF}", "{\"allOf\":[REF]}")) {
            shapes.add(new Shape("its properties " + use, reusedSchemas(SMALL_WIDTH, use), reusedSchemas(4 * SMALL_WIDTH, use), configuration().maxOpenAPIReferenceGrowth(1L).minOpenAPIGrowthCharacters(1L)));
        }
        // with the default limits, as comparing these identical properties is costly only once there are many of them
        shapes.add(new Shape("its properties identical arrays with inline properties", identicalArraysWithInlineProperties(SMALL_WIDTH), identicalArraysWithInlineProperties(4 * SMALL_WIDTH), configuration()));
        for (Shape shape : shapes) {
            // when
            Resolution small = resolutionOf(shape.small(), shape.configuration());
            Resolution larger = resolutionOf(shape.fourTimesLarger(), shape.configuration());

            // then: in proportion to the size it makes about four times as many comparisons, in proportion to its square sixteen
            String described = "rejecting a spec four times larger, " + shape.description() + ", made " + larger.comparisons() + " comparisons against " + small.comparisons();
            assertThat(described, larger.comparisons(), greaterThan(0L));
            assertThat(described, larger.comparisons(), lessThan(8 * Math.max(small.comparisons(), 1L)));
            for (Resolution resolution : List.of(small, larger)) {
                assertThat(shape.description(), resolution.refusal(), startsWith(REFERENCES_TOO_LARGE));
            }
        }
    }

    /**
     * {@code uses} properties each referencing one schema of {@code width} small schemas: many uses of a resolved
     * schema made of objects that each write a few characters.
     */
    static String manySmallSchemasUsedOften(int uses, int width) {
        String small = IntStream.range(0, width).mapToObj(item -> "{\"items\":{}}").collect(Collectors.joining(","));
        String properties = IntStream.range(0, uses).mapToObj(use -> "\"p" + use + "\":{\"$ref\":\"#/components/schemas/X\"}").collect(Collectors.joining(","));
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/W"), "\"W\":{\"type\":\"object\",\"properties\":{" + properties + "}},\"X\":{\"anyOf\":[" + small + "]}");
    }

    /**
     * {@code uses} properties each referencing one schema whose example is an array of {@code items} empty objects.
     */
    static String largeExampleUsedOften(int uses, int items) {
        String example = IntStream.range(0, items).mapToObj(item -> "{}").collect(Collectors.joining(","));
        String properties = IntStream.range(0, uses).mapToObj(use -> "\"p" + use + "\":{\"$ref\":\"#/components/schemas/X\"}").collect(Collectors.joining(","));
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/W"), "\"W\":{\"type\":\"object\",\"properties\":{" + properties + "}},\"X\":{\"type\":\"array\",\"examples\":[[" + example + "]]}");
    }

    /**
     * {@code uses} properties each referencing one {@code oneOf} of {@code codes} constants, each with a title: a
     * code list, as a real spec has, used by many properties.
     */
    static String codeListUsedOften(int uses, int codes) {
        String alternatives = IntStream.range(0, codes).mapToObj(code -> "{\"const\":\"C" + code + "\",\"title\":\"Code number " + code + "\"}").collect(Collectors.joining(","));
        String properties = IntStream.range(0, uses).mapToObj(use -> "\"field" + use + "\":{\"$ref\":\"#/components/schemas/Code\"}").collect(Collectors.joining(","));
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/W"), "\"W\":{\"type\":\"object\",\"properties\":{" + properties + "}},\"Code\":{\"oneOf\":[" + alternatives + "]}");
    }

    @Test
    public void shouldResolveAnOpenAPI31SpecOfManySmallObjectsWithWorkInProportionToItsSize() {
        // the bytes allocated count the work done, which unlike time does not depend on what else the machine is doing
        String smallSchemas = manySmallSchemasUsedOften(1_000, 1_000);
        String largeExample = largeExampleUsedOften(20, 20_000);
        load(manySmallSchemasUsedOften(100, 100), configuration());

        long smallSchemasAllocated = allocatedLoading(smallSchemas, true);
        long largeExampleAllocated = allocatedLoading(largeExample, false);

        // then: each costs tens of kilobytes of allocation for each character of the spec, not hundreds
        assertThat("bytes allocated for each character of a spec of many small schemas, refused", smallSchemasAllocated / smallSchemas.length(), lessThan(50_000L));
        assertThat("bytes allocated for each character of a spec using a large example, loaded", largeExampleAllocated / largeExample.length(), lessThan(50_000L));
    }

    @Test
    public void shouldLoadOpenAPI31SpecsOfSmallSchemasUsedOftenThatLoadedBeforeTheyWereChargedForTheirObjects() {
        // a code list of 250 codes used by 100 properties, 15.5 KB, and grids of small schemas used often, up to 200 by 200 and the 11.6 KB 120 by 500 and 150 by 400, just under the matcher limit
        assertThat(codeListUsedOften(100, 250).length(), greaterThan(15_000));
        for (String spec : List.of(codeListUsedOften(100, 250), codeListUsedOften(50, 250), manySmallSchemasUsedOften(100, 100), manySmallSchemasUsedOften(70, 70), manySmallSchemasUsedOften(100, 50), manySmallSchemasUsedOften(50, 100), manySmallSchemasUsedOften(200, 200), manySmallSchemasUsedOften(120, 500), manySmallSchemasUsedOften(150, 400))) {
            assertThat(load(spec, configuration()).openAPI().getPaths().size(), is(1));
        }
    }

    @Test
    public void shouldCountTheSchemaObjectsInEachUseOfAResolvedSchemaTowardsTheReferenceWorkLimit() {
        // 100 uses of 100 small schemas: about 1.1 million characters of work by their characters alone, about 1.8 million counting 12 more for each schema object in each use
        String spec = manySmallSchemasUsedOften(100, 100);

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration().maxOpenAPIReferenceGrowth(1L).minOpenAPIGrowthCharacters(1_500_000L)));

        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
        assertThat(load(spec, configuration().maxOpenAPIReferenceGrowth(1L).minOpenAPIGrowthCharacters(2_500_000L)).openAPI().getPaths().size(), is(1));
    }

    @Test
    public void shouldStillRefuseACodeListUsedTooOftenByTheMatcherLimitRatherThanTheReferenceWorkLimit() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(codeListUsedOften(200, 250), configuration()));

        assertThat(exception.getMessage(), startsWith(SCHEMA_TOO_LARGE));
    }

    /**
     * Kubernetes v1.37.0 {@code api/openapi-spec/v3/api__v1_openapi.json}, Apache License 2.0, from
     * https://raw.githubusercontent.com/kubernetes/kubernetes/v1.37.0/api/openapi-spec/v3/api__v1_openapi.json, gzipped.
     */
    static String kubernetesCoreSpec() throws Exception {
        byte[] spec;
        try (java.io.InputStream gzipped = OpenAPIExpansionLimitsTest.class.getResourceAsStream("kubernetes_api_v1_openapi_v1.37.0.json.gz");
             java.util.zip.GZIPInputStream json = new java.util.zip.GZIPInputStream(gzipped)) {
            spec = json.readAllBytes();
        }
        assertThat(com.google.common.hash.Hashing.sha256().hashBytes(spec).toString(), is(KUBERNETES_SHA_256));
        return new String(spec, StandardCharsets.UTF_8);
    }

    private static final String KUBERNETES_SHA_256 = "d09ab224a98fb9c0e7fd128b6f395f66b23d43b6635272109dcaaafc4a3dd9c9";
    // read as OpenAPI 3.1 its reference work is about 0.3 of the default limit, so it still loads at 24 of the default 64
    private static final long KUBERNETES_31_HEADROOM_GROWTH = 24L;

    @Test
    public void shouldResolveTheKubernetesCoreSpecAsOpenAPI31WithHeadroomUnderTheReferenceWorkLimit() throws Exception {
        String spec = kubernetesCoreSpec().replaceFirst("\"openapi\": \"3.0.0\"", "\"openapi\": \"3.1.0\"");
        assertThat(spec, containsString("\"openapi\": \"3.1.0\""));

        // then: it loads at the defaults, and with the limits lowered to a share of them
        assertThat(load(spec, configuration()).openAPI().getPaths().size(), greaterThan(100));
        assertThat(load(spec, configuration().maxOpenAPIReferenceGrowth(KUBERNETES_31_HEADROOM_GROWTH)).openAPI().getPaths().size(), greaterThan(100));
    }

    private long allocatedLoading(String spec, boolean refused) {
        long before = org.mockserver.testing.AllocationMeasurement.allocatedBytes();
        if (refused) {
            assertThat(assertThrows(IllegalArgumentException.class, () -> load(spec, configuration())).getMessage(), startsWith(REFERENCES_TOO_LARGE));
        } else {
            load(spec, configuration());
        }
        return org.mockserver.testing.AllocationMeasurement.allocatedBytes() - before;
    }

    /**
     * Two levels of {@code width} schemas, each of them different and each holding the same referenced schema.
     */
    static String distinctSchemasHoldingTheSameSchema(int width) {
        StringBuilder schemas = new StringBuilder();
        for (int level = 0; level < 2; level++) {
            schemas.append("\"D").append(level).append("\":{\"type\":\"object\",\"properties\":{");
            for (int property = 0; property < width; property++) {
                schemas.append(property > 0 ? "," : "").append("\"p").append(property).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/D").append(level + 1).append("\"}],\"title\":\"t").append(property).append("\"}");
            }
            schemas.append("}},");
        }
        schemas.append("\"D2\":{\"type\":\"string\"}");
        return spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/D0"), schemas.toString());
    }

    /**
     * A 3.0 YAML spec with a sequence of {@code mappings} empty mappings, aliased {@code aliases} times, padded by a
     * description of {@code padding} characters.
     */
    static String aliasedEmptyMappings(int mappings, int aliases, int padding) {
        return "openapi: 3.0.3\ninfo: {title: t, version: '1', description: \"" + "x".repeat(padding) + "\"}\n" +
            "x-m: &m [" + IntStream.range(0, mappings).mapToObj(mapping -> "{}").collect(Collectors.joining(",")) + "]\n" +
            "x-pad: [" + IntStream.range(0, aliases).mapToObj(alias -> "*m").collect(Collectors.joining(",")) + "]\n" +
            "paths: {/x: {get: {operationId: x, responses: {'200': {description: ok}}}}}\n";
    }

    /**
     * Loads one of {@link SmallHeapProbe}'s specs in a fresh JVM with a small heap, as this one's heap is large and
     * already in use; one that runs out of memory exits with an error.
     */
    private String loadedWithinASmallHeap(String... probeArguments) throws Exception {
        Path output = temporaryFolder.newFile().toPath();
        List<String> command = new ArrayList<>(List.of(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-Xmx128m",
            "-XX:+ExitOnOutOfMemoryError",
            "-cp", System.getProperty("java.class.path"),
            SmallHeapProbe.class.getName()
        ));
        command.addAll(List.of(probeArguments));
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        boolean exited = process.waitFor(120, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
        }
        String logged = Files.readString(output);
        assertThat(logged, exited, is(true));
        assertThat(logged, process.exitValue(), is(0));
        return logged;
    }

    @Test
    public void shouldRejectASpecWhoseManyDistinctSchemasEachHoldTheSameResolvedSchemaWithinASmallHeap() throws Exception {
        // when: it runs out of memory if what it resolves is kept once per schema
        String logged = loadedWithinASmallHeap("distinctSchemas");

        // then
        assertThat(logged, containsString(SmallHeapProbe.REJECTED + REFERENCES_TOO_LARGE));
    }

    @Test
    public void shouldRejectYamlWhoseAliasesCopyManyEmptyMappingsWithinASmallHeap() throws Exception {
        // when: it runs out of memory if the mappings the aliases copy are counted by their brackets alone
        String logged = loadedWithinASmallHeap("aliasedEmptyMappings");

        // then
        assertThat(logged, containsString(SmallHeapProbe.REJECTED + "Unable to load API spec, its YAML aliases would grow it past an estimated "));
    }

    @Test
    public void shouldRejectASpecReferencingManyCopiesOfASmallAliasedDocumentWithinASmallHeap() throws Exception {
        // given: each document is under its own limit, so only what they build together can refuse the spec
        String document = aliasedSchemaDocument(27);
        OpenAPIYamlCheck.Expansion eachDocument = OpenAPIYamlCheck.check(document, OpenAPIExpansionLimits.defaults());
        assertThat(eachDocument.characters(), greaterThan(1_000_000L));
        Path directory = temporaryFolder.newFolder().toPath();
        StringBuilder references = new StringBuilder();
        for (int copy = 0; copy < 60; copy++) {
            Files.writeString(directory.resolve("d" + copy + ".yaml"), document);
            references.append(copy > 0 ? "," : "").append("\"p").append(copy).append("\":{\"$ref\":\"d").append(copy).append(".yaml#/X\"}");
        }
        Path main = directory.resolve("main.json");
        Files.writeString(main, spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}"));

        // when: it runs out of memory if each document may grow to the minimum on its own
        String logged = loadedWithinASmallHeap("file", main.toString());

        // then
        assertThat(logged, containsString(SmallHeapProbe.REJECTED + "Unable to load API spec, its documents' YAML aliases would grow them past an estimated "));
    }

    @Test
    public void shouldRejectASpecReferencingOneSmallAliasedDocumentUnderManySpellingsWithinASmallHeap() throws Exception {
        // given: one document, named by references that each spell the same part of it differently
        Path directory = temporaryFolder.newFolder().toPath();
        Files.writeString(directory.resolve("d.yaml"), aliasedSchemaDocument(27));
        String references = IntStream.range(0, 60).mapToObj(copy -> "\"p" + copy + "\":{\"$ref\":\"d.yaml#/X" + "/".repeat(copy) + "\"}").collect(Collectors.joining(","));
        Path main = directory.resolve("main.json");
        Files.writeString(main, spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}"));

        // when: it runs out of memory if the document is charged once however many times it is built
        String logged = loadedWithinASmallHeap("file", main.toString());

        // then
        assertThat(logged, containsString(SmallHeapProbe.REJECTED + "Unable to load API spec, its documents' YAML aliases would grow them past an estimated "));
    }

    @Test
    public void shouldRejectASpecReadingOneDocumentUnderManyAddressesBesideSpellingsOfAnAliasedOneWithinASmallHeap() throws Exception {
        assertRejectedReadingOneDocumentUnderManyAddressesBesideSpellingsOfAnAliasedOne(4, 60);
    }

    @Test
    public void shouldRejectASpecReadingOneDocumentUnderMoreAddressesBesideSpellingsOfAnAliasedOneWithinASmallHeap() throws Exception {
        // it runs out of memory if a document's size raises the limits on every read
        assertRejectedReadingOneDocumentUnderManyAddressesBesideSpellingsOfAnAliasedOne(12, 150);
    }

    @Test
    public void shouldRejectASpecReadingOneDocumentUnderManyAddressesBesideMoreSpellingsOfAnAliasedOneWithinASmallHeap() throws Exception {
        // it runs out of memory if a kept part's mappings are weighted by their brackets alone
        assertRejectedReadingOneDocumentUnderManyAddressesBesideSpellingsOfAnAliasedOne(30, 300);
    }

    private void assertRejectedReadingOneDocumentUnderManyAddressesBesideSpellingsOfAnAliasedOne(int reads, int spellings) throws Exception {
        // given: a document without aliases read under several addresses, beside an aliased part named by many references;
        // the document is large enough that counting it on every read would raise the limit well past its minimum
        String plain = "{\"S\":{\"type\":\"string\",\"description\":\"" + "x".repeat(1_000_000) + "\"}}";
        String aliased = "a: &a [" + IntStream.range(0, 1_000).mapToObj(mapping -> "{}").collect(Collectors.joining(", ")) + "]\n"
            + "X:\n  type: array\n  example: [" + IntStream.range(0, 50).mapToObj(alias -> "*a").collect(Collectors.joining(", ")) + "]\n";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = (path.startsWith("/p.json") ? plain : path.startsWith("/a.yaml") ? aliased : "").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body.length == 0 ? 404 : 200, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String references = IntStream.range(0, reads).mapToObj(read -> "\"q" + read + "\":{\"$ref\":\"" + base + "/p.json?" + read + "#/S\"}").collect(Collectors.joining(","))
                + "," + IntStream.range(0, spellings).mapToObj(spelling -> "\"r" + spelling + "\":{\"$ref\":\"" + base + "/a.yaml#/X" + "/".repeat(spelling) + "\"}").collect(Collectors.joining(","));
            Path main = temporaryFolder.newFolder().toPath().resolve("main.json");
            Files.writeString(main, spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}"));

            // when: it runs out of memory unless a document's size counts once and a kept part is weighted as the read check weights it
            String logged = loadedWithinASmallHeap("file", main.toString());

            // then
            assertThat(logged, containsString(SmallHeapProbe.REJECTED + "Unable to load API spec, its documents' YAML aliases would grow them past an estimated "));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void shouldLoadAnOpenAPI31SpecReadingOneDocumentWithoutAliasesUnderManyAddressesWithinASmallHeap() throws Exception {
        // given: a document of many small mappings, without aliases, read under twenty addresses
        String document = IntStream.range(0, 20).mapToObj(schema -> "X" + schema + ":\n  type: string\n").collect(Collectors.joining())
            + "pad:\n" + IntStream.range(0, 8_000).mapToObj(item -> "  - {k: " + item + ", v: x}\n").collect(Collectors.joining());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = document.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String references = IntStream.range(0, 20).mapToObj(read -> "\"p" + read + "\":{\"$ref\":\"" + base + "/d.yaml?q=" + read + "#/X0\"}").collect(Collectors.joining(","));
            Path main = temporaryFolder.newFolder().toPath().resolve("main.json");
            Files.writeString(main, spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}"));

            // when: it runs out of memory if every read's whole document is kept until the parse ends
            String logged = loadedWithinASmallHeap("file", main.toString());

            // then
            assertThat(logged, allOf(containsString("loaded"), not(containsString(SmallHeapProbe.REJECTED))));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void shouldLoadManyCopiesOfADocumentWithoutAliasesAsBefore() throws Exception {
        // given: many referenced documents with the same content and no aliases, together far past the limit their one content allows
        String document = "S:\n  type: object\n  properties:\n" + IntStream.range(0, 60).mapToObj(property -> "    p" + property + ": {type: string, description: \"" + "d".repeat(20) + "\"}\n").collect(Collectors.joining());
        String references = IntStream.range(0, 1_000).mapToObj(copy -> "\"p" + copy + "\":{\"$ref\":\"d" + copy + ".yaml#/S\"}").collect(Collectors.joining(","));
        assertThat((long) document.length() * 1_000, greaterThan(OpenAPIExpansionLimits.defaults().limit(document.length() + references.length() + 300L, OpenAPIExpansionLimits.defaults().referenceGrowth())));
        for (String version : List.of("3.0.3", "2.0", "3.1.0")) {
            Path directory = temporaryFolder.newFolder().toPath();
            for (int copy = 0; copy < 1_000; copy++) {
                Files.writeString(directory.resolve("d" + copy + ".yaml"), document);
            }
            String merged = "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}";
            Path main = directory.resolve("main.json");
            Files.writeString(main, version.equals("2.0")
                ? "{\"swagger\":\"2.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"post\":{\"operationId\":\"x\",\"parameters\":[{\"in\":\"body\",\"name\":\"b\",\"schema\":{\"$ref\":\"#/definitions/M\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"definitions\":{" + merged + "}}"
                : spec(version, requestBodyOperation("/x", "#/components/schemas/M"), merged));

            // when: the matchers' own write-out limit is raised, so only the documents' reference limit applies
            OpenAPIParser.LoadedSpec loaded = load(main.toString(), configuration().maxOpenAPISchemaGrowth(10_000L));

            // then
            assertThat(version, loaded.openAPI().getComponents().getSchemas().get("M").getProperties().size(), is(1_000));
        }
    }

    @Test
    public void shouldLoadASharedComponentsDocumentWhoseSchemasMergeOneAnchorReferencedOncePerSchema() throws Exception {
        // given: a components document whose schemas each merge one anchored block, each referenced once
        Path directory = temporaryFolder.newFolder().toPath();
        Files.writeString(directory.resolve("components.yaml"), sharedComponents(300));
        String references = sharedComponentReferences(300);
        Path openAPI3 = directory.resolve("openapi3.json");
        Files.writeString(openAPI3, spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}"));
        Path swagger2 = directory.resolve("swagger2.json");
        Files.writeString(swagger2, "{\"swagger\":\"2.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"post\":{\"operationId\":\"x\",\"parameters\":[{\"in\":\"body\",\"name\":\"b\",\"schema\":{\"$ref\":\"#/definitions/M\"}}],\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"definitions\":{\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}}}");

        for (Path spec : List.of(openAPI3, swagger2)) {
            // when
            OpenAPIParser.LoadedSpec loaded = load(spec.toString(), configuration());

            // then
            Schema<?> merged = loaded.openAPI().getComponents().getSchemas().get("M");
            assertThat(spec.toString(), merged.getProperties().size(), is(300));
            Map<String, Schema> lastProperties = merged.getProperties().get("p299").getProperties();
            assertThat(spec.toString(), new ArrayList<>(lastProperties.keySet()), hasItems("c0", "c9", "own0", "own4"));
        }
    }

    @Test
    public void shouldResolveAnOpenAPI31SharedComponentsDocumentAsSwaggerParserDoes() throws Exception {
        for (int schemas : new int[]{40, 300}) {
            // given: a 3.1 spec referencing each schema of a components document whose schemas merge one anchored block
            Path directory = temporaryFolder.newFolder().toPath();
            Files.writeString(directory.resolve("components.yaml"), sharedComponents(schemas));
            Path openAPI31 = directory.resolve("openapi31.json");
            Files.writeString(openAPI31, spec("3.1.0", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + sharedComponentReferences(schemas) + "}}"));

            // when
            OpenAPIParser.LoadedSpec loaded = load(openAPI31.toString(), configuration());

            // then: resolved while the document is within SnakeYAML's default limit of 50 aliases, otherwise left as a reference, as swagger-parser leaves it
            Map<String, Schema> properties = loaded.openAPI().getComponents().getSchemas().get("M").getProperties();
            Schema<?> last = properties.get("p" + (schemas - 1));
            if (schemas <= 50) {
                assertThat(new ArrayList<>(last.getProperties().keySet()), hasItems("c0", "c9", "own0", "own4"));
            } else {
                assertThat(last.get$ref(), notNullValue());
                assertThat(last.getProperties(), nullValue());
            }
        }
    }

    private static String sharedComponents(int schemas) {
        StringBuilder components = new StringBuilder("common: &common\n");
        for (int property = 0; property < 10; property++) {
            components.append("  c").append(property).append(": {type: string, description: common property ").append(property).append("}\n");
        }
        components.append("S:\n");
        for (int schema = 0; schema < schemas; schema++) {
            components.append("  s").append(schema).append(":\n    type: object\n    properties:\n      <<: *common\n");
            for (int property = 0; property < 5; property++) {
                components.append("      own").append(property).append(": {type: integer, description: own property ").append(property).append("}\n");
            }
        }
        return components.toString();
    }

    private static String sharedComponentReferences(int schemas) {
        return IntStream.range(0, schemas).mapToObj(schema -> "\"p" + schema + "\":{\"$ref\":\"components.yaml#/S/s" + schema + "\"}").collect(Collectors.joining(","));
    }

    @Test
    public void shouldNotChargeReferencesIntoADocumentWithoutAliasesForItsSize() {
        // given: many references into parts of one referenced document without aliases, far larger than its limit if each charged its size
        Path document = Path.of(temporaryFolder.getRoot().getPath(), "shared.yaml");
        StringBuilder schemas = new StringBuilder("openapi: 3.0.3\ninfo: {title: d, version: '1'}\npaths: {}\nS:\n");
        for (int schema = 0; schema < 300; schema++) {
            schemas.append("  s").append(schema).append(":\n    type: object\n    properties:\n");
            for (int property = 0; property < 20; property++) {
                schemas.append("      p").append(property).append(": {type: string, description: \"").append("d".repeat(40)).append("\"}\n");
            }
        }
        try {
            Files.writeString(document, schemas.toString());
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
        String references = IntStream.range(0, 300).mapToObj(schema -> "\"q" + schema + "\":{\"$ref\":\"" + document.toUri() + "#/S/s" + schema + "\"}").collect(Collectors.joining(","));
        String spec = spec("3.0.3", requestBodyOperation("/x", "#/components/schemas/M"), "\"M\":{\"type\":\"object\",\"properties\":{" + references + "}}");

        // then
        assertThat(load(spec, configuration()).openAPI().getComponents().getSchemas().get("M").getProperties().size(), is(300));
    }

    /**
     * A YAML document whose schema {@code X} has {@code properties} properties, each a copy, through aliases of
     * aliases, of a schema holding a thousand schemas.
     */
    static String aliasedSchemaDocument(int properties) {
        StringBuilder document = new StringBuilder("openapi: 3.0.3\ninfo: {title: d, version: '1'}\npaths: {}\nx-s0: &s0 {type: string}\n");
        for (int level = 1; level <= 3; level++) {
            int nested = level - 1;
            document.append("x-s").append(level).append(": &s").append(level).append(" {type: object, properties: {")
                .append(IntStream.range(0, 10).mapToObj(property -> "p" + property + ": *s" + nested).collect(Collectors.joining(", "))).append("}}\n");
        }
        document.append("X:\n  type: object\n  properties:\n");
        for (int property = 0; property < properties; property++) {
            document.append("    q").append(property).append(": *s3\n");
        }
        return document.toString();
    }

    public static class SmallHeapProbe {
        static final String REJECTED = "rejected: ";

        public static void main(String[] arguments) {
            String spec = switch (arguments[0]) {
                case "distinctSchemas" -> distinctSchemasHoldingTheSameSchema(2_000);
                case "aliasedEmptyMappings" -> aliasedEmptyMappings(1_000, 4_000, 150_000);
                default -> arguments[1];
            };
            try {
                OpenAPIParser.loadOpenAPI(spec, new MockServerLogger(SmallHeapProbe.class), configuration());
                System.out.println("loaded");
            } catch (IllegalArgumentException exception) {
                System.out.println(REJECTED + exception.getMessage());
            }
        }
    }

    @Test
    public void shouldNotCountAReferencedDocumentThatDoesNotParseTowardsAnOpenAPI31SpecsSize() throws Exception {
        // given: three references to a document that does not parse, resolved before schemas that resolve past the limit
        Path unparseable = temporaryFolder.newFile("unparseable.txt").toPath();
        Files.writeString(unparseable, IntStream.range(0, 20_000).mapToObj(index -> index % 7 == 0 ? "\t" : index % 5 == 0 ? ":" : "[").collect(Collectors.joining()));
        String references = IntStream.range(0, 3).mapToObj(reference -> "\"q" + reference + "\":{\"$ref\":\"" + unparseable.toUri() + "\"}").collect(Collectors.joining(","));
        StringBuilder schemas = new StringBuilder("\"Q\":{\"type\":\"object\",\"properties\":{" + references + "}},");
        for (int level = 0; level < 4; level++) {
            schemas.append("\"S").append(level).append("\":{\"type\":\"object\",\"properties\":{");
            for (int property = 0; property < 200; property++) {
                schemas.append(property > 0 ? "," : "").append("\"p").append(property).append("\":{\"allOf\":[{\"$ref\":\"#/components/schemas/S").append(level + 1).append("\"}],\"title\":\"t").append(property).append("\"}");
            }
            schemas.append("}},");
        }
        schemas.append("\"S4\":{\"type\":\"string\"}");
        String spec = spec("3.1.0", requestBodyOperation("/q", "#/components/schemas/Q") + "," + requestBodyOperation("/x", "#/components/schemas/S0"), schemas.toString());

        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> load(spec, configuration()));

        // then: its own size is no more than the document that parses
        assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
        Matcher ownSize = Pattern.compile("times its own size of (\\d+) characters").matcher(exception.getMessage());
        assertThat(exception.getMessage(), ownSize.find(), is(true));
        assertThat(Long.parseLong(ownSize.group(1)), lessThanOrEqualTo((long) spec.length()));
    }

    @Test
    public void shouldRejectAnOpenAPI31SpecWhoseReferencedDocumentsWouldResolveTooFar() throws Exception {
        // the limit is passed at a point that moves with the spec's size, so some sizes pass it inside a nested object
        for (int titleLength = 1; titleLength <= 4; titleLength++) {
            // given: a chain of documents, each referencing the next twice
            Path directory = temporaryFolder.newFolder("chain" + titleLength).toPath();
            int documents = 24;
            for (int document = 0; document < documents; document++) {
                String next = "{\"$ref\":\"d" + (document + 1) + ".json#/A\"}";
                Files.writeString(directory.resolve("d" + document + ".json"), "{\"A\":{\"type\":\"object\",\"properties\":{\"a\":" + next + ",\"b\":" + next + "}}}");
            }
            Files.writeString(directory.resolve("d" + documents + ".json"), "{\"A\":{\"type\":\"object\",\"properties\":{\"z\":{\"type\":\"integer\"}}}}");
            Path main = directory.resolve("main.json");
            Files.writeString(main, "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"" + "t".repeat(titleLength) + "\",\"version\":\"1\"},\"paths\":{" + requestBodyOperation("/x", "d0.json#/A") + "},\"components\":{\"schemas\":{\"Z\":{\"type\":\"string\"}}}}");

            // when
            IllegalArgumentException exception = assertThrows("title of " + titleLength + " characters", IllegalArgumentException.class, () -> load(main.toAbsolutePath().toString(), configuration()));

            // then
            assertThat(exception.getMessage(), startsWith(REFERENCES_TOO_LARGE));
            for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
                assertThat(String.valueOf(cause), not(containsString("ResolutionTooLarge")));
            }
        }
    }

    @Test
    public void shouldLoadAnOpenAPI31SpecWhoseResponsesShareOneLargeExample() {
        // given: fifty responses, each different and each referencing the same example of about twelve thousand characters
        String example = IntStream.range(0, 1_100).mapToObj(item -> "{\"a" + (item % 50) + "\":\"v\"}").collect(Collectors.joining(",", "{\"k\":[", "]}"));
        String paths = IntStream.range(0, 50).mapToObj(response -> "\"/p" + response + "\":{\"get\":{\"operationId\":\"o" + response + "\",\"responses\":{\"200\":{\"$ref\":\"#/components/responses/R" + response + "\"}}}}").collect(Collectors.joining(","));
        String responses = IntStream.range(0, 50).mapToObj(response -> "\"R" + response + "\":{\"description\":\"d" + response + "\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\"},\"examples\":{\"e\":{\"$ref\":\"#/components/examples/Big\"}}}}}").collect(Collectors.joining(","));
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{" + paths + "},\"components\":{\"examples\":{\"Big\":{\"summary\":\"s\",\"value\":" + example + "}},\"responses\":{" + responses + "}}}";

        // when
        OpenAPI openAPI = load(spec, configuration()).openAPI();

        // then
        assertThat(openAPI.getPaths().get("/p49").getGet().getResponses().get("200").getContent().get("application/json").getExamples().get("e").getSummary(), is("s"));
    }

    @Test
    public void shouldNotKeepASpecOnceItHasBeenMeasured() throws Exception {
        // given
        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolveFully(true);
        String schemas = "\"L0\":{\"type\":\"object\",\"discriminator\":{\"propertyName\":\"a\"},\"externalDocs\":{\"url\":\"https://example.com\"},\"xml\":{\"name\":\"l\"},\"properties\":{\"a\":{\"type\":\"string\"}}}";
        OpenAPI openAPI = new OpenAPIV3Parser().readContents(spec("3.0.0", requestBodyOperation("/x", "#/components/schemas/L0"), schemas), null, parseOptions).getOpenAPI();
        // so the serializers the check uses are built while it measures this spec
        Field measuringMapper = OpenAPISchemaExpansion.class.getDeclaredField("MEASURING_MAPPER");
        measuringMapper.setAccessible(true);
        ((DefaultSerializerProvider) ((ObjectMapper) measuringMapper.get(null)).getSerializerProvider()).flushCachedSerializers();
        OpenAPISchemaExpansion.check(openAPI, OpenAPIExpansionLimits.of(configuration()), Long.MAX_VALUE);
        WeakReference<Schema<?>> measured = new WeakReference<>(openAPI.getPaths().get("/x").getPost().getRequestBody().getContent().get("application/json").getSchema());

        // when
        openAPI = null;
        for (int attempt = 0; attempt < 50 && measured.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        // then
        assertThat(measured.get(), nullValue());
    }

    @Test
    public void shouldRefuseASpecWhoseReferencedDocumentsCannotBeChecked() {
        for (String[] fields : new String[][]{{"noSuchField", "canonicalResolutionCache"}, {"canonicalExternalFileCache", "noSuchField"}}) {
            // given
            CheckedOpenAPIV3Parser parser = new CheckedOpenAPIV3Parser(OpenAPIExpansionLimits.defaults());
            ResolverCache resolverCache = new ResolverCache(new OpenAPI(), Collections.emptyList(), null);

            // when
            IllegalStateException exception = assertThrows(IllegalStateException.class, () -> parser.checkReferencedDocuments(resolverCache, fields[0], fields[1]));

            // then
            assertThat(exception.getMessage(), is("the documents it references cannot be checked against MockServer's OpenAPI size limits with this version of swagger-parser"));
            assertThat(exception.getCause(), instanceOf(NoSuchFieldException.class));
            assertThat(parser.isRefused(), is(true));
            assertThat(assertThrows(IllegalStateException.class, parser::throwIfRefused), sameInstance(exception));
        }
    }
}
