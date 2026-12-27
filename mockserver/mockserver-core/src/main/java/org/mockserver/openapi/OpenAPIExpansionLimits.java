package org.mockserver.openapi;

import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;

import javax.annotation.Nullable;

/**
 * How far an OpenAPI spec may grow, compared with its own size, when its YAML aliases, OpenAPI 3.1 {@code $ref}s and
 * combined (allOf, anyOf, oneOf) schemas are resolved, and when its schemas are written out in full for request
 * matching and validation.
 */
public record OpenAPIExpansionLimits(long schemaGrowth, long referenceGrowth, long minimumCharacters) {

    public static final long DEFAULT_SCHEMA_GROWTH = 64L;
    public static final long DEFAULT_REFERENCE_GROWTH = 64L;
    public static final long DEFAULT_MINIMUM_CHARACTERS = 2_000_000L;

    static OpenAPIExpansionLimits defaults() {
        return new OpenAPIExpansionLimits(DEFAULT_SCHEMA_GROWTH, DEFAULT_REFERENCE_GROWTH, DEFAULT_MINIMUM_CHARACTERS);
    }

    static OpenAPIExpansionLimits of(@Nullable Configuration configuration) {
        if (configuration == null) {
            return new OpenAPIExpansionLimits(ConfigurationProperties.maxOpenAPISchemaGrowth(), ConfigurationProperties.maxOpenAPIReferenceGrowth(), ConfigurationProperties.minOpenAPIGrowthCharacters());
        }
        return new OpenAPIExpansionLimits(configuration.maxOpenAPISchemaGrowth(), configuration.maxOpenAPIReferenceGrowth(), configuration.minOpenAPIGrowthCharacters());
    }

    long limit(long size, long growth) {
        return Math.max(minimumCharacters, OpenAPISchemaExpansion.multiply(size, growth));
    }

    String describe(String growthProperty, long growth, long size) {
        return "the larger of " + growthProperty + " (" + growth + ") times its own size of " + size + " characters and minOpenAPIGrowthCharacters (" + minimumCharacters + "); raise " + growthProperty + " or minOpenAPIGrowthCharacters to load it";
    }

    String describeCombined(String growthProperty, long growth, long size) {
        return "the larger of " + growthProperty + " (" + growth + ") times their combined size of " + size + " characters and minOpenAPIGrowthCharacters (" + minimumCharacters + "); raise " + growthProperty + " or minOpenAPIGrowthCharacters, or load them in separate requests";
    }
}
