package org.mockserver.openapi;

import org.junit.Test;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;

/**
 * A cached spec or compiled schema is read for each request validated or matched against it, so a cache hit must
 * cost nothing beyond the lookup: an entry's weight is worked out once, when it is added, never on a hit.
 */
public class ParsedSchemaCacheHitCostTest {

    private static final int OPERATIONS = 100_000;
    // the least of several measurements: background work on a loaded JVM can only add bytes, never remove the
    // code's own, so the minimum is the code's cost and an injected allocation still fails every attempt
    private static final int ATTEMPTS = 3;
    // what a hit allocates, measured with C1 only; a deliberate change must update the pins with its reason
    private static final long SPEC_HIT_BYTES = 352;
    private static final long SCHEMA_HIT_BYTES = 984;
    // consumed so the compiler cannot discard the lookups being measured
    private static volatile Object sink;
    private final MockServerLogger mockServerLogger = new MockServerLogger(ParsedSchemaCacheHitCostTest.class);

    @Test
    public void shouldReadACachedSpecWithinItsPinnedAllocation() {
        assumeC1Only("what a cache hit allocates");
        String spec = FileReader.readFileFromClassPathOrPath("org/mockserver/openapi/openapi_petstore_example.json");

        long bytes = perOperation(() -> OpenAPIParser.loadOpenAPI(spec, mockServerLogger, null));

        assertThat("bytes allocated per cached spec read", bytes, lessThanOrEqualTo(SPEC_HIT_BYTES));
    }

    @Test
    public void shouldReadACachedCompiledSchemaWithinItsPinnedAllocation() {
        assumeC1Only("what a cache hit allocates");
        String schema = "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"},\"name\":{\"type\":\"string\"}},\"required\":[\"id\",\"name\"]}";

        long bytes = perOperation(() -> JsonSchemaValidator.cachedJsonSchemaValidator(mockServerLogger, schema));

        assertThat("bytes allocated per cached compiled schema read", bytes, lessThanOrEqualTo(SCHEMA_HIT_BYTES));
    }

    private static long perOperation(Supplier<Object> lookup) {
        run(lookup);
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            run(lookup);
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }

    private static void run(Supplier<Object> lookup) {
        Object last = null;
        for (int i = 0; i < OPERATIONS; i++) {
            last = lookup.get();
        }
        sink = last;
    }
}
