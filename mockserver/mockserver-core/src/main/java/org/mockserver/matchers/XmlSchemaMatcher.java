package org.mockserver.matchers;

import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.xmlschema.XmlSchemaProblems;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.slf4j.event.Level;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * See http://xml-schema.org/
 *
 * @author jamesdbloom
 */
public class XmlSchemaMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "xmlSchemaValidator"};
    // returned, by identity, for a validation that did not finish within the timeout
    private static final SchemaProblemReport TIMED_OUT = SchemaProblemReport.notReported("xml schema validation exceeded the regex matching timeout");
    private static final String VALIDATION_FAILED = "xml schema validation failed without deciding, so it does not match even when negated";
    private final MockServerLogger mockServerLogger;
    private String matcher;
    private XmlSchemaValidator xmlSchemaValidator;

    XmlSchemaMatcher(MockServerLogger mockServerLogger, String matcher) {
        this(mockServerLogger, matcher, (String) null);
    }

    XmlSchemaMatcher(MockServerLogger mockServerLogger, String matcher, String sourceUri) {
        this(mockServerLogger, matcher, new XmlSchemaValidator(mockServerLogger, matcher, sourceUri));
    }

    @VisibleForTesting
    XmlSchemaMatcher(MockServerLogger mockServerLogger, String matcher, XmlSchemaValidator xmlSchemaValidator) {
        this.mockServerLogger = mockServerLogger;
        this.matcher = matcher;
        this.xmlSchemaValidator = xmlSchemaValidator;
    }

    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }

    public boolean matches(final MatchDifference context, String matched) {
        boolean result = false;
        long undecidedMark = MatchIndeterminacy.mark();

        if (isNotBlank(matched)) {
            try {
                SchemaProblemReport validation = firstErrorWithinRegexTimeout(matched);

                result = validation.isValid();

                if (!result && context != null && context.recordsValidationText(mockServerLogger)) {
                    if (validation == TIMED_OUT) {
                        context.addSchemaUndecided(mockServerLogger, null, "xml schema match undecided because:{}schema:{}", XmlSchemaProblems.timedOut(regexMatchingTimeoutMillis()), SchemaProblems.abbreviateSchema(this.matcher));
                    } else {
                        context.addSchemaFailure(mockServerLogger, "xml schema match failed because:{}schema:{}", explained(context, matched, validation), SchemaProblems.abbreviateSchema(this.matcher));
                    }
                }
            } catch (Throwable throwable) {
                // a validation that fails decides nothing, so it is undecided, not invalid
                MatchIndeterminacy.record();
                if (mockServerLogger != null) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setMessageFormat(VALIDATION_FAILED)
                            .setThrowable(throwable)
                    );
                }
                if (context != null && context.recordsDifferences(mockServerLogger)) {
                    context.addSchemaUndecided(mockServerLogger, throwable, "xml schema match undecided because:{}schema:{}", XmlSchemaProblems.undecided(throwable), SchemaProblems.abbreviateSchema(this.matcher));
                }
            }
        } else {
            if (context != null && context.recordsDifferences(mockServerLogger)) {
                SchemaProblem empty = SchemaProblem.problem(SchemaProblem.Kind.NOT_XML, "the body is empty").schemaType(SchemaProblem.SchemaType.XML_SCHEMA).build();
                context.addSchemaDifference(mockServerLogger, null, empty, "xml schema match failed because:{}schema:{}", SchemaProblemReport.of(empty).text(), SchemaProblems.abbreviateSchema(this.matcher));
            }
        }

        if (MatchIndeterminacy.since(undecidedMark)) {
            return false;
        }
        return not != result;
    }

    /**
     * Validate under the regex matching timeout, because any schema, including one that does not
     * write a {@code pattern} facet itself, can apply regular expressions to the request; a
     * timed-out validation is recorded as undecided. Validation stops at the first error, which
     * decides the match.
     */
    private SchemaProblemReport firstErrorWithinRegexTimeout(String matched) throws Exception {
        long timeoutMillis = regexMatchingTimeoutMillis();
        if (timeoutMillis <= 0) {
            return xmlSchemaValidator.firstError(matched);
        }
        return MatchingTimeoutExecutor.callWithTimeout(() -> xmlSchemaValidator.firstError(matched), timeoutMillis, TIMED_OUT, fired -> {
            String abbreviated = MatchingTimeoutExecutor.abbreviatePattern(this.matcher);
            MatchingTimeoutExecutor.logRegexTimeout(mockServerLogger, "xml schema validation", fired, abbreviated, abbreviated);
        });
    }

    /**
     * The errors to show for a document {@code first} already found invalid: every error for a context that shows
     * the whole difference text ({@link MatchDifference#listsEveryError()}) while its limit on validation text has
     * room, otherwise only the first, so matching costs no more than deciding. Listing them never changes the
     * decision; when it does not finish, the first is shown.
     */
    private SchemaProblemReport explained(MatchDifference context, String matched, SchemaProblemReport first) {
        if (XmlSchemaProblems.stoppedTheParser(first)) {
            return first;
        }
        if (!context.listsEveryError() || !context.hasValidationTextLeft()) {
            return XmlSchemaProblems.firstErrorOnly(first);
        }
        SchemaProblemReport every = null;
        long timeoutMillis = regexMatchingTimeoutMillis();
        // the listing stops itself at the deadline as well as on the interrupt a timeout sends it
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        BooleanSupplier pastDeadline = timeoutMillis > 0 ? () -> System.nanoTime() - deadlineNanos > 0 : () -> false;
        try {
            every = MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> xmlSchemaValidator.report(matched, pastDeadline), timeoutMillis, null);
        } catch (Exception | StackOverflowError ignored) {
            // explains nothing more than the first error, which already decided the match
        }
        return every != null && !every.isValid() ? every : XmlSchemaProblems.notAllListed(first);
    }

    private long regexMatchingTimeoutMillis() {
        return MatchingTimeoutExecutor.regexMatchingTimeoutMillis(mockServerLogger != null ? mockServerLogger.getConfiguration() : null);
    }

    public boolean isBlank() {
        return StringUtils.isBlank(matcher);
    }

}
