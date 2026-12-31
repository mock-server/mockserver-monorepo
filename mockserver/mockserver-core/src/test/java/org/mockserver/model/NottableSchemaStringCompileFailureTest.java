package org.mockserver.model;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.NottableSchemaString.notSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;

/**
 * A schema that does not compile is kept rather than thrown while the matcher is built, so saving the expectation can
 * report it; matching with it is then undecided, which never matches, negated or not.
 */
public class NottableSchemaStringCompileFailureTest {

    private static final String BAD_PATTERN = "{\"type\": \"string\", \"pattern\": \"([a\"}";

    @Test
    public void shouldBuildAMatcherWhoseSchemaDoesNotCompileAndMatchNothingWithIt() {
        for (NottableSchemaString matcher : new NottableSchemaString[]{schemaString(BAD_PATTERN), notSchema(BAD_PATTERN)}) {
            for (String value : new String[]{"abc", "([a", "1", "\"abc\""}) {
                assertThat(matcher + " " + value, matcher.matches(value), is(false));
            }
        }
    }
}
