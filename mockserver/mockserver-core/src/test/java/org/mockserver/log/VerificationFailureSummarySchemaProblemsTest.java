package org.mockserver.log;

import org.junit.Test;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * How the verification summary names the schema problems behind a differing field: each kind at its location, never
 * a value.
 */
public class VerificationFailureSummarySchemaProblemsTest {

    private static SchemaProblem problem(SchemaProblem.Kind kind, String location) {
        return SchemaProblem.problem(kind, "found \"value-never-shown\"").location(location).found("\"value-never-shown\"").build();
    }

    @Test
    public void namesEachProblemsKindAtItsLocation() {
        assertThat(VerificationFailureSummary.withSchemaProblems("body", List.of(problem(SchemaProblem.Kind.TYPE, "$.id"), problem(SchemaProblem.Kind.NOT_ALLOWED, "$.extra"))),
            is("body (type@$.id, not_allowed@$.extra)"));
    }

    @Test
    public void namesOnlyTheKindOfAProblemWithNoLocation() {
        assertThat(VerificationFailureSummary.withSchemaProblems("body", List.of(problem(SchemaProblem.Kind.UNDECIDED, null))), is("body (undecided)"));
    }

    @Test
    public void leavesAFieldWithNoSchemaProblemsAsItsName() {
        assertThat(VerificationFailureSummary.withSchemaProblems("path", Collections.emptyList()), is("path"));
    }

    @Test
    public void countsTheProblemsPastTheFirstThree() {
        List<SchemaProblem> problems = List.of(problem(SchemaProblem.Kind.TYPE, "$.a"), problem(SchemaProblem.Kind.TYPE, "$.b"),
            problem(SchemaProblem.Kind.TYPE, "$.c"), problem(SchemaProblem.Kind.TYPE, "$.d"), problem(SchemaProblem.Kind.TYPE, "$.e"));

        assertThat(VerificationFailureSummary.withSchemaProblems("body", problems), is("body (type@$.a, type@$.b, type@$.c, 2 more)"));
    }

    @Test
    public void saysAFullListOfProblemsMayStandForMore() {
        List<SchemaProblem> problems = new ArrayList<>();
        for (int i = 0; i < SchemaProblemReport.MAX_PROBLEMS_SHOWN; i++) {
            problems.add(problem(SchemaProblem.Kind.TYPE, "$.p" + i));
        }

        assertThat(VerificationFailureSummary.withSchemaProblems("body", problems), is("body (type@$.p0, type@$.p1, type@$.p2, 22+ more)"));
        assertThat(VerificationFailureSummary.withSchemaProblems("body", problems.subList(0, SchemaProblemReport.MAX_PROBLEMS_SHOWN - 1)),
            is("body (type@$.p0, type@$.p1, type@$.p2, 21 more)"));
    }

    @Test
    public void shortensALongLocationOnOneLine() {
        String location = "$." + "x".repeat(300) + "\nnext";

        String named = VerificationFailureSummary.withSchemaProblems("body", List.of(problem(SchemaProblem.Kind.TYPE, location)));

        assertThat(named, is("body (type@$." + "x".repeat(78) + "...)"));
    }
}
