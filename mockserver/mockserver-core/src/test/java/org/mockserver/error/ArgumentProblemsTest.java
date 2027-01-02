package org.mockserver.error;

import org.junit.Test;
import org.mockserver.validator.SchemaProblem;

import java.util.Arrays;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

public class ArgumentProblemsTest {

    @Test
    public void shouldLocateAQuotedArgument() {
        SchemaProblem problem = ArgumentProblems.problem("'limit' must be between 1 and 500", null);

        assertThat(problem.getLocation(), is("$.limit"));
        assertThat(problem.getPointer(), is("/limit"));
        assertThat(problem.getMessage(), is("must be between 1 and 500"));
        assertThat(problem.getKind(), is(SchemaProblem.Kind.RANGE));
    }

    @Test
    public void shouldLocateAJsonPathAndABarePath() {
        assertThat(ArgumentProblems.problem("$.expectedTools[0].name is required", null).getLocation(), is("$.expectedTools[0].name"));
        assertThat(ArgumentProblems.problem("$.expectedTools[0].name is required", null).getKind(), is(SchemaProblem.Kind.REQUIRED));
        assertThat(ArgumentProblems.problem("turns[].response must be an object", null).getLocation(), is("$.turns[*].response"));
    }

    @Test
    public void shouldQuoteANameThatIsNotAnIdentifier() {
        assertThat(ArgumentProblems.problem("'headers.Content-Type' must not be blank", null).getLocation(), is("$.headers['Content-Type']"));
    }

    @Test
    public void shouldKeepTheWholeMessageWhenItIsAboutTwoArguments() {
        SchemaProblem problem = ArgumentProblems.problem("'atLeast' and 'atMost' must not both be zero", null);

        assertThat(problem.getLocation(), is("$.atLeast"));
        assertThat(problem.getMessage(), is("'atLeast' and 'atMost' must not both be zero"));
    }

    @Test
    public void shouldLocateAnUnknownFieldWithTheClosestName() {
        SchemaProblem top = ArgumentProblems.problem("unknown field 'maxToolCals': did you mean 'maxToolCalls'? The fields are maxToolCalls, run", null);
        SchemaProblem nested = ArgumentProblems.problem("$.run has unknown field 'nmae'; it takes source, name and value", null);

        assertThat(top.getLocation(), is("$.maxToolCals"));
        assertThat(top.getKind(), is(SchemaProblem.Kind.NOT_ALLOWED));
        assertThat(top.getFound(), is("maxToolCals"));
        assertThat(top.getHint(), is("did you mean 'maxToolCalls'?"));
        assertThat(nested.getLocation(), is("$.run.nmae"));
        assertThat(nested.getHint(), is(nullValue()));
    }

    @Test
    public void shouldLocateAnArgumentNamedLaterInTheMessage() {
        SchemaProblem problem = ArgumentProblems.problem("give either 'path' or 'expectationId'", Arrays.asList("expectationId", "path"));

        assertThat(problem.getLocation(), is("$.path"));
    }

    @Test
    public void shouldLeaveAMessageWithNoArgumentUnlocated() {
        assertThat(ArgumentProblems.problem("no recorded requests yet", Arrays.asList("limit")).getLocation(), is(nullValue()));
    }

    @Test
    public void shouldMoveAProblemUnderTheArgumentThatHeldTheDocument() {
        SchemaProblem moved = ArgumentProblems.under("expectation", ArgumentProblems.problemAt("$.httpRequest.path", "is required"));

        assertThat(moved.getLocation(), is("$.expectation.httpRequest.path"));
        assertThat(moved.getPointer(), is("/expectation/httpRequest/path"));
        assertThat(ArgumentProblems.under("expectation", ArgumentProblems.problemAt("$", "must be an object")).getLocation(), is("$.expectation"));
    }
}
