package org.mockserver.matchers;

import org.apache.commons.lang3.StringUtils;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * See http://xml-schema.org/
 *
 * @author jamesdbloom
 */
public class XmlSchemaMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "xmlSchemaValidator"};
    private static final String UNDECIDED = "xml schema validation exceeded the regex matching timeout";
    private final MockServerLogger mockServerLogger;
    private String matcher;
    private XmlSchemaValidator xmlSchemaValidator;

    XmlSchemaMatcher(MockServerLogger mockServerLogger, String matcher) {
        this(mockServerLogger, matcher, null);
    }

    XmlSchemaMatcher(MockServerLogger mockServerLogger, String matcher, String sourceUri) {
        this.mockServerLogger = mockServerLogger;
        this.matcher = matcher;
        xmlSchemaValidator = new XmlSchemaValidator(mockServerLogger, matcher, sourceUri);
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
                    context.addDifference(mockServerLogger, "xml schema match failed expected:{}found:{}failed because:{}", this.matcher, matched, validation);
                }
            } catch (Throwable throwable) {
                if (context != null) {
                    context.addDifference(mockServerLogger, throwable, "xml schema match failed expected:{}found:{}failed because:{}", this.matcher, matched, throwable.getMessage());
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
            return xmlSchemaValidator.isValid(matched);
        }
        return MatchingTimeoutExecutor.callWithTimeout(() -> xmlSchemaValidator.isValid(matched), timeoutMillis, UNDECIDED, fired -> {
            String abbreviated = MatchingTimeoutExecutor.abbreviatePattern(this.matcher);
            MatchingTimeoutExecutor.logRegexTimeout(mockServerLogger, "xml schema validation", fired, abbreviated, abbreviated);
        });
    }

    public boolean isBlank() {
        return StringUtils.isBlank(matcher);
    }

}
