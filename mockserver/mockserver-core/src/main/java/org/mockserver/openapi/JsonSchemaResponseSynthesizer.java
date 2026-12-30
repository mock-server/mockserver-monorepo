package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.hash.Hashing;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.cache.LRUCache;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.examples.BoundedExampleWriter;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.openapi.examples.models.StringExample;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * Synthesizes a schema-valid response body from a plain (inline) JSON Schema, without requiring a
 * full OpenAPI specification to be attached to the expectation. This is the JSON-Schema analogue of
 * the OpenAPI response-generation path: the inline schema is wrapped in a minimal OpenAPI document,
 * parsed with the same {@link OpenAPIParser} (so {@code $ref}, {@code allOf}, OpenAPI 3.1 type arrays
 * and the typed swagger {@code Schema} subclasses are produced exactly as for a real spec), and then
 * handed to the existing {@link ExampleBuilder}/{@code SampleDataGenerator} engine to produce a body
 * that respects types, {@code required}, {@code enum}, {@code default} and arrays.
 *
 * <p>No example-generation logic is reimplemented here — only the plumbing that turns a bare JSON
 * Schema into the typed schema the engine already understands.
 *
 * <p><b>Trust model:</b> the inline schema is parsed via the same {@link OpenAPIParser} used for full
 * OpenAPI specs, so a remote or {@code file:} {@code $ref} inside the schema is resolved (fetched) exactly
 * as it would be for an attached spec. This deliberately follows the OpenAPI-spec trust model — the field
 * is settable only via the (JWT-protectable) control plane, which already permits attaching an arbitrary
 * spec via {@code specUrlOrPayload} — and is <i>not</i> gated by the {@code jsonSchemaAllowRemoteRefs}
 * property that guards remote {@code $ref}s on the JSON-Schema body-<i>matching</i> path. Treat an inline
 * {@code generateFromSchema} with the same trust as a {@code specUrlOrPayload}.
 */
@SuppressWarnings("rawtypes")
public class JsonSchemaResponseSynthesizer {

    // the component name the inline schema is mounted under inside the synthetic OpenAPI document
    static final String ROOT_SCHEMA_NAME = "GeneratedResponse";

    /**
     * A schema that cannot be read or validated just gives no body, so the check logs nothing through MockServer;
     * the validator library may still log a warning, such as for an unknown keyword, when it compiles the schema.
     */
    private static final MockServerLogger QUIET_LOGGER = new MockServerLogger(JsonSchemaResponseSynthesizer.class) {
        @Override
        public void logEvent(LogEntry logEntry) {
        }
    };
    /** each minimal object's verdict, so a schema that fails to compile, which is not cached as compiled, is not compiled per request */
    private static final LRUCache<String, Boolean> MINIMAL_OBJECT_VALIDITY = new LRUCache<>(new MockServerLogger(), 250, TimeUnit.MINUTES.toMillis(30));
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final ObjectWriter EXAMPLE_WRITER =
        ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writer();

    private final MockServerLogger mockServerLogger;
    private final Configuration configuration;
    private final boolean cacheParses;

    public JsonSchemaResponseSynthesizer(MockServerLogger mockServerLogger) {
        this(mockServerLogger, null);
    }

    /**
     * @param configuration whose forwardProxyBlockPrivateNetworks applies to a schema's remote $refs, and whose
     *                      generateRealisticExampleValues applies unless the generation options choose; null for the global properties
     */
    public JsonSchemaResponseSynthesizer(MockServerLogger mockServerLogger, Configuration configuration) {
        this(mockServerLogger, configuration, true);
    }

    private JsonSchemaResponseSynthesizer(MockServerLogger mockServerLogger, Configuration configuration, boolean cacheParses) {
        this.mockServerLogger = mockServerLogger;
        this.configuration = configuration;
        this.cacheParses = cacheParses;
    }

    /**
     * This synthesizer, but parsing each schema afresh instead of keeping its parse in the shared cache: for a
     * caller that caches what it builds from the response itself, so the parse would only be a second copy.
     */
    public JsonSchemaResponseSynthesizer withoutParseCache() {
        return new JsonSchemaResponseSynthesizer(mockServerLogger, configuration, false);
    }

    /**
     * Generates a schema-valid JSON body for the supplied inline JSON Schema.
     *
     * @param jsonSchema the inline JSON Schema (a plain JSON Schema object, not a full OpenAPI doc)
     * @return a schema-valid JSON body, or {@code null} when the schema is blank or no example could
     * be generated (the caller then leaves the response body unset)
     */
    public String synthesizeResponse(String jsonSchema) {
        return synthesizeResponse(jsonSchema, null);
    }

    /**
     * As {@link #synthesizeResponse(String)}, with {@code generationOptions} (seed, realistic values)
     * passed to the example engine; {@code null} uses the fixed seed and the configuration's
     * {@code generateRealisticExampleValues}.
     */
    public String synthesizeResponse(String jsonSchema, GenerationOptions generationOptions) {
        return synthesizeResponse(jsonSchema, generationOptions, Integer.MAX_VALUE);
    }

    /**
     * As {@link #synthesizeResponse(String, GenerationOptions)}, but serialization stops once the body
     * passes {@code maxChars} (or the generation budget's serialised limit, if smaller), failing with a
     * {@link JsonSchemaResponseSynthesisException} caused by a {@link GeneratedExampleTooLargeException}.
     */
    public String synthesizeResponse(String jsonSchema, GenerationOptions generationOptions, int maxChars) {
        if (!isNotBlank(jsonSchema)) {
            return null;
        }
        try {
            OpenAPI openAPI = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapInOpenAPIDocument(jsonSchema), mockServerLogger, configuration, cacheParses);
            Map<String, Schema> schemas = openAPI.getComponents() != null ? openAPI.getComponents().getSchemas() : null;
            if (schemas == null || !schemas.containsKey(ROOT_SCHEMA_NAME)) {
                return null;
            }
            Schema<?> rootSchema = schemas.get(ROOT_SCHEMA_NAME);
            Example example = ExampleBuilder.fromSchema(rootSchema, schemas, generationOptions, ExampleBuilder.Direction.RESPONSE, configuration);
            boolean minimalObject = false;
            if (example == null || ExampleBuilder.breaksObjectBounds(rootSchema, schemas, example)) {
                example = ExampleBuilder.minimalObject(rootSchema, schemas, generationOptions, ExampleBuilder.Direction.RESPONSE, configuration);
                minimalObject = example != null;
            }
            if (example == null) {
                return null;
            }
            long maxSerialisedCharacters = Math.min(maxChars, generationOptions == null
                ? GenerationBudget.maxSerialisedCharacters(GenerationBudget.DEFAULT_MAX_CHARACTERS)
                : generationOptions.maxSerialisedCharacters());
            Object value = example instanceof StringExample stringExample ? stringExample.getValue() : example;
            String body = BoundedExampleWriter.writeJson(EXAMPLE_WRITER, value, maxSerialisedCharacters);
            // the OpenAPI 3.0 wrapper drops keywords, such as patternProperties and propertyNames, that a minimal object can break
            return minimalObject && !validAgainst(jsonSchema, body) ? null : body;
        } catch (GeneratedExampleTooLargeException tooLarge) {
            throw new JsonSchemaResponseSynthesisException("the response generated from the supplied JSON schema would be too large", tooLarge);
        } catch (Exception | StackOverflowError failure) {
            // not Throwable: an OutOfMemoryError (or any other Error) must propagate, not become a schema problem
            throw new JsonSchemaResponseSynthesisException("unable to generate a schema-valid response from the supplied JSON schema", failure);
        }
    }

    private static boolean validAgainst(String jsonSchema, String body) {
        String key = Hashing.sha256().hashString(jsonSchema + '\0' + body, StandardCharsets.UTF_8).toString();
        return MINIMAL_OBJECT_VALIDITY.getOrCompute(key, ignored -> {
            try {
                return JsonSchemaValidator.cachedLocalRefsOnlyJsonSchemaValidator(QUIET_LOGGER, jsonSchema).isValid(body, false).isEmpty();
            } catch (Exception unvalidated) {
                return false;
            }
        });
    }

    /**
     * Wraps the inline JSON Schema in a minimal OpenAPI 3.0 document so the existing parser yields the
     * typed swagger {@link Schema} the example engine expects. The schema is embedded as a parsed JSON
     * node (not string-interpolated) so any quoting inside the user's schema is preserved.
     */
    static String wrapInOpenAPIDocument(String jsonSchema) throws Exception {
        JsonNode schemaNode = OBJECT_MAPPER.readTree(jsonSchema);
        carryConst(schemaNode);

        ObjectNode root = OBJECT_MAPPER.createObjectNode();
        root.put("openapi", "3.0.0");
        ObjectNode info = root.putObject("info");
        info.put("title", "inline json schema response generation");
        info.put("version", "1.0.0");
        // an empty paths object keeps the document structurally valid
        root.putObject("paths");
        ObjectNode components = root.putObject("components");
        ObjectNode componentSchemas = components.putObject("schemas");
        componentSchemas.set(ROOT_SCHEMA_NAME, schemaNode);

        return OBJECT_MAPPER.writeValueAsString(root);
    }

    /**
     * Copies each {@code const} of the schema, in the places the OpenAPI 3.0 parser reads subschemas
     * from, into {@link ExampleBuilder#CONST_EXTENSION}, because that parser drops {@code const}.
     */
    private static void carryConst(JsonNode schema) {
        if (!(schema instanceof ObjectNode object)) {
            return;
        }
        if (object.has("const")) {
            object.set(ExampleBuilder.CONST_EXTENSION, object.get("const"));
        }
        JsonNode properties = object.get("properties");
        if (properties != null && properties.isObject()) {
            properties.forEach(JsonSchemaResponseSynthesizer::carryConst);
        }
        for (String keyword : new String[]{"items", "additionalProperties", "not", "allOf", "anyOf", "oneOf"}) {
            JsonNode subschemas = object.get(keyword);
            if (subschemas != null && subschemas.isArray()) {
                subschemas.forEach(JsonSchemaResponseSynthesizer::carryConst);
            } else {
                carryConst(subschemas);
            }
        }
    }
}
