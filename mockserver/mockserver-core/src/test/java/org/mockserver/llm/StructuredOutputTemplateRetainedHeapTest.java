package org.mockserver.llm;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.test.RetainedHeap;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.Assert.assertThrows;

/**
 * Building an outputSchema template must leave nothing in a cache shared across expectations: the template
 * keeps its own bounded cache, and a schema that is rejected keeps nothing at all. Each schema here parses
 * to several hundred kilobytes, so a copy left behind in any shared cache shows up clearly.
 * Runs in the sequential surefire phase, because {@link RetainedHeap} measures the whole JVM's heap.
 */
public class StructuredOutputTemplateRetainedHeapTest {

    private static final int PROPERTIES = 600;
    private static final int RUNS = 50;
    private static final long ALMOST_NOTHING = 100 * 1024;

    @Before
    public void warmUp() {
        // loads the classes and static state the first build initialises, so they are not counted
        StructuredOutputTemplate.forSchema(acceptedSchema(-1), null);
        assertThrows(IllegalArgumentException.class, () -> StructuredOutputTemplate.forSchema(rejectedSchema(-1), null));
        StructuredOutputTemplate.clearCache();
    }

    @After
    public void clearTemplateCache() {
        StructuredOutputTemplate.clearCache();
    }

    @Test
    public void shouldLeaveAlmostNothingBehindWhenABuiltTemplateIsDropped() {
        long perBuild = RetainedHeap.measureLeftBehindPerRun(run -> {
            assertThat(StructuredOutputTemplate.forSchema(acceptedSchema(run), null), notNullValue());
            StructuredOutputTemplate.clearCache();
        }, RUNS);

        assertThat(perBuild, lessThan(ALMOST_NOTHING));
    }

    @Test
    public void shouldLeaveAlmostNothingBehindWhenATemplateIsRejected() {
        long perBuild = RetainedHeap.measureLeftBehindPerRun(run -> {
            String message = assertThrows(IllegalArgumentException.class,
                () -> StructuredOutputTemplate.forSchema(rejectedSchema(run), null)).getMessage();
            assertThat(message, containsString("no string field"));
        }, RUNS);

        assertThat(perBuild, lessThan(ALMOST_NOTHING));
    }

    /** {@code PROPERTIES} integers named for {@code run}, so each run's schema is distinct, and one paddable string. */
    private static String acceptedSchema(int run) {
        return schema(run, ",\"text\":{\"type\":\"string\",\"minLength\":1,\"maxLength\":2000}", ",\"text\"");
    }

    /** The same integers with no string field, which is rejected after the schema has been parsed. */
    private static String rejectedSchema(int run) {
        return schema(run, "", "");
    }

    private static String schema(int run, String extraProperty, String extraRequired) {
        StringBuilder properties = new StringBuilder();
        StringBuilder required = new StringBuilder();
        for (int i = 0; i < PROPERTIES; i++) {
            String name = "run" + run + "property" + i;
            properties.append(i == 0 ? "" : ",").append('"').append(name).append("\":{\"type\":\"integer\"}");
            required.append(i == 0 ? "" : ",").append('"').append(name).append('"');
        }
        return "{\"type\":\"object\",\"properties\":{" + properties + extraProperty + "},"
            + "\"required\":[" + required + extraRequired + "],\"additionalProperties\":false}";
    }
}
