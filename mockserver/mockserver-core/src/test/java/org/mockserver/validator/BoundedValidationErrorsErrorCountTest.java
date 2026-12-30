package org.mockserver.validator;

import org.junit.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;

/**
 * How a validation report's leading "N error:" or "N errors:" is read, for the count of errors a report holds and
 * for the line saying they were not shown.
 */
public class BoundedValidationErrorsErrorCountTest {

    private final BoundedValidationErrors.Budget budget = new BoundedValidationErrors.Budget();

    @Test
    public void shouldReadTheLeadingErrorCount() {
        assertThat(BoundedValidationErrors.Budget.errorCount("1 error:\n - a"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount("12 errors:\n - a"), is(12L));
        assertThat(BoundedValidationErrors.Budget.errorCount("9223372036854775807 errors:"), is(Long.MAX_VALUE));
    }

    @Test
    public void shouldCountOneErrorWithoutALeadingErrorCount() {
        assertThat(BoundedValidationErrors.Budget.errorCount("3 errors"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount("3 errorss:"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount("3 error :"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount("errors:"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount(" 3 errors:"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount("１ error:"), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount(""), is(1L));
        assertThat(BoundedValidationErrors.Budget.errorCount(null), is(1L));
    }

    @Test
    public void shouldCountOneErrorWhenTheCountOverflows() {
        assertThat(BoundedValidationErrors.Budget.errorCount("12345678901234567890 errors:"), is(1L));
    }

    @Test
    public void shouldNameTheLeadingErrorCountInTheNotShownLine() {
        assertThat(budget.notShown("1 error:\n - a"), startsWith("1 error not shown, "));
        assertThat(budget.notShown("12 errors:\n - a"), startsWith("12 errors not shown, "));
        assertThat(budget.notShown("12345678901234567890 errors:"), startsWith("12345678901234567890 errors not shown, "));
    }

    @Test
    public void shouldSayValidationErrorsWithoutALeadingErrorCount() {
        assertThat(budget.notShown("3 errors"), startsWith("validation errors not shown, "));
        assertThat(budget.notShown("errors:"), startsWith("validation errors not shown, "));
        assertThat(budget.notShown(" 3 errors:"), startsWith("validation errors not shown, "));
        assertThat(budget.notShown("１ error:"), startsWith("validation errors not shown, "));
        assertThat(budget.notShown(null), startsWith("validation errors not shown, "));
        assertThat(budget.notShown(" errors:"), startsWith("validation errors not shown, "));
        assertThat(budget.notShown("3 ERRORS:"), startsWith("validation errors not shown, "));
    }
}
