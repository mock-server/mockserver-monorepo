package org.mockserver.mock;

import org.junit.Test;
import org.mockserver.testing.AllocationMeasurement;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;

/**
 * Checking a schema when an expectation is saved costs memory in proportion to the schema's size, not to its size times
 * its depth: a deep schema allocates about as much as a shallow one with as many parts.
 */
public class ExpectationSchemaCheckDepthCostTest {

    private static final int LEAVES = 20_000;

    // depth nested objects, each named with 80 characters, holding LEAVES properties at the bottom
    private static String schema(int depth, int leaves, String salt) {
        String name = "n".repeat(74) + salt;
        StringBuilder schema = new StringBuilder();
        for (int level = 0; level < depth; level++) {
            schema.append("{\"type\": \"object\", \"properties\": {\"").append(name).append(level).append("\": ");
        }
        schema.append("{\"type\": \"object\", \"properties\": {");
        for (int leaf = 0; leaf < leaves; leaf++) {
            schema.append(leaf > 0 ? ", " : "").append('"').append(name).append('l').append(leaf).append("\": {\"type\": \"string\"}");
        }
        schema.append("}}");
        schema.append("}}".repeat(depth));
        return schema.toString();
    }

    private static long allocatedToCheck(String schema) {
        Expectation expectation = new Expectation(request("/a").withBody(jsonSchema(schema))).withId("deep");
        long before = AllocationMeasurement.allocatedBytes();
        ExpectationSchemaCheck.check(null, expectation);
        return AllocationMeasurement.allocatedBytes() - before;
    }

    @Test(timeout = 60_000)
    public void shouldAllocateAboutAsMuchForADeepSchemaAsForAShallowOneWithAsManyParts() {
        // the first check loads the meta-schemas
        allocatedToCheck(schema(2, 10, "w"));

        long shallow = allocatedToCheck(schema(20, LEAVES, "s"));
        long deep = allocatedToCheck(schema(200, LEAVES, "d"));

        // a location built per part of the schema made the deep one cost about seven times as much
        assertThat("shallow " + shallow + " bytes, deep " + deep + " bytes", (double) deep / shallow, lessThan(2.0));
    }
}
