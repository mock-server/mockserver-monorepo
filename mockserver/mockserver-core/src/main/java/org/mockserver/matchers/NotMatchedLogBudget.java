package org.mockserver.matchers;

import org.mockserver.validator.BoundedValidationErrors;

/**
 * Per request, how many more EXPECTATION_NOT_MATCHED entries matchers may write under {@code maxLoggedMatchFailures},
 * and how many they withheld once it was used up, plus the {@code maxJsonSchemaErrorCharacters} of validation text
 * the scan's contexts record between them. Shared by every {@link MatchDifference} of one serving scan, which is
 * single-threaded, so plain fields suffice.
 */
public final class NotMatchedLogBudget {

    private int left;
    private int withheld;
    private BoundedValidationErrors.Budget validationText;

    private NotMatchedLogBudget(int limit) {
        this.left = limit;
    }

    /**
     * A budget of {@code limit} entries, or null (no limit) for a null or negative limit.
     */
    public static NotMatchedLogBudget of(Integer limit) {
        return limit == null || limit < 0 ? null : new NotMatchedLogBudget(limit);
    }

    /**
     * As {@link #of}, but with no entry limit rather than null for a null or negative limit, so the contexts of a
     * scan always share one limit on the validation text they record.
     */
    public static NotMatchedLogBudget forScan(Integer limit) {
        NotMatchedLogBudget budget = of(limit);
        return budget != null ? budget : new NotMatchedLogBudget(Integer.MAX_VALUE);
    }

    BoundedValidationErrors.Budget createdValidationText() {
        return validationText;
    }

    BoundedValidationErrors.Budget validationText() {
        if (validationText == null) {
            validationText = new BoundedValidationErrors.Budget();
        }
        return validationText;
    }

    boolean hasRoom() {
        return left > 0;
    }

    void written() {
        left--;
    }

    void withheld() {
        withheld++;
    }

    /**
     * How many did-not-match entries were withheld because the budget was used up.
     */
    public int getWithheld() {
        return withheld;
    }
}
