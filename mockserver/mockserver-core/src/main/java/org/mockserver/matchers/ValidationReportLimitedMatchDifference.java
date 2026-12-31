package org.mockserver.matchers;

import org.mockserver.model.RequestDefinition;
import org.mockserver.validator.BoundedValidationErrors;

/**
 * A {@link MatchDifference} for a diagnostic that compares one request with many expectations or values: every
 * context given the same budget, and every nested context made from one, keeps at most
 * {@code maxJsonSchemaErrorCharacters} of validation text between them (see
 * {@link MatchDifference#addValidationFailure}).
 */
public class ValidationReportLimitedMatchDifference extends MatchDifference {

    private final BoundedValidationErrors.Budget validationReports;

    public ValidationReportLimitedMatchDifference(boolean detailedMatchFailures, RequestDefinition httpRequest, BoundedValidationErrors.Budget validationReports) {
        super(detailedMatchFailures, httpRequest);
        this.validationReports = validationReports;
    }

    @Override
    BoundedValidationErrors.Budget validationTextBudget() {
        return validationReports;
    }

    @Override
    BoundedValidationErrors.Budget createdValidationTextBudget() {
        return validationReports;
    }

    @Override
    boolean hasValidationTextBudget() {
        return true;
    }

    @Override
    public MatchDifference nestedContext(boolean detailedMatchFailures, RequestDefinition httpRequest) {
        return inheritingListing(new ValidationReportLimitedMatchDifference(detailedMatchFailures, httpRequest, validationReports));
    }
}
