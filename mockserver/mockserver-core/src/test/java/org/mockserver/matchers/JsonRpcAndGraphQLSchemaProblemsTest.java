package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;

/**
 * A JSON-RPC {@code params} or GraphQL {@code variables} schema failure records its problems, one per location, and
 * the schema abbreviated, as a JSON Schema body failure does, without repeating the schema or the params or variables.
 */
public class JsonRpcAndGraphQLSchemaProblemsTest {

    private static final MockServerLogger LOGGER = new MockServerLogger();
    private static final String SCHEMA = "{\"type\":\"object\",\"description\":\"" + "d".repeat(300) + "-SCHEMA-END\","
        + "\"properties\":{\"id\":{\"type\":\"integer\"}}}";
    private static final String VALUES = "{\"id\":\"abc\",\"other\":\"OTHER-VALUE-NOT-REPEATED\"}";
    private static final String BROKEN_REF_SCHEMA = "{\"$ref\":\"#/definitions/missing\"}";

    @Test
    public void jsonRpcParamsFailureRecordsItsProblemsAndAnAbbreviatedSchema() {
        MatchDifference context = body(new MatchDifference(true, request()));

        boolean matches = new JsonRpcMatcher(LOGGER, "m", SCHEMA).matches(context, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"m\",\"params\":" + VALUES + "}");

        assertThat(matches, is(false));
        assertTypeProblemAtIdWithAbbreviatedSchema(context);
    }

    @Test
    public void graphQLVariablesFailureRecordsItsProblemsAndAnAbbreviatedSchema() {
        MatchDifference context = body(new MatchDifference(true, request()));

        boolean matches = new GraphQLMatcher(LOGGER, "query { a }", null, SCHEMA).matches(context, "{\"query\":\"query { a }\",\"variables\":" + VALUES + "}");

        assertThat(matches, is(false));
        assertTypeProblemAtIdWithAbbreviatedSchema(context);
    }

    @Test
    public void jsonRpcParamsSchemaThatCannotBeCheckedRecordsAnUndecidedProblem() {
        MatchDifference context = body(new MatchDifference(true, request()));

        boolean matches = new JsonRpcMatcher(LOGGER, "m", BROKEN_REF_SCHEMA).matches(context, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"m\",\"params\":" + VALUES + "}");

        assertThat(matches, is(false));
        List<SchemaProblem> problems = context.getSchemaProblems(MatchDifference.Field.BODY);
        assertThat(problems.toString(), problems.size(), is(1));
        assertThat(problems.get(0).getKind(), is(SchemaProblem.Kind.UNDECIDED));
        assertThat(schemaDifference(context), not(containsString("OTHER-VALUE-NOT-REPEATED")));
    }

    @Test
    public void graphQLVariablesSchemaThatCannotBeCheckedRecordsAnUndecidedProblem() {
        MatchDifference context = body(new MatchDifference(true, request()));

        boolean matches = new GraphQLMatcher(LOGGER, "query { a }", null, BROKEN_REF_SCHEMA).matches(context, "{\"query\":\"query { a }\",\"variables\":" + VALUES + "}");

        assertThat(matches, is(false));
        List<SchemaProblem> problems = context.getSchemaProblems(MatchDifference.Field.BODY);
        assertThat(problems.toString(), problems.size(), is(1));
        assertThat(problems.get(0).getKind(), is(SchemaProblem.Kind.UNDECIDED));
        assertThat(schemaDifference(context), not(containsString("OTHER-VALUE-NOT-REPEATED")));
    }

    private static void assertTypeProblemAtIdWithAbbreviatedSchema(MatchDifference context) {
        List<SchemaProblem> problems = context.getSchemaProblems(MatchDifference.Field.BODY);
        assertThat(problems.toString(), problems.size(), is(1));
        assertThat(problems.get(0).getKind(), is(SchemaProblem.Kind.TYPE));
        assertThat(problems.get(0).getLocation(), is("$.id"));
        String differences = schemaDifference(context);
        assertThat(differences, containsString("$.id: expected an integer, found \"abc\""));
        assertThat(differences, containsString("characters)"));
        assertThat(differences, not(containsString("SCHEMA-END")));
        assertThat(differences, not(containsString("OTHER-VALUE-NOT-REPEATED")));
    }

    private static String schemaDifference(MatchDifference context) {
        for (String difference : context.getDifferences(MatchDifference.Field.BODY)) {
            if (difference.contains("schema validation")) {
                return difference;
            }
        }
        throw new AssertionError("no schema difference in " + context.getDifferences(MatchDifference.Field.BODY));
    }

    private static MatchDifference body(MatchDifference context) {
        context.currentField(MatchDifference.Field.BODY);
        return context;
    }
}
