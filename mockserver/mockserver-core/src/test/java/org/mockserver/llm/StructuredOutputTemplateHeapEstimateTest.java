package org.mockserver.llm;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.cache.WeightedLRUCache;
import org.mockserver.openapi.OpenAPIParser;
import org.mockserver.test.RetainedHeap;

import java.lang.reflect.Field;
import java.util.function.IntFunction;

/**
 * {@link StructuredOutputTemplate#estimatedHeapSize()} is charged to an expectation's heap budget, so it
 * must not fall below what a template really retains, whatever the shape of its skeleton.
 * <p>
 * Measures a used-heap delta, so it is registered in the sequential phase of {@code mockserver-core/pom.xml}.
 */
public class StructuredOutputTemplateHeapEstimateTest {

    private static final String ANSWER = "\"answer\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":100}";

    @Before
    @After
    public void clearCaches() {
        StructuredOutputTemplate.clearCache();
        // synthesizing a skeleton caches the parsed schema, which is shared and not part of the template
        try {
            Field cache = OpenAPIParser.class.getDeclaredField("openAPILRUCache");
            cache.setAccessible(true);
            ((WeightedLRUCache<?, ?>) cache.get(null)).deleteIf(key -> true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void shouldCoverATemplateWithManyTinyFields() {
        assertEstimateCovers("many tiny fields", 60, copy -> {
            StringBuilder properties = new StringBuilder(ANSWER);
            StringBuilder required = new StringBuilder("\"answer\"");
            for (int field = 0; field < 600; field++) {
                String name = "k" + copy + "_" + field;
                properties.append(",\"").append(name).append("\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":9}");
                required.append(",\"").append(name).append('"');
            }
            return "{\"type\":\"object\",\"properties\":{" + properties + "},\"required\":[" + required + "]}";
        });
    }

    @Test
    public void shouldCoverATemplateWithDeepNesting() {
        assertEstimateCovers("deep nesting", 600, copy -> {
            String schema = "{\"type\":\"object\",\"properties\":{" + ANSWER + "},\"required\":[\"answer\"]}";
            for (int depth = 0; depth < 30; depth++) {
                String name = "n" + copy + "_" + depth;
                schema = "{\"type\":\"object\",\"properties\":{\"" + name + "\":" + schema + "},\"required\":[\"" + name + "\"]}";
            }
            return schema;
        });
    }

    private void assertEstimateCovers(String shape, int copies, IntFunction<String> schemaForCopy) {
        // built and estimated once first, so one-off class loading and caches are not measured
        StructuredOutputTemplate.forSchema(schemaForCopy.apply(-1), null).estimatedHeapSize();
        clearCaches();
        long[] totalEstimate = new long[1];
        long measured = RetainedHeap.measurePerInstance(copy -> {
            StructuredOutputTemplate template = StructuredOutputTemplate.forSchema(schemaForCopy.apply(copy), null);
            totalEstimate[0] += template.estimatedHeapSize();
            // the build caches would otherwise be measured along with the template
            clearCaches();
            return template;
        }, copies);
        RetainedHeap.assertEstimateCovers(shape, totalEstimate[0] / copies, measured, 1.0);
    }
}
