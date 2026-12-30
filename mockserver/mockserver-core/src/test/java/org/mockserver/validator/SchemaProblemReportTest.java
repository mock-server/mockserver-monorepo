package org.mockserver.validator;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.SchemaProblem.Kind.ANY_OF;
import static org.mockserver.validator.SchemaProblem.Kind.NOT_JSON;
import static org.mockserver.validator.SchemaProblem.Kind.OTHER;
import static org.mockserver.validator.SchemaProblem.Kind.REQUIRED;
import static org.mockserver.validator.SchemaProblem.Kind.TYPE;
import static org.mockserver.validator.SchemaProblem.problem;

public class SchemaProblemReportTest {

    @Test
    public void shouldBeEmptyWhenValid() {
        assertThat(SchemaProblemReport.valid().isValid(), is(true));
        assertThat(SchemaProblemReport.valid().text(), is(""));
        assertThat(SchemaProblemReport.valid().text("footer"), is(""));
        assertThat(SchemaProblemReport.of(Collections.emptyList(), 0, 10).isValid(), is(true));
    }

    @Test
    public void shouldRenderOneProblemInTheEnvelope() {
        SchemaProblemReport report = SchemaProblemReport.of(problem(TYPE, "expected an integer, found \"abc\"").location("$.id").build());

        assertThat(report.isValid(), is(false));
        assertThat(report.text(), is("1 error:" + NEW_LINE + " - $.id: expected an integer, found \"abc\""));
        assertThat(report.text("footer"), is("1 error:" + NEW_LINE + " - $.id: expected an integer, found \"abc\"" + NEW_LINE + NEW_LINE + "footer"));
    }

    @Test
    public void shouldRenderAProblemWithoutALocationBranchAndHint() {
        SchemaProblem problem = problem(REQUIRED, "required field is missing").location("$.card").branch("alternative 1 of 2", 0).hint("add it").build();

        assertThat(problem.line(), is("$.card: required field is missing (alternative 1 of 2); add it"));
        assertThat(problem(NOT_JSON, "not valid JSON").build().line(), is("not valid JSON"));
    }

    @Test
    public void shouldListEachRepeatedProblemOnce() {
        SchemaProblem required = problem(REQUIRED, "required field is missing").location("$.id").build();

        SchemaProblemReport report = SchemaProblemReport.of(Arrays.asList(required, required.toBuilder().build()), 0, 1_000);

        assertThat(report.getErrorCount(), is(1L));
        assertThat(report.text(), is("1 error:" + NEW_LINE + " - $.id: required field is missing"));
    }

    @Test
    public void shouldOrderByLocationWithSummariesFirstAndNoLocationLast() {
        List<SchemaProblem> problems = Arrays.asList(
            problem(OTHER, "a hint for the whole document").build(),
            problem(REQUIRED, "required field is missing").location("$.pay.iban").branch("alternative 2 of 2", 1).build(),
            problem(TYPE, "expected a string, found 1").location("$.pay").branch("alternative 2 of 2", 1).build(),
            problem(TYPE, "expected an integer, found \"a\"").location("$.pay").branch("alternative 1 of 2", 0).build(),
            problem(ANY_OF, "must match at least one of 2 alternatives, matched none").location("$.pay").build(),
            problem(TYPE, "expected a string, found 1").location("$.age").build()
        );

        assertThat(SchemaProblemReport.of(problems, 0, 1_000).text(), is("6 errors:" + NEW_LINE +
            " - $.age: expected a string, found 1" + NEW_LINE +
            " - $.pay: must match at least one of 2 alternatives, matched none" + NEW_LINE +
            " - $.pay: expected an integer, found \"a\" (alternative 1 of 2)" + NEW_LINE +
            " - $.pay: expected a string, found 1 (alternative 2 of 2)" + NEW_LINE +
            " - $.pay.iban: required field is missing (alternative 2 of 2)" + NEW_LINE +
            " - a hint for the whole document"));
    }

    @Test
    public void shouldOrderArrayIndexesByValue() {
        List<SchemaProblem> problems = Arrays.asList(
            problem(TYPE, "expected a string, found 10").location("$[10]").build(),
            problem(TYPE, "expected a string, found 9").location("$[9]").build(),
            problem(TYPE, "expected a string, found 1").location("$.a[1].b").build(),
            problem(TYPE, "expected a string, found 0").location("$.a[01].a").build()
        );

        assertThat(SchemaProblemReport.of(problems, 0, 1_000).text(), is("4 errors:" + NEW_LINE +
            " - $.a[01].a: expected a string, found 0" + NEW_LINE +
            " - $.a[1].b: expected a string, found 1" + NEW_LINE +
            " - $[9]: expected a string, found 9" + NEW_LINE +
            " - $[10]: expected a string, found 10"));
    }

    @Test
    public void shouldShowAtMostTheDisplayLimitAndCountTheRest() {
        List<SchemaProblem> problems = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            problems.add(problem(TYPE, "expected a string, found " + i).location("$[" + (1000 + i) + "]").build());
        }

        SchemaProblemReport report = SchemaProblemReport.of(problems, 0, 1_000_000);
        String text = report.text();

        assertThat(report.getProblems().size(), is(SchemaProblemReport.MAX_PROBLEMS_SHOWN));
        assertThat(report.getErrorCount(), is(100L));
        assertThat(text, startsWith("100 errors:" + NEW_LINE + " - $[1000]: expected a string, found 0" + NEW_LINE));
        assertThat(text, endsWith(NEW_LINE + " - $[1024]: expected a string, found 24" + NEW_LINE + " - 75 more errors not shown"));
        assertThat(text.split(NEW_LINE).length, is(SchemaProblemReport.MAX_PROBLEMS_SHOWN + 2));
    }

    @Test
    public void shouldSayHowToSeeProblemsLeftOutByTheCharacterLimit() {
        SchemaProblemReport report = SchemaProblemReport.of(Collections.singletonList(problem(TYPE, "expected a string, found 1").location("$[0]").build()), 2, 1);

        assertThat(report.text(), is("3 errors:" + NEW_LINE +
            " - $[0]: expected a string, found 1" + NEW_LINE +
            " - 2 more errors not shown, raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above 1 to show more"));
        assertThat(SchemaProblemReport.of(Collections.emptyList(), 1, 1).text(), is("1 error:" + NEW_LINE +
            " - 1 error not shown, raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above 1 to show more"));
    }

    @Test
    public void shouldLocateProblemsUnderARequestKey() {
        SchemaProblemReport report = SchemaProblemReport.of(Arrays.asList(
            problem(TYPE, "expected an integer, found \"zero\"").location("$").build(),
            problem(TYPE, "expected a string, found 1").location("$.a[0]").build(),
            problem(NOT_JSON, "not valid JSON").build()
        ), 0, 1_000).under("X-Count");

        assertThat(report.text(), is("3 errors:" + NEW_LINE +
            " - X-Count: expected an integer, found \"zero\"" + NEW_LINE +
            " - X-Count.a[0]: expected a string, found 1" + NEW_LINE +
            " - X-Count: not valid JSON"));
    }

    @Test
    public void shouldGiveTheTextOfAReportThatWasNotBuilt() {
        SchemaProblemReport report = SchemaProblemReport.notReported("validation errors not reported");

        assertThat(report.isValid(), is(false));
        assertThat(report.text(), is("validation errors not reported"));
    }
}
