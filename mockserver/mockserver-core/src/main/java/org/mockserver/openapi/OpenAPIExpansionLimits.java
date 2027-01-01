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
    public static final long DEFAULT_LOAD_CPU_SECONDS = 120L;

    static OpenAPIExpansionLimits defaults() {
        return new OpenAPIExpansionLimits(DEFAULT_SCHEMA_GROWTH, DEFAULT_REFERENCE_GROWTH, DEFAULT_MINIMUM_CHARACTERS);
    }

    static OpenAPIExpansionLimits of(@Nullable Configuration configuration) {
        if (configuration == null) {
            return new OpenAPIExpansionLimits(ConfigurationProperties.maxOpenAPISchemaGrowth(), ConfigurationProperties.maxOpenAPIReferenceGrowth(), ConfigurationProperties.minOpenAPIGrowthCharacters());
        }
        return new OpenAPIExpansionLimits(configuration.maxOpenAPISchemaGrowth(), configuration.maxOpenAPIReferenceGrowth(), configuration.minOpenAPIGrowthCharacters());
    }

    /**
     * @return the most CPU time, in seconds, loading a spec may use (0 for no limit); read only when a spec is parsed,
     * and not part of the parsed-spec cache key, so a cached spec is served whatever the limit is now
     */
    static long loadCpuSeconds(@Nullable Configuration configuration) {
        return configuration == null ? ConfigurationProperties.maxOpenAPILoadCpuSeconds() : configuration.maxOpenAPILoadCpuSeconds();
    }

    long limit(long size, long growth) {
        return Math.max(minimumCharacters, OpenAPISchemaExpansion.multiply(size, growth));
    }

    /**
     * @return the most a spec's YAML aliases may expand it to, with each copy weighted as {@link OpenAPIYamlCheck}
     * weighs it: the larger of the reference growth times its size and {@link OpenAPIYamlCheck#MINIMUM_FACTOR} times
     * the minimum
     */
    long aliasLimit(long size) {
        return Math.max(OpenAPISchemaExpansion.multiply(minimumCharacters, OpenAPIYamlCheck.MINIMUM_FACTOR), OpenAPISchemaExpansion.multiply(size, referenceGrowth));
    }

    String describeAliases(long size) {
        return "counting each mapping, sequence, value and character an alias copies by about the memory it takes; that limit is the larger of maxOpenAPIReferenceGrowth (" + referenceGrowth + ") times its own size of " + size + " characters and " + OpenAPIYamlCheck.MINIMUM_FACTOR + " times minOpenAPIGrowthCharacters (" + minimumCharacters + "); raise maxOpenAPIReferenceGrowth or minOpenAPIGrowthCharacters to load it";
    }

    String describe(String growthProperty, long growth, long size) {
        return "the larger of " + growthProperty + " (" + growth + ") times its own size of " + size + " characters and minOpenAPIGrowthCharacters (" + minimumCharacters + "); raise " + growthProperty + " or minOpenAPIGrowthCharacters to load it";
    }

    String describeCombined(String growthProperty, long growth, long size) {
        return "the larger of " + growthProperty + " (" + growth + ") times their combined size of " + size + " characters and minOpenAPIGrowthCharacters (" + minimumCharacters + "); raise " + growthProperty + " or minOpenAPIGrowthCharacters, or load them in separate requests";
    }
}
