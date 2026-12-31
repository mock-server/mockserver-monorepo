package org.mockserver.benchmark;

import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.OpenAPIParser;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Cache hits on the two caches every OpenAPI-validated request reads, from eight threads at once: the compiled-schema
 * cache ({@link JsonSchemaValidator#cachedJsonSchemaValidator}) and the parsed-spec cache
 * ({@link OpenAPIParser#loadOpenAPI}). Both take a lock on a hit, so a single-threaded run cannot show what contention
 * costs; compare against the previous build's rows.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@Threads(8)
public class OpenApiCacheContentionBenchmark {

    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"}},\"required\":[\"id\",\"name\"]}";
    private static final String SPEC = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"pets\",\"version\":\"1\"},\"paths\":{\"/pets/{id}\":{\"get\":{\"operationId\":\"getPet\","
        + "\"parameters\":[{\"name\":\"id\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"integer\"}}],"
        + "\"responses\":{\"200\":{\"description\":\"a pet\",\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Pet\"}}}}}}}},"
        + "\"components\":{\"schemas\":{\"Pet\":" + SCHEMA + "}}}";

    private final MockServerLogger logger = new MockServerLogger();

    @Setup(Level.Trial)
    public void setup() {
        JsonSchemaValidator.cachedJsonSchemaValidator(logger, SCHEMA);
        OpenAPIParser.loadOpenAPI(SPEC, logger, null);
    }

    @Benchmark
    public Object cachedJsonSchemaValidatorHit() {
        return JsonSchemaValidator.cachedJsonSchemaValidator(logger, SCHEMA);
    }

    @Benchmark
    public Object loadOpenAPIHit() {
        return OpenAPIParser.loadOpenAPI(SPEC, logger, null);
    }
}
