package org.mockserver.openapi;

import io.swagger.v3.oas.models.media.Schema;

import java.util.Set;

/**
 * The type of an OpenAPI parameter schema, shared by request validation and the expectations generated from a spec so
 * that both read a parameter the same way.
 */
public final class OpenApiSchemaTypes {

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
}
