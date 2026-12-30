package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.media.Schema;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * The type of an OpenAPI parameter schema, shared by request validation and the expectations generated from a spec so
 * that both read a parameter the same way.
 */
public final class OpenApiSchemaTypes {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final Pattern NUMERIC = Pattern.compile("[-+]?\\d+(\\.\\d+)?([eE][-+]?\\d+)?");

    private OpenApiSchemaTypes() {
    }

    /**
     * @return the schema's {@code type}, or, for an OpenAPI 3.1 schema, which gives {@code types} instead, its first
     * type other than {@code null}; {@code null} for no schema or no such type
     */
    @SuppressWarnings("rawtypes")
    public static String primaryType(Schema schema) {
        if (schema == null) {
            return null;
        }
        if (schema.getType() != null) {
            return schema.getType();
        }
        Set<String> types = schema.getTypes();
        if (types != null) {
            for (String type : types) {
                if (!"null".equals(type)) {
                    return type;
                }
            }
        }
        return null;
    }

    /**
     * @return a parameter item, key or value read from the request as JSON for a schema of the primitive {@code type}:
     * the token as it is for a number or boolean it spells, else a JSON string, which the schema check then reports
     */
    public static String scalarJson(String type, String token) {
        if (("integer".equals(type) || "number".equals(type)) && NUMERIC.matcher(token).matches()) {
            return token;
        }
        if ("boolean".equals(type) && ("true".equals(token) || "false".equals(token))) {
            return token;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(token);
        } catch (Exception exception) {
            return "\"" + token.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
    }
}
