package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.BoundedValidationErrors;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS;

/**
 * The validator reports of one JSON-RPC batch, and of the diagnostic contexts that share a budget, keep at most about
 * {@code maxJsonSchemaErrorCharacters} of text between them; a plain context keeps every report, as before. Reads only
 * the default limit, so it is parallel-safe.
 */
public class MatchDifferenceValidationReportLimitTest {

    private static final String SCHEMA = schemaWithAllowedValues(20);
    private static final MockServerLogger LOGGER = new MockServerLogger();

    @Test
    public void shouldKeepTheReportsOfEveryRequestInABatchWithinOneLimit() {
        // a report lists at most 25 problems, so it takes many requests, each with long problem lines, to far exceed the limit
        int requests = 600;
        String params = listOf(30);
        StringBuilder batch = new StringBuilder("[");
        for (int i = 0; i < requests; i++) {
            batch.append(i == 0 ? "" : ",").append("{\"jsonrpc\":\"2.0\",\"id\":").append(i).append(",\"method\":\"m\",\"params\":").append(params).append('}');
        }
        String body = batch.append(']').toString();
        String single = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"m\",\"params\":" + params + "}";
        JsonRpcMatcher matcher = new JsonRpcMatcher(LOGGER, "m", schemaWithAllowedValues(11, "x".repeat(20)));

        MatchDifference one = body(new MatchDifference(true, request()));
        assertThat(matcher.matches(one, single), is(false));
        MatchDifference all = body(new MatchDifference(true, request()));
        assertThat(matcher.matches(all, body), is(false));

        long oneReport = characters(one);
        assertThat(oneReport * requests, greaterThan(3L * DEFAULT_MAX_ERROR_CHARACTERS));
        assertThat(characters(all), lessThan(2L * DEFAULT_MAX_ERROR_CHARACTERS));
        List<String> differences = all.getDifferences(MatchDifference.Field.BODY);
        assertThat(differences.get(differences.size() - 2), containsString(" errors not shown, raise maxJsonSchemaErrorCharacters"));
    }

    @Test
    public void shouldShareOneBudgetBetweenDiagnosticContexts() {
        JsonSchemaMatcher matcher = new JsonSchemaMatcher(LOGGER, SCHEMA);
        String invalid = listOf(3_000);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

        MatchDifference first = body(new ValidationReportLimitedMatchDifference(true, request(), budget));
        MatchDifference second = body(new ValidationReportLimitedMatchDifference(true, request(), budget));
        MatchDifference separate = body(new MatchDifference(true, request()));
        // each report is short, so the first context uses the budget up over many failures
        for (int i = 0; i < 2_000 && budget.keeps(0); i++) {
            matcher.matches(first, invalid);
        }
        matcher.matches(second, invalid);
        matcher.matches(separate, invalid);

        assertThat(last(first), containsString("expected one of "));
        assertThat(last(second), not(containsString("expected one of ")));
        assertThat(last(second), containsString("3000 errors not shown, raise maxJsonSchemaErrorCharacters"));
        assertThat(last(separate), containsString("expected one of "));
    }

    @Test
    public void shouldCountTheReportsOfANestedDiagnosticContextAgainstItsParent() {
        JsonSchemaMatcher matcher = new JsonSchemaMatcher(LOGGER, SCHEMA);
        String invalid = listOf(3_000);
        BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();
        MatchDifference parent = body(new ValidationReportLimitedMatchDifference(true, request(), budget));
        MatchDifference nested = body(parent.nestedContext(true, request()));
        MatchDifference plainNested = body(new MatchDifference(true, request()).nestedContext(true, request()));

        for (int i = 0; i < 2_000 && budget.keeps(0); i++) {
            matcher.matches(nested, invalid);
        }
        matcher.matches(parent, invalid);
        matcher.matches(plainNested, invalid);

        assertThat(last(nested), containsString("expected one of "));
        assertThat(last(parent), containsString("3000 errors not shown"));
        assertThat(last(plainNested), containsString("expected one of "));
    }

    private static MatchDifference body(MatchDifference context) {
        context.currentField(MatchDifference.Field.BODY);
        return context;
    }

    private static long characters(MatchDifference context) {
        long characters = 0;
        for (Map.Entry<MatchDifference.Field, List<String>> differences : context.getAllDifferences().entrySet()) {
            for (String difference : differences.getValue()) {
                characters += difference.length();
            }
        }
        return characters;
    }

    private static String last(MatchDifference context) {
        List<String> differences = context.getDifferences(MatchDifference.Field.BODY);
        return differences.get(differences.size() - 1);
    }

    private static String schemaWithAllowedValues(int enumValues) {
        return schemaWithAllowedValues(enumValues, "xxxxxxxxxx");
    }

    private static String schemaWithAllowedValues(int enumValues, String padding) {
        StringBuilder schema = new StringBuilder("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[");
        for (int i = 0; i < enumValues; i++) {
            schema.append(i == 0 ? "" : ",").append("\"e").append(i).append(padding).append('"');
        }
        return schema.append("]}}").toString();
    }

    private static String listOf(int items) {
        return listOf(items, "z");
    }

    private static String listOf(int items, String item) {
        StringBuilder payload = new StringBuilder("[");
        for (int i = 0; i < items; i++) {
            payload.append(i == 0 ? "" : ",").append('"').append(item).append('"');
        }
        return payload.append(']').toString();
    }
}
