package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.ParameterStyle;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.Map;

/**
 * See http://json-schema.org/
 *
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class JsonSchemaMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "jsonSchemaValidator"};
    private final MockServerLogger mockServerLogger;
    private String matcher;
    private JsonSchemaValidator jsonSchemaValidator;
    private Map<String, ParameterStyle> parameterStyle;

    JsonSchemaMatcher(MockServerLogger mockServerLogger, String matcher) {
        this.mockServerLogger = mockServerLogger;
        this.matcher = matcher;
        jsonSchemaValidator = new JsonSchemaValidator(mockServerLogger, matcher);
    }

    public Map<String, ParameterStyle> getParameterStyle() {
        return parameterStyle;
    }

    public JsonSchemaMatcher withParameterStyle(Map<String, ParameterStyle> parameterStyle) {
        this.parameterStyle = parameterStyle;
        return this;
    }

    public boolean matches(final MatchDifference context, String matched) {
        boolean result = false;

        if (matcher.equalsIgnoreCase(matched)) {
            result = true;
        } else if (!StringUtils.isBlank(matched)) {
            try {
                if (context != null && context.recordsValidationText(mockServerLogger)) {
                    SchemaProblemReport validation = jsonSchemaValidator.report(matched, MatchDifference.foundValues(mockServerLogger, context));
                    result = validation.isValid();
                    if (!result) {
                        context.addSchemaFailure(mockServerLogger, "json schema match failed because:{}schema:{}", validation, SchemaProblems.abbreviateSchema(this.matcher));
                    }
                } else {
                    // a failure recorded now would keep no validator text (see recordsValidationText), so none is built
                    result = jsonSchemaValidator.validateWithoutReport(matched).isEmpty();
                }
            } catch (Throwable throwable) {
                // a validation that fails decides nothing, so it is a non-match even when negated
                MatchIndeterminacy.record();
                if (context != null && context.recordsDifferences(mockServerLogger)) {
                    context.addSchemaUndecided(mockServerLogger, throwable, "json schema match undecided because:{}schema:{}", SchemaProblems.undecided(throwable), SchemaProblems.abbreviateSchema(this.matcher));
                }
                return false;
            }
        }

        return not != result;
    }

    public boolean isBlank() {
        return StringUtils.isBlank(matcher);
    }

    @Override
    @JsonIgnore
    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }
}
