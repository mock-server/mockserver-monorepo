package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.openapi.examples.models.StringExample;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.IOException;
import java.io.Writer;
import java.util.Map;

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

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final ObjectWriter EXAMPLE_WRITER =
        ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writer();

    private final MockServerLogger mockServerLogger;
    private final Configuration configuration;

    public JsonSchemaResponseSynthesizer(MockServerLogger mockServerLogger) {
        this(mockServerLogger, null);
    }

    /**
     * @param configuration whose forwardProxyBlockPrivateNetworks applies to a schema's remote $refs; null for the global properties
     */
    public JsonSchemaResponseSynthesizer(MockServerLogger mockServerLogger, Configuration configuration) {
        this.mockServerLogger = mockServerLogger;
        this.configuration = configuration;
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
     * passed to the example engine; {@code null} keeps the historic behaviour.
     */
    public String synthesizeResponse(String jsonSchema, GenerationOptions generationOptions) {
        return synthesizeResponse(jsonSchema, generationOptions, Integer.MAX_VALUE);
    }

    /**
     * As {@link #synthesizeResponse(String, GenerationOptions)}, but serialization stops once the body
     * passes {@code maxChars}, failing with a {@link JsonSchemaResponseSynthesisException} caused by a
     * {@link ResponseTooLargeException}.
     */
    public String synthesizeResponse(String jsonSchema, GenerationOptions generationOptions, int maxChars) {
        if (!isNotBlank(jsonSchema)) {
            return null;
        }
        try {
            OpenAPI openAPI = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapInOpenAPIDocument(jsonSchema), mockServerLogger, configuration);
            Map<String, Schema> schemas = openAPI.getComponents() != null ? openAPI.getComponents().getSchemas() : null;
            if (schemas == null || !schemas.containsKey(ROOT_SCHEMA_NAME)) {
                return null;
            }
            Schema<?> rootSchema = schemas.get(ROOT_SCHEMA_NAME);
            Example example = generationOptions == null
                ? ExampleBuilder.fromSchema(rootSchema, schemas, null, ExampleBuilder.Direction.RESPONSE)
                : ExampleBuilder.fromSchema(rootSchema, schemas, generationOptions, ExampleBuilder.Direction.RESPONSE, configuration);
            if (example == null) {
                return null;
            }
            BoundedWriter writer = new BoundedWriter(maxChars);
            EXAMPLE_WRITER.writeValue(writer, example instanceof StringExample stringExample ? stringExample.getValue() : example);
            return writer.toString();
        } catch (Exception | StackOverflowError throwable) {
            throw new JsonSchemaResponseSynthesisException("unable to generate a schema-valid response from the supplied JSON schema", throwable);
        }
    }

    /** Signals that a synthesized body passed the {@code maxChars} it was given. */
    public static final class ResponseTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        private ResponseTooLargeException(int maxChars) {
            super("the generated response is longer than " + maxChars + " characters");
        }
    }

    private static final class BoundedWriter extends Writer {
        private final StringBuilder buffer = new StringBuilder();
        private final int maxChars;

        private BoundedWriter(int maxChars) {
            this.maxChars = maxChars;
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            reserve(length);
            buffer.append(chars, offset, length);
        }

        @Override
        public void write(String text, int offset, int length) throws IOException {
            reserve(length);
            buffer.append(text, offset, offset + length);
        }

        @Override
        public void write(int character) throws IOException {
            reserve(1);
            buffer.append((char) character);
        }

        private void reserve(int length) throws IOException {
            if (length > maxChars - buffer.length()) {
                throw new ResponseTooLargeException(maxChars);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        @Override
        public String toString() {
            return buffer.toString();
        }
    }

    /**
     * Wraps the inline JSON Schema in a minimal OpenAPI 3.0 document so the existing parser yields the
     * typed swagger {@link Schema} the example engine expects. The schema is embedded as a parsed JSON
     * node (not string-interpolated) so any quoting inside the user's schema is preserved.
     */
    static String wrapInOpenAPIDocument(String jsonSchema) throws Exception {
        JsonNode schemaNode = OBJECT_MAPPER.readTree(jsonSchema);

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
}
