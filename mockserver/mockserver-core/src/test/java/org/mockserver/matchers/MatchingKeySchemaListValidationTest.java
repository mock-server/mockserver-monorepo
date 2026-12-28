package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.KeyMatchStyle;
import org.mockserver.model.Parameter;
import org.mockserver.model.Parameters;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;

/**
 * With {@link KeyMatchStyle#MATCHING_KEY}, as OpenAPI parameters use, an array schema is validated against a key's
 * whole list of values once, not once per value, so the number of validations does not grow with the values.
 */
public class MatchingKeySchemaListValidationTest {

    private static final String ARRAY_SCHEMA = "{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[\"0\",\"1\",\"2\",\"3\"]}}";
    private static final HttpRequestMatcher MATCHER = new MatcherBuilder(Configuration.configuration(), new MockServerLogger()).transformsToMatcher(
        request("/p").withQueryStringParameters(new Parameters(Parameter.param(string("tags"), schemaString(ARRAY_SCHEMA))).withKeyMatchStyle(KeyMatchStyle.MATCHING_KEY))
    );

    @Test
    public void shouldValidateTheWholeListOnceWhateverTheNumberOfValues() {
        for (int values : new int[]{1, 10, 1_000, 4_000}) {
            HttpRequest matching = withValues(values, "1");
            CountingContext context = new CountingContext(matching);

            assertThat(MATCHER.matches(context, matching), is(true));
            assertThat(MATCHER.matches(null, matching), is(true));
            assertThat("validations for " + values + " values", context.validations, lessThanOrEqualTo(1));
        }
    }

    @Test
    public void shouldStillFailWhenAValueIsNotAllowed() {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            values.add(i == 500 ? "9" : "1");
        }
        HttpRequest request = request("/p").withQueryStringParameter(Parameter.param("tags", values));

        assertThat(MATCHER.matches(new CountingContext(request), request), is(false));
        assertThat(MATCHER.matches(null, request), is(false));
    }

    private static HttpRequest withValues(int count, String value) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(value);
        }
        return request("/p").withQueryStringParameter(Parameter.param("tags", values));
    }

    /**
     * Counts the schema validations that ask whether to build a report, one per validation given a context.
     */
    private static final class CountingContext extends MatchDifference {

        private int validations;

        private CountingContext(HttpRequest request) {
            super(true, request);
        }

        @Override
        public boolean recordsValidationText(MockServerLogger mockServerLogger) {
            validations++;
            return super.recordsValidationText(mockServerLogger);
        }
    }
}
