package org.mockserver.matchers;

import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.slf4j.event.Level;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * See http://xml-schema.org/
 *
 * @author jamesdbloom
 */
public class XmlSchemaMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "xmlSchemaValidator"};
    private static final String UNDECIDED = "xml schema validation exceeded the regex matching timeout";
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
                String validation = isValidWithinRegexTimeout(matched);

                result = validation.isEmpty();

                if (!result && context != null) {
                    SchemaProblem problem = context.keepsSchemaProblems()
                        ? SchemaProblem.problem(UNDECIDED.equals(validation) ? SchemaProblem.Kind.UNDECIDED : SchemaProblem.Kind.OTHER, validation).schemaType(SchemaProblem.SchemaType.XML_SCHEMA).build()
                        : null;
                    context.addValidationFailure(mockServerLogger, null, "xml schema match failed expected:{}found:{}failed because:{}", this.matcher, matched, validation, problem);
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
                    SchemaProblem problem = SchemaProblem.problem(SchemaProblem.Kind.UNDECIDED, VALIDATION_FAILED).schemaType(SchemaProblem.SchemaType.XML_SCHEMA).build();
                    context.addSchemaDifference(mockServerLogger, throwable, problem, "xml schema match undecided expected:{}found:{}because:{}", this.matcher, matched, VALIDATION_FAILED + ": " + throwable);
                }
            }
        } else {
            if (context != null) {
                context.addDifference(mockServerLogger, "xml schema match failed expected:{}found:{}failed because xml is null or empty", this.matcher, matched);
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
     * timed-out validation is recorded as undecided.
     */
    private String isValidWithinRegexTimeout(String matched) throws Exception {
        long timeoutMillis = MatchingTimeoutExecutor.regexMatchingTimeoutMillis(mockServerLogger != null ? mockServerLogger.getConfiguration() : null);
        if (timeoutMillis <= 0) {
            return xmlSchemaValidator.validate(matched);
        }
        return MatchingTimeoutExecutor.callWithTimeout(() -> xmlSchemaValidator.validate(matched), timeoutMillis, UNDECIDED, fired -> {
            String abbreviated = MatchingTimeoutExecutor.abbreviatePattern(this.matcher);
            MatchingTimeoutExecutor.logRegexTimeout(mockServerLogger, "xml schema validation", fired, abbreviated, abbreviated);
        });
    }

    public boolean isBlank() {
        return StringUtils.isBlank(matcher);
    }

}
