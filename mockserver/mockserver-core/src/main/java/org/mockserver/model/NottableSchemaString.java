package org.mockserver.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.collections.SubSetMatcher;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.matchers.MatchIndeterminacy;
import org.mockserver.openapi.OpenApiSchemaTypes;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;
import org.slf4j.event.Level;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static io.swagger.v3.parser.util.SchemaTypeUtil.*;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * @author jamesdbloom
 */
public class NottableSchemaString extends NottableMatcherString {

    private final static MockServerLogger MOCK_SERVER_LOGGER = new MockServerLogger(NottableSchemaString.class);
    private final static ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    //    private final static JsonValidator VALIDATOR = JsonSchemaFactory.byDefault().getValidator();
    private final static DateTimeFormatter RFC3339 = new DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd")
        .appendLiteral('T')
        .appendPattern("HH:mm:ss")
        .optionalStart()
        .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).parseDefaulting(ChronoField.NANO_OF_SECOND, 0)
        .optionalEnd()
        .appendOffset("+HH:mm", "Z").toFormatter();
    private static final String TRUE = "true";
    private static final String TYPE = "type";
    private static final String NEGATED_SCHEMA_MATCHES = "matches the schema, which the expectation negates";
    private static final String BLANK_NOT_NULLABLE = "found blank value and value was not nullable";
    private final ObjectNode schemaJsonNode;
    private final String type;
    // the integer, number or boolean type of an array schema's items, which an item read from a request must be written as
    private final String itemType;
    // the integer, number or boolean type of each property of an object schema that has one, read the same way
    private final Map<String, String> propertyTypes;
    private final String json;
    private final JsonSchemaValidator jsonSchemaValidator;
    // why the schema could not be compiled: saving an expectation that holds it is refused, and matching with it is undecided
    private final RuntimeException compileFailure;
    // matching reads it only on a header, query, path or cookie name, where a request without that name still matches
    private final boolean optional;

    private static JsonNode convertToJsonNode(@Nonnull final String value, final String type, final String format) throws IOException {
        if ("null".equalsIgnoreCase(value)) {
            return OBJECT_MAPPER.readTree("null");
        }
        if (DATE_TIME_FORMAT.equalsIgnoreCase(format)) {
            String result;
            try {
                // reformat to RFC3339 version that avoid schema validator errors
                result = LocalDateTime.parse(value, RFC3339).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"));
            } catch (final DateTimeParseException e) {
                // not a valid RFC3339 format schema validator will throw correct error
                result = value;
            }
            return new TextNode(result);
        }
        if (STRING_TYPE.equalsIgnoreCase(type)) {
            return new TextNode(value);
        }
        if (NUMBER_TYPE.equalsIgnoreCase(type) ||
            INTEGER_TYPE.equalsIgnoreCase(type)) {
            try {
                // validate double format
                Double.parseDouble(value);
                return OBJECT_MAPPER.readTree(value);
            } catch (final NumberFormatException nfe) {
                return new TextNode(value);
            }
        }
        return OBJECT_MAPPER.readTree(value);
    }

    private ObjectNode getSchemaJsonNode(String schema) {
        try {
            ObjectNode jsonNodes = (ObjectNode) OBJECT_MAPPER.readTree(schema);
            // remove embedded not field (for nottable schema string support)
            jsonNodes.remove("not");
            return jsonNodes;
        } catch (Throwable throwable) {
            MOCK_SERVER_LOGGER.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception loading JSON Schema " + throwable.getMessage())
                    .setThrowable(throwable)
            );
            return null;
        }
    }

    public static NottableSchemaString schemaString(String value, Boolean not) {
        return new NottableSchemaString(value, not);
    }

    public static NottableSchemaString schemaString(String value) {
        return new NottableSchemaString(value);
    }

    public static NottableSchemaString schemaString(String value, Boolean not, Boolean optional) {
        return new NottableSchemaString(value, not, Boolean.TRUE.equals(optional), null, null);
    }

    public static NottableSchemaString notSchema(String value) {
        return new NottableSchemaString(value, Boolean.TRUE);
    }

    private NottableSchemaString(String schema, Boolean not) {
        this(schema, not, false, null, null);
    }

    private NottableSchemaString(String schema, Boolean not, boolean optional, ParameterStyle parameterStyle, String schemaType) {
        super(schema, not, parameterStyle, schemaType);
        this.optional = optional;
        if (isNotBlank(schema)) {
            schemaJsonNode = getSchemaJsonNode(getValue());
            type = singleType(schemaJsonNode);
        } else {
            schemaJsonNode = null;
            type = null;
        }
        itemType = primitiveItemType(schemaJsonNode, type);
        propertyTypes = primitivePropertyTypes(schemaJsonNode, type);
        json = (Boolean.TRUE.equals(isNot()) ? NOT_CHAR : "") + schema;
        JsonSchemaValidator compiled = null;
        RuntimeException failure = null;
        try {
            compiled = new JsonSchemaValidator(MOCK_SERVER_LOGGER, this.json, this.schemaJsonNode);
        } catch (RuntimeException invalid) {
            failure = invalid;
        }
        jsonSchemaValidator = compiled;
        compileFailure = failure;
    }

    @Override
    NottableString copyWith(ParameterStyle parameterStyle, String schemaType) {
        return new NottableSchemaString(getValue(), isNot(), optional, parameterStyle, schemaType);
    }

    @Override
    public boolean isOptional() {
        return optional;
    }

    private NottableSchemaString(String schema) {
        super(schema);
        optional = false;
        if (isNotBlank(schema)) {
            schemaJsonNode = getSchemaJsonNode(getValue());
            type = singleType(schemaJsonNode);
        } else {
            schemaJsonNode = null;
            type = null;
        }
        itemType = primitiveItemType(schemaJsonNode, type);
        propertyTypes = primitivePropertyTypes(schemaJsonNode, type);
        json = (Boolean.TRUE.equals(isNot()) ? NOT_CHAR : "") + schema;
        JsonSchemaValidator compiled = null;
        RuntimeException failure = null;
        if (schemaJsonNode != null) {
            try {
                compiled = new JsonSchemaValidator(MOCK_SERVER_LOGGER, this.json, this.schemaJsonNode);
            } catch (RuntimeException invalid) {
                failure = invalid;
            }
        }
        jsonSchemaValidator = compiled;
        compileFailure = failure;
    }

    public boolean matches(MockServerLogger mockServerLogger, MatchDifference context, List<NottableString> json) {
        if (isNotBlank(type) && type.equalsIgnoreCase("array")) {
            try {
                return matches(mockServerLogger, context, itemType != null ? arrayJson(json) : OBJECT_MAPPER.writeValueAsString(json));
            } catch (Throwable throwable) {
                MOCK_SERVER_LOGGER.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setMessageFormat("exception validating JSON")
                        .setThrowable(throwable)
                );
                if (!isNot() && context != null) {
                    context.addDifference(mockServerLogger, "schema match failed expect:{}found error:{}for:{}", this.json, throwable.getMessage(), json);
                }
            }
        }
        return false;
    }

    public boolean matches(String json) {
        return matches(null, null, json);
    }

    /**
     * @return the items of an array read from a request as a JSON array for this schema, each item a number or boolean
     * when the schema's items are of that type and it spells one, else a string
     */
    public String arrayJson(List<NottableString> items) {
        StringBuilder array = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                array.append(',');
            }
            String item = items.get(i).getValue();
            array.append(item == null ? "null" : OpenApiSchemaTypes.scalarJson(itemType != null ? itemType : STRING_TYPE, item));
        }
        return array.append(']').toString();
    }

    /**
     * @return the integer, number or boolean type of the named property of this object schema, which a value read from
     * a request must be written as; {@code null} for any other property
     */
    public String primitivePropertyType(String name) {
        return propertyTypes.get(name);
    }

    private static String primitiveItemType(ObjectNode schema, String type) {
        return schema != null && "array".equalsIgnoreCase(type) && schema.get("items") instanceof ObjectNode items ? primitiveType(items) : null;
    }

    private static Map<String, String> primitivePropertyTypes(ObjectNode schema, String type) {
        Map<String, String> types = null;
        if (schema != null && "object".equalsIgnoreCase(type) && schema.get("properties") instanceof ObjectNode properties) {
            for (Iterator<Map.Entry<String, JsonNode>> fields = properties.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> property = fields.next();
                String primitive = property.getValue() instanceof ObjectNode propertySchema ? primitiveType(propertySchema) : null;
                if (primitive != null) {
                    if (types == null) {
                        types = new HashMap<>();
                    }
                    types.put(property.getKey(), primitive);
                }
            }
        }
        return types != null ? types : Collections.emptyMap();
    }

    private static String primitiveType(ObjectNode schema) {
        JsonNode schemaType = schema.get(TYPE);
        String primitive = null;
        if (schemaType != null && schemaType.isTextual()) {
            primitive = schemaType.textValue();
        } else if (schemaType != null && schemaType.isArray()) {
            for (JsonNode member : schemaType) {
                if (member.isTextual() && !"null".equals(member.textValue())) {
                    primitive = member.textValue();
                    break;
                }
            }
        }
        return INTEGER_TYPE.equals(primitive) || NUMBER_TYPE.equals(primitive) || BOOLEAN_TYPE.equals(primitive) ? primitive : null;
    }

    @Override
    public boolean matches(MockServerLogger mockServerLogger, MatchDifference context, String json) {
        if (schemaJsonNode != null) {
            try {
                if (isNotBlank(json) && !json.startsWith("\"") && !json.endsWith("\"")) {
                    if (isNotBlank(type) && type.equals("string")) {
                        json = "\"" + json + "\"";
                    } else if (type == null) {
                        try {
                            OBJECT_MAPPER.readTree(json);
                        } catch (IOException e) {
                            json = "\"" + json + "\"";
                        }
                    }
                }
                boolean result;
                if (context != null && context.recordsValidationText(mockServerLogger)) {
                    SchemaProblemReport report = report(context, json);
                    result = isNot() != report.isValid();
                    if (!result && report.isValid()) {
                        report = keyed(context, SchemaProblemReport.of(SchemaProblem.problem(SchemaProblem.Kind.NOT, NEGATED_SCHEMA_MATCHES).keyword("not").build()));
                    }
                    if (!result) {
                        context.addSchemaFailure(mockServerLogger, "schema match failed because:{}schema:{}", report, SchemaProblems.abbreviateSchema(this.json));
                    }
                } else {
                    // a failure recorded now would keep no validator text (see recordsValidationText), so none is built
                    result = isNot() != validateWithoutReport(json).isEmpty();
                }
                return result;
            } catch (Throwable throwable) {
                // a validation that fails decides nothing, so it is a non-match even when negated
                MatchIndeterminacy.record();
                if (context != null && context.recordsDifferences(mockServerLogger)) {
                    SchemaProblemReport undecided = SchemaProblemReport.of(SchemaProblems.undecided(throwable));
                    String key = keyName(context);
                    SchemaProblem problem = (key != null ? undecided.under(key) : undecided).getProblems().get(0);
                    context.addSchemaUndecided(mockServerLogger, throwable, "schema match undecided because:{}schema:{}", problem, SchemaProblems.abbreviateSchema(this.json));
                }
            }
            return false;
        } else {
            return !isNot();
        }
    }

    /**
     * Whether matching uses the schema: one whose root is not a JSON object is not used, so it matches every value, or none when negated.
     */
    public boolean usesSchema() {
        return schemaJsonNode != null;
    }

    /**
     * Whether the schema could not be compiled, so matching a non-blank value with it is undecided.
     */
    public boolean compileFailed() {
        return compileFailure != null;
    }

    /**
     * Whether a blank value matches without the schema being used, as {@code "nullable": true} at its root makes it.
     */
    public boolean matchesBlankValues() {
        return schemaJsonNode != null && isNullable();
    }

    private String validateWithoutReport(String json) {
        if (isNullable() && StringUtils.isBlank(json)) {
            return "";
        } else if (StringUtils.isBlank(json)) {
            return BLANK_NOT_NULLABLE;
        } else if (compileFailure != null) {
            throw compileFailure;
        } else {
            return jsonSchemaValidator.validateWithoutReport(json);
        }
    }

    /**
     * Why {@code json} fails the schema, located under the request key being checked, if any, and with a credential
     * key's values not shown. A value that is not JSON is checked as the string it is, so a header {@code X-Count: zero}
     * against {@code {"type":"integer"}} is reported as the wrong type rather than as unparseable; it fails either way.
     */
    private SchemaProblemReport report(MatchDifference context, String json) {
        if (isNullable() && StringUtils.isBlank(json)) {
            return SchemaProblemReport.valid();
        }
        String key = keyName(context);
        SchemaProblemReport report;
        if (StringUtils.isBlank(json)) {
            report = SchemaProblemReport.of(SchemaProblem.problem(SchemaProblem.Kind.OTHER, BLANK_NOT_NULLABLE).build());
        } else {
            if (compileFailure != null) {
                throw compileFailure;
            }
            UnaryOperator<String> foundValues = foundValues(context, key);
            report = jsonSchemaValidator.report(json, foundValues);
            if (report.has(SchemaProblem.Kind.NOT_JSON) && !json.startsWith("\"")) {
                // the value as a string says what is wrong with it; it is only used when it fails too, so the outcome is unchanged
                SchemaProblemReport quoted = jsonSchemaValidator.report(SchemaProblems.quote(json), foundValues);
                if (!quoted.isValid()) {
                    report = quoted;
                }
            }
        }
        return key != null ? report.under(key) : report;
    }

    private static SchemaProblemReport keyed(MatchDifference context, SchemaProblemReport report) {
        String key = keyName(context);
        return key != null ? report.under(key) : report;
    }

    /**
     * Whether a found value is shown: a cookie's value is a credential as often as not, and a header or parameter
     * value whose name is not known might be one, so neither is shown; otherwise only a default credential name hides it.
     */
    private static UnaryOperator<String> foundValues(MatchDifference context, String key) {
        MatchDifference.Field field = context.getCurrentField();
        if (field == MatchDifference.Field.COOKIES) {
            return SchemaProblems.HIDE_VALUES;
        }
        if (key == null && (field == MatchDifference.Field.HEADERS || field == MatchDifference.Field.QUERY_PARAMETERS || field == MatchDifference.Field.PATH_PARAMETERS)) {
            return SchemaProblems.HIDE_VALUES;
        }
        return SchemaProblems.redactorFor(key);
    }

    private boolean isNullable() {
        return schemaJsonNode.get("nullable") != null && TRUE.equals(schemaJsonNode.get("nullable").asText());
    }

    private static String keyName(MatchDifference context) {
        NottableString key = SubSetMatcher.schemaValueKey();
        return key == null ? null : SchemaProblems.shorten(key.getValue(), SchemaProblems.MAX_VALUE_CHARACTERS);
    }

    /**
     * @return the schema's one type, which a value read from a request is written as; for an OpenAPI 3.1 type list such
     * as {@code ["integer", "null"]}, the one type besides {@code "null"}
     */
    private static String singleType(ObjectNode schema) {
        JsonNode schemaType = schema != null ? schema.get(TYPE) : null;
        if (schemaType instanceof ArrayNode types && types.size() == 2) {
            if ("null".equals(types.get(1).textValue())) {
                return types.get(0).textValue();
            }
            if ("null".equals(types.get(0).textValue())) {
                return types.get(1).textValue();
            }
        }
        return getNodeValue(schema, TYPE);
    }

    @SuppressWarnings("SameParameterValue")
    private static String getNodeValue(ObjectNode node, String field) {
        if (node != null) {
            final JsonNode jsonNode = node.get(field);
            if (jsonNode == null) {
                return null;
            }
            return jsonNode.textValue();
        }
        return null;
    }

    @Override
    public String toString() {
        return json;
    }
}
