package org.mockserver.cache;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

public class RetainedSizeTest {

    @Test
    public void shouldWalkThePackagesOfTheParsedModelsCachesKeep() {
        assertThat(RetainedSize.WALKED_PACKAGES, contains("io.swagger.", "com.fasterxml.jackson.databind.node.", "tools.jackson.databind.node.", "com.networknt.schema.", "org.mockserver.openapi."));
    }

    @Test
    public void shouldNameThePackageAboveAClass() {
        assertThat(RetainedSize.packageAbove(io.swagger.v3.oas.models.OpenAPI.class, 3), is("io.swagger."));
        assertThat(RetainedSize.packageAbove(RetainedSize.class, 0), is("org.mockserver.cache."));
    }

    @Test
    public void shouldCountAJackson3TreeFromItsContents() {
        tools.jackson.databind.node.ObjectNode tree = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (int field = 0; field < 1_000; field++) {
            tree.put("field" + field, "a value of some length " + field);
        }

        // then: each field's name and value are counted, not the tree as one object
        assertThat(RetainedSize.estimate(Long.MAX_VALUE, tree), greaterThan(1_000L * 80));
    }

    @Test
    public void shouldCountAJackson2TreeFromItsContents() {
        com.fasterxml.jackson.databind.node.ObjectNode tree = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (int field = 0; field < 1_000; field++) {
            tree.put("field" + field, "a value of some length " + field);
        }

        assertThat(RetainedSize.estimate(Long.MAX_VALUE, tree), greaterThan(1_000L * 80));
    }
}
