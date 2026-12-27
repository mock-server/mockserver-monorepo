package org.mockserver.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import org.mockserver.configuration.Configuration;

import javax.annotation.Nullable;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One total, per control-plane request, for the schema text the request matchers of all the OpenAPI specs that
 * request loads write: the larger of {@code maxOpenAPISchemaGrowth} times the specs' combined size and
 * {@code minOpenAPIGrowthCharacters}, so many small specs in one request cannot each use the whole minimum.
 * Outside a request (initializers, files, the clients' own code) each spec keeps only its own limit.
 */
public final class OpenAPIRequestMatcherTotal {

    private static final ThreadLocal<OpenAPIRequestMatcherTotal> CURRENT = new ThreadLocal<>();

    @Nullable
    private final Configuration configuration;
    private final Map<OpenAPI, Boolean> sized = new IdentityHashMap<>();
    private final Map<OpenAPI, Boolean> chargedInFull = new IdentityHashMap<>();
    private OpenAPIExpansionLimits limits;
    private long specCharacters;
    private long charged;

    private OpenAPIRequestMatcherTotal(@Nullable Configuration configuration) {
        this.configuration = configuration;
    }

    /**
     * Runs {@code work}, one control-plane request, with one total; a nested call shares the outer total.
     */
    public static <T> T withRequestTotal(@Nullable Configuration configuration, Supplier<T> work) {
        if (CURRENT.get() != null) {
            return work.get();
        }
        CURRENT.set(new OpenAPIRequestMatcherTotal(configuration));
        try {
            return work.get();
        } finally {
            CURRENT.remove();
        }
    }

    /**
     * Charges everything the request matchers built from {@code loadedSpec} will write, before any is built, so a
     * request over the total adds nothing; its matchers are then not charged again as they are built.
     *
     * @throws IllegalArgumentException when the request's specs together go past the total
     */
    public static void chargeSpec(OpenAPIParser.LoadedSpec loadedSpec) {
        OpenAPIRequestMatcherTotal total = CURRENT.get();
        if (total != null && total.chargedInFull.put(loadedSpec.openAPI(), Boolean.TRUE) == null) {
            total.charge(loadedSpec, loadedSpec.matcherCharacters());
        }
    }

    /**
     * Charges what one request matcher built from {@code loadedSpec} wrote, unless the whole spec was charged already.
     *
     * @throws IllegalArgumentException when the request's specs together go past the total
     */
    public static void chargeMatcher(OpenAPIParser.LoadedSpec loadedSpec, long characters) {
        OpenAPIRequestMatcherTotal total = CURRENT.get();
        if (total != null && !total.chargedInFull.containsKey(loadedSpec.openAPI())) {
            total.charge(loadedSpec, characters);
        }
    }

    private void charge(OpenAPIParser.LoadedSpec loadedSpec, long characters) {
        if (limits == null) {
            limits = OpenAPIExpansionLimits.of(configuration);
        }
        if (sized.put(loadedSpec.openAPI(), Boolean.TRUE) == null) {
            specCharacters = OpenAPISchemaExpansion.add(specCharacters, loadedSpec.specCharacters());
        }
        long limit = limits.limit(specCharacters, limits.schemaGrowth());
        long total = OpenAPISchemaExpansion.add(charged, characters);
        if (total > limit) {
            throw new IllegalArgumentException(OpenAPIParser.OPEN_API_LOAD_ERROR + ", the request matchers of the specs in this request would write out more than " + limit + " characters together, " + limits.describeCombined("maxOpenAPISchemaGrowth", limits.schemaGrowth(), specCharacters));
        }
        charged = total;
    }
}
