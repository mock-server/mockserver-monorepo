package org.mockserver.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.test.RetainedHeap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;

/**
 * The parses of inline JSON Schemas ({@code generateFromSchema}) are cached apart from spec loads, within a
 * budget on the schemas' total length, so many large schemas cannot fill the heap. Runs in the sequential
 * surefire phase: it reads the cache's size and measures the whole JVM's heap.
 */
public class InlineJsonSchemaParseCacheTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(InlineJsonSchemaParseCacheTest.class);
    private static final int PROPERTIES = 600;

    @Before
    @After
    public void clearCache() {
        OpenAPIParser.clearInlineJsonSchemaCache();
    }

    @Test
    public void shouldServeARepeatedInlineSchemaFromTheCache() throws Exception {
        String wrapped = JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(schema("repeated"));

        OpenAPI first = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped, LOGGER, null);
        OpenAPI second = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped, LOGGER, null);

        assertThat(second, sameInstance(first));
        assertThat(OpenAPIParser.inlineJsonSchemaCacheCharacters(), is((long) wrapped.length()));
    }

    @Test
    public void shouldKeepEverySmallSchemaWhenAsManyRotateAsTheCacheHolds() throws Exception {
        // a literal, not the constant, so lowering the cap below what the spec cache held fails this test
        int distinct = 250;
        String[] wrapped = new String[distinct];
        OpenAPI[] first = new OpenAPI[distinct];
        for (int i = 0; i < distinct; i++) {
            wrapped[i] = JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument("{\"type\":\"object\",\"properties\":{\"small" + i + "\":{\"type\":\"string\"}}}");
            first[i] = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped[i], LOGGER, null);
        }

        for (int i = 0; i < distinct; i++) {
            assertThat("schema " + i, OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped[i], LOGGER, null), sameInstance(first[i]));
        }
    }

    @Test
    public void shouldKeepNothingForAnUncachedParse() throws Exception {
        String wrapped = JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(schema("uncached"));

        OpenAPI first = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped, LOGGER, null, false);
        OpenAPI second = OpenAPIParser.buildOpenAPIForInlineJsonSchema(wrapped, LOGGER, null, false);

        assertThat(second, not(sameInstance(first)));
        assertThat(OpenAPIParser.inlineJsonSchemaCacheCharacters(), is(0L));
    }

    @Test
    public void shouldKeepSpecLoadsOutOfTheInlineSchemaCache() throws Exception {
        String spec = JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(schema("spec"));

        OpenAPI first = OpenAPIParser.buildOpenAPI(spec, LOGGER, null);
        OpenAPI second = OpenAPIParser.buildOpenAPI(spec, LOGGER, null);

        assertThat(second, sameInstance(first));
        assertThat(OpenAPIParser.inlineJsonSchemaCacheCharacters(), is(0L));
        OpenAPIParser.clearCache(spec);
    }

    @Test
    public void shouldKeepManyLargeInlineSchemasWithinTheLengthBudget() throws Exception {
        int runs = 100;
        long schemaCharacters = JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(schema("sized")).length();
        // the schemas are together several times the budget, so an unbounded cache would keep them all
        assertThat(runs * schemaCharacters, greaterThan(4 * OpenAPIParser.INLINE_JSON_SCHEMA_CACHE_CHARACTERS));
        JsonSchemaResponseSynthesizer synthesizer = new JsonSchemaResponseSynthesizer(LOGGER);
        assertThat(synthesizer.synthesizeResponse(schema("warm up")), notNullValue());

        long perRun = RetainedHeap.measureLeftBehindPerRun(run -> assertThat(synthesizer.synthesizeResponse(schema("run" + run)), notNullValue()), runs);

        assertThat(OpenAPIParser.inlineJsonSchemaCacheCharacters(), lessThanOrEqualTo(OpenAPIParser.INLINE_JSON_SCHEMA_CACHE_CHARACTERS));
        // what the full budget holds, spread over the runs, is a fraction of one schema's parse
        assertThat(perRun * runs, lessThan(16L * 1024 * 1024));
    }

    private static String schema(String prefix) {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < PROPERTIES; i++) {
            properties.append(i == 0 ? "" : ",").append('"').append(prefix).append("property").append(i).append("\":{\"type\":\"integer\"}");
        }
        return "{\"type\":\"object\",\"properties\":{" + properties + "}}";
    }
}
