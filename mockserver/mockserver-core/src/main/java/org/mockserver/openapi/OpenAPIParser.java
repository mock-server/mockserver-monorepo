package org.mockserver.openapi;

import com.google.common.annotations.VisibleForTesting;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.extensions.SwaggerParserExtension;
import io.swagger.v3.parser.core.models.AuthorizationValue;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.mockserver.cache.HeapShare;
import org.mockserver.cache.RetainedSize;
import org.mockserver.cache.WeightedLRUCache;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.proxyconfiguration.ForwardTargetHostPolicy;
import org.mockserver.proxyconfiguration.InetAddressValidator;
import org.slf4j.event.Level;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static io.swagger.v3.parser.OpenAPIV3Parser.getExtensions;
import static java.util.concurrent.TimeUnit.MINUTES;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

public class OpenAPIParser {

    static final int SPEC_CACHE_ENTRIES = 250;
    public static final double DEFAULT_CACHE_HEAP_PERCENTAGE = 12.5;
    // weighed by the heap each parse holds, as a small spec whose YAML aliases or $refs expand can hold many megabytes;
    // a parse used within the TTL is kept whatever it weighs, so a spec in use is never parsed again for each request
    private final static WeightedLRUCache<CacheKey, LoadedSpec> openAPILRUCache = new WeightedLRUCache<>(
        SPEC_CACHE_ENTRIES, HeapShare::specCacheBytes, MINUTES.toMillis(30),
        (key, loadedSpec) -> RetainedSize.estimate(HeapShare.specCacheBytes(), key, loadedSpec), true,
        HeapShare.warning("cached OpenAPI spec parses", key -> describe(key.specUrlOrPayload())));
    // inline JSON Schemas (generateFromSchema) are sized by whoever creates the expectation, so their parses are
    // kept apart from spec loads and bounded by the total length of the schemas they hold
    static final int INLINE_JSON_SCHEMA_CACHE_ENTRIES = 250;
    static final long INLINE_JSON_SCHEMA_CACHE_CHARACTERS = 512 * 1024;
    private final static WeightedLRUCache<CacheKey, LoadedSpec> inlineJsonSchemaCache = new WeightedLRUCache<>(
        INLINE_JSON_SCHEMA_CACHE_ENTRIES, INLINE_JSON_SCHEMA_CACHE_CHARACTERS, MINUTES.toMillis(30), key -> key.specUrlOrPayload().length());
    // checked only when a parse would run, so a caller waiting on a load refused for CPU time, or one after it, is
    // refused at once under the same limit rather than loading the spec again
    static final OpenAPILoadRefusals LOAD_REFUSALS = new OpenAPILoadRefusals();

    public static final String OPEN_API_LOAD_ERROR = "Unable to load API spec";
    private static final String SPEC_PROBLEMS = "loaded OpenAPI spec with problems that may stop parts of it working as expected, {}";
    private static final String COMPONENT_RESPONSE_PREFIX = "#/components/responses/";
    private static final String COMPONENT_PATH_ITEM_PREFIX = "#/components/pathItems/";
    private static final String COMPONENT_SCHEMA_PREFIX = "#/components/schemas/";
    private static final String INLINE_JSON_SCHEMA_PROBLEMS = "inline JSON Schema for a generated response body breaks OpenAPI 3.0 rules, so the body may ignore parts of it (the schema is read as #/components/schemas/" + JsonSchemaResponseSynthesizer.ROOT_SCHEMA_NAME + "), {}";

    // An inline spec always holds whitespace or starts with '{' or a YAML key, so it never matches.
    private static final Pattern ABSOLUTE_URL = Pattern.compile("(?i)(https?|file):\\S+");
    private static final String SWAGGER_2_CONVERTER = "io.swagger.v3.parser.converter.SwaggerConverter";

    static {
        OpenAPI31ResolutionBudget.install();
    }

    /**
     * A parse made without a check, or with other checks, must never answer a parse for a server whose checks differ:
     * forwardProxyBlockPrivateNetworks and the forwardProxyAllowedHosts / forwardProxyDeniedHosts lists are part of
     * the key. An inline JSON Schema parse logs its problems differently from a spec load, so that is part of the key
     * too, as are the expansion limits a spec was checked against. {@code configuration} is not part of the key: a
     * parse reads its CPU time limit from it only when it runs, so a cache hit reads nothing more, and a spec that
     * loaded under one limit is served under another.
     */
    private record CacheKey(String specUrlOrPayload, boolean blockPrivateNetworks, @Nullable ForwardTargetHostPolicy hostPolicy, boolean inlineJsonSchema, OpenAPIExpansionLimits limits, @Nullable Configuration configuration) {

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof CacheKey key
                && blockPrivateNetworks == key.blockPrivateNetworks
                && inlineJsonSchema == key.inlineJsonSchema
                && Objects.equals(specUrlOrPayload, key.specUrlOrPayload)
                && Objects.equals(hostPolicy, key.hostPolicy)
                && Objects.equals(limits, key.limits);
        }

        @Override
        public int hashCode() {
            // written out, as a record's own is, so a cache hit allocates nothing to hash its key
            int hash = Objects.hashCode(specUrlOrPayload);
            hash = 31 * hash + Boolean.hashCode(blockPrivateNetworks);
            hash = 31 * hash + Objects.hashCode(hostPolicy);
            hash = 31 * hash + Boolean.hashCode(inlineJsonSchema);
            return 31 * hash + Objects.hashCode(limits);
        }

        long loadCpuSeconds() {
            return OpenAPIExpansionLimits.loadCpuSeconds(configuration);
        }

        KeyWithoutSpec withoutSpec() {
            return new KeyWithoutSpec(blockPrivateNetworks, hostPolicy, inlineJsonSchema, limits);
        }
    }

    /** what a remembered load refusal is compared on besides the spec, which it holds only a digest of */
    private record KeyWithoutSpec(boolean blockPrivateNetworks, @Nullable ForwardTargetHostPolicy hostPolicy, boolean inlineJsonSchema, OpenAPIExpansionLimits limits) {
    }

    /**
     * A spec that loaded, with the advisory problems swagger-parser reported for it (empty when it follows the
     * OpenAPI rules). The problems are kept with the cached parse so a cache hit still reports them.
     *
     * @param schemaCharacterLimit    the most characters of schema text the request matchers built from this spec may
     *                                write together, and validation may write for any one schema
     * @param schemasTooLargeToWrite  the parameter, body and header schemas of its operations measured over that limit
     *                                (compared by identity; usually empty)
     * @param matcherCharacters       the characters of schema text the request matchers built from it write together
     * @param specCharacters          its own size, which its limit is a multiple of
     * @param plainObjectBodies       the response media types whose schema the spec wrote as a plain object, before
     *                                resolution could merge an {@code allOf} into one (compared by identity); a 2.0
     *                                spec converted to 3.0 has none. Only meaningful for a response: an equal request
     *                                body can be the same instance
     */
    public record LoadedSpec(OpenAPI openAPI, List<OpenAPILoadProblems.Problem> problems, long schemaCharacterLimit, Set<Schema<?>> schemasTooLargeToWrite, long matcherCharacters, long specCharacters, Set<MediaType> plainObjectBodies) {
    }

    public static void clearCache(String specUrlOrPayload) {
        openAPILRUCache.deleteIf(key -> key.specUrlOrPayload().equals(specUrlOrPayload));
        if (specUrlOrPayload != null) {
            LOAD_REFUSALS.forget(specUrlOrPayload);
        }
    }

    /**
     * Helper function that checks if the provided string is a reference to an API specification file
     * @param specUrlOrPayload - string that might contain an API specification file reference
     * @return <b>true</b> if the provided string ends with special file suffix, or is a single absolute http(s) or
     * file URL (such as Spring's {@code /v3/api-docs}, or a URL with a query string), whatever its suffix
     */
    public static boolean isSpecUrl(String specUrlOrPayload) {
        return specUrlOrPayload != null && (
            specUrlOrPayload.endsWith(".json") || specUrlOrPayload.endsWith(".yaml") || specUrlOrPayload.endsWith(".yml")
                || ABSOLUTE_URL.matcher(specUrlOrPayload).matches()
        );
    }

    /**
     * @param configuration the running server's configuration, whose forwardProxyBlockPrivateNetworks applies to the
     *                      spec URL, each remote $ref and each redirect fetched; null only where no server is running
     *                      (a client), for the global properties
     */
    public static OpenAPI buildOpenAPI(String specUrlOrPayload, MockServerLogger mockServerLogger, @Nullable Configuration configuration) {
        return loadOpenAPI(specUrlOrPayload, mockServerLogger, configuration, false).openAPI();
    }

    /**
     * As {@link #buildOpenAPI(String, MockServerLogger, Configuration)}, also returning the spec's advisory load problems.
     */
    public static LoadedSpec loadOpenAPI(String specUrlOrPayload, MockServerLogger mockServerLogger, @Nullable Configuration configuration) {
        return loadOpenAPI(specUrlOrPayload, mockServerLogger, configuration, false);
    }

    /**
     * For a JSON Schema the synthesizer wrapped in an OpenAPI document: the user loaded no spec, and valid JSON Schema
     * such as {@code $schema}, {@code const} or a list of types breaks OpenAPI 3.0 rules, so problems are not a WARN.
     * The parse is cached apart from spec loads, in a cache bounded by the schemas' total length, unless
     * {@code cache} is false, for a caller that caches its own result and so needs no copy of the parse kept.
     */
    static OpenAPI buildOpenAPIForInlineJsonSchema(String wrappedJsonSchema, MockServerLogger mockServerLogger, @Nullable Configuration configuration, boolean cache) {
        CacheKey cacheKey = new CacheKey(wrappedJsonSchema, InetAddressValidator.isEnabled(configuration), InetAddressValidator.hostPolicy(configuration), true, OpenAPIExpansionLimits.of(configuration), configuration);
        if (!cache || wrappedJsonSchema == null) {
            return parseGuarded(cacheKey, mockServerLogger).openAPI();
        }
        return inlineJsonSchemaCache.getOrCompute(cacheKey, key -> parseGuarded(key, mockServerLogger)).openAPI();
    }

    static OpenAPI buildOpenAPIForInlineJsonSchema(String wrappedJsonSchema, MockServerLogger mockServerLogger, @Nullable Configuration configuration) {
        return buildOpenAPIForInlineJsonSchema(wrappedJsonSchema, mockServerLogger, configuration, true);
    }

    /** Test seam: whether a parse of this spec is cached. */
    @VisibleForTesting
    public static boolean isCached(String specUrlOrPayload) {
        return openAPILRUCache.containsKeyMatching(key -> key.specUrlOrPayload().equals(specUrlOrPayload));
    }

    /**
     * @return how the WARN of an over-budget spec cache names a spec: a URL or path without its credentials, query or
     * fragment, or the length of a payload
     */
    static String describe(String spec) {
        if (spec.length() > 512 || spec.contains("\n") || spec.contains("{")) {
            return "a spec of " + spec.length() + " characters";
        }
        // a URL's query and fragment, then its credentials up to the last @ before its path (a password may hold a raw @), are left out
        return spec.replaceFirst("[?#].*", "").replaceFirst("//[^/?#]*@", "//");
    }

    /** Test seam: the estimated heap held by the cached spec parses. */
    static long specCacheBytes() {
        return openAPILRUCache.totalWeight();
    }

    /** Test seam: how many spec parses are cached. */
    static int specCacheEntries() {
        return openAPILRUCache.size();
    }

    /** Test seam: the total length of the inline JSON Schemas whose parses are cached. */
    static long inlineJsonSchemaCacheCharacters() {
        return inlineJsonSchemaCache.totalWeight();
    }

    /** Test seam: forget every cached inline JSON Schema parse. */
    static void clearInlineJsonSchemaCache() {
        inlineJsonSchemaCache.deleteIf(key -> true);
    }

    private static LoadedSpec parseGuarded(CacheKey key, MockServerLogger mockServerLogger) {
        long loadCpuSeconds = key.loadCpuSeconds();
        if (key.specUrlOrPayload() == null) {
            return SpecFetchGuard.whileParsing(key.blockPrivateNetworks(), key.hostPolicy(), () -> parseOpenAPI(null, mockServerLogger, key.inlineJsonSchema(), key.limits(), loadCpuSeconds));
        }
        return LOAD_REFUSALS.load(key.specUrlOrPayload(), key.withoutSpec(), loadCpuSeconds, () -> SpecFetchGuard.whileParsing(key.blockPrivateNetworks(), key.hostPolicy(),
            () -> BundledMetaSchemas.whileParsing(key.specUrlOrPayload(), () -> parseOpenAPI(key.specUrlOrPayload(), mockServerLogger, key.inlineJsonSchema(), key.limits(), loadCpuSeconds))));
    }

    private static LoadedSpec loadOpenAPI(String specUrlOrPayload, MockServerLogger mockServerLogger, @Nullable Configuration configuration, boolean inlineJsonSchema) {
        boolean blockPrivateNetworks = InetAddressValidator.isEnabled(configuration);
        ForwardTargetHostPolicy hostPolicy = InetAddressValidator.hostPolicy(configuration);
        OpenAPIExpansionLimits limits = OpenAPIExpansionLimits.of(configuration);
        if (specUrlOrPayload == null) {
            return SpecFetchGuard.whileParsing(blockPrivateNetworks, hostPolicy, () -> parseOpenAPI(null, mockServerLogger, inlineJsonSchema, limits, OpenAPIExpansionLimits.loadCpuSeconds(configuration)));
        }
        // getOrCompute parses an absent key once, and racing callers wait for and share that one OpenAPI. A
        // previous get-then-put allowed two threads to each parse and then mutate (operationId dedup) their own
        // copy and clobber the cache, racing on the shared instance.
        CacheKey cacheKey = new CacheKey(specUrlOrPayload, blockPrivateNetworks, hostPolicy, inlineJsonSchema, limits, configuration);
        return openAPILRUCache.getOrCompute(cacheKey, key -> parseGuarded(key, mockServerLogger));
    }

    /** where an operation's response body is, which a spec's resolution keeps though it may replace the objects there */
    record PlainObjectBodyLocation(boolean webhook, String path, String method, String status, String mediaType) {
    }

    /**
     * Finds, before the spec is resolved, each JSON-able response media type of a path or webhook operation, written
     * inline or through a {@code #/components/responses} or {@code #/components/pathItems} {@code $ref}, whose schema is
     * a plain {@code type: object} or a {@code $ref} chain to one, whose {@code additionalProperties}, when a schema, is
     * not a combinator either, because full resolution merges an {@code allOf} into a schema that looks like a plain
     * object but has lost its members' {@code required} and {@code not}. The model is not changed, because swagger-parser
     * shares or copies media types by equality while it resolves; see {@link #plainObjectBodies}.
     */
    static Set<PlainObjectBodyLocation> plainObjectBodyLocations(OpenAPI openAPI) {
        SchemaChains schemas = new SchemaChains(openAPI.getComponents() != null ? openAPI.getComponents().getSchemas() : null);
        ReferenceChains<ApiResponse> responses = new ReferenceChains<>(openAPI.getComponents() != null ? openAPI.getComponents().getResponses() : null, ApiResponse::get$ref, COMPONENT_RESPONSE_PREFIX);
        ReferenceChains<PathItem> pathItemsReferenced = new ReferenceChains<>(openAPI.getComponents() != null ? openAPI.getComponents().getPathItems() : null, PathItem::get$ref, COMPONENT_PATH_ITEM_PREFIX);
        Map<MediaType, Boolean> plainBodies = new IdentityHashMap<>();
        Set<PlainObjectBodyLocation> locations = new HashSet<>();
        for (boolean webhook : new boolean[]{false, true}) {
            Map<String, PathItem> pathItems = webhook ? openAPI.getWebhooks() : openAPI.getPaths();
            if (pathItems == null) {
                continue;
            }
            pathItems.forEach((path, written) -> {
                PathItem pathItem = written != null && mapOperations(written).isEmpty() ? pathItemsReferenced.resolve(written) : written;
                for (Pair<String, Operation> operation : pathItem == null ? List.<Pair<String, Operation>>of() : mapOperations(pathItem)) {
                    if (operation.getRight().getResponses() != null) {
                        operation.getRight().getResponses().forEach((status, writtenResponse) -> {
                            ApiResponse response = writtenResponse != null && writtenResponse.getContent() == null ? responses.resolve(writtenResponse) : writtenResponse;
                            if (response != null && response.getContent() != null) {
                                response.getContent().forEach((mediaType, body) -> {
                                    if (body != null && plainBodies.computeIfAbsent(body, shared -> plainObject(shared.getSchema(), schemas))) {
                                        locations.add(new PlainObjectBodyLocation(webhook, path, operation.getLeft(), status, mediaType));
                                    }
                                });
                            }
                        });
                    }
                }
            });
        }
        return locations;
    }

    /** follows each local {@code $ref} chain of one kind of component once, however many places refer to it */
    private static final class ReferenceChains<T> {
        private static final Object NONE = new Object();
        private final Map<String, T> components;
        private final Function<T, String> refOf;
        private final String prefix;
        private final Map<String, Object> targets = new HashMap<>();

        ReferenceChains(Map<String, T> components, Function<T, String> refOf, String prefix) {
            this.components = components;
            this.refOf = refOf;
            this.prefix = prefix;
        }

        /** @return what {@code written} refers to, itself when it is no {@code $ref}, or null for a cycle, a missing or a non-local target */
        @SuppressWarnings("unchecked")
        T resolve(T written) {
            String ref = refOf.apply(written);
            if (ref == null) {
                return written;
            }
            Set<String> chain = new LinkedHashSet<>();
            Object target;
            while (true) {
                if (targets.containsKey(ref)) {
                    target = targets.get(ref);
                    break;
                }
                T next = ref.startsWith(prefix) && components != null && chain.add(ref) ? components.get(ref.substring(prefix.length())) : null;
                if (next == null) {
                    target = NONE;
                    break;
                }
                ref = refOf.apply(next);
                if (ref == null) {
                    target = next;
                    break;
                }
            }
            for (String link : chain) {
                targets.put(link, target);
            }
            return target == NONE ? null : (T) target;
        }
    }

    /**
     * @return the resolved spec's response media types at {@code locations}, compared by identity, so that equal media
     * types elsewhere in the spec, such as a request body, are neither marked nor changed
     */
    static Set<MediaType> plainObjectBodies(OpenAPI openAPI, Set<PlainObjectBodyLocation> locations) {
        Set<MediaType> bodies = Collections.newSetFromMap(new IdentityHashMap<>());
        for (PlainObjectBodyLocation location : locations) {
            Map<String, PathItem> pathItems = location.webhook() ? openAPI.getWebhooks() : openAPI.getPaths();
            PathItem pathItem = pathItems != null ? pathItems.get(location.path()) : null;
            for (Pair<String, Operation> operation : pathItem == null ? List.<Pair<String, Operation>>of() : mapOperations(pathItem)) {
                ApiResponse response = operation.getLeft().equals(location.method()) && operation.getRight().getResponses() != null ? operation.getRight().getResponses().get(location.status()) : null;
                MediaType body = response != null && response.getContent() != null ? response.getContent().get(location.mediaType()) : null;
                if (body != null) {
                    bodies.add(body);
                }
            }
        }
        return Collections.unmodifiableSet(bodies);
    }

    private static boolean plainObject(Schema<?> schema, SchemaChains schemas) {
        Schema<?> referenced = schemas.notCombined(schema);
        if (referenced == null || !("object".equals(referenced.getType()) || Set.of("object").equals(referenced.getTypes()))) {
            return false;
        }
        return !(referenced.getAdditionalProperties() instanceof Schema<?> additional) || schemas.notCombined(additional) != null;
    }

    /** follows each {@code #/components/schemas} {@code $ref} chain once, however many schemas refer to it */
    private static final class SchemaChains {
        private static final Schema<?> NONE = new Schema<>();
        @SuppressWarnings("rawtypes")
        private final Map<String, Schema> schemas;
        private final Map<String, Schema<?>> ends = new HashMap<>();

        @SuppressWarnings("rawtypes")
        SchemaChains(Map<String, Schema> schemas) {
            this.schemas = schemas;
        }

        /**
         * @return the schema at the end of {@code schema}'s {@code #/components/schemas} {@code $ref} chain when no
         * schema on it is a combinator or {@code not}; else {@code null}, as for a cycle or a missing or non-local
         * target. Keywords beside a {@code $ref}, which OpenAPI 3.1 merges and 3.0 ignores, are left to
         * {@code ExampleBuilder} to judge on the resolved schema.
         */
        Schema<?> notCombined(Schema<?> schema) {
            Set<String> chain = new LinkedHashSet<>();
            Schema<?> current = schema;
            Schema<?> end;
            while (true) {
                if (current == null || current instanceof ComposedSchema || current.getAllOf() != null || current.getAnyOf() != null || current.getOneOf() != null || current.getNot() != null) {
                    end = NONE;
                    break;
                }
                String ref = current.get$ref();
                if (ref == null) {
                    end = current;
                    break;
                }
                if (ends.containsKey(ref)) {
                    end = ends.get(ref);
                    break;
                }
                if (!ref.startsWith(COMPONENT_SCHEMA_PREFIX) || schemas == null || !chain.add(ref)) {
                    end = NONE;
                    break;
                }
                current = schemas.get(ref.substring(COMPONENT_SCHEMA_PREFIX.length()));
            }
            for (String link : chain) {
                ends.put(link, end);
            }
            return end == NONE ? null : end;
        }
    }

    /**
     * When swagger-parser fully resolves an OpenAPI 3.0 spec it drops the {@code enum} of a schema whose {@code allOf}
     * it merges; this resolves as it does but keeps that enum in {@link ExampleBuilder#ENUM_EXTENSION}, for examples
     * only. An OpenAPI 3.1 spec keeps it, and is resolved as swagger-parser does.
     */
    static final class EnumKeepingResolver extends CheckedOpenAPIV3Parser.TimedResolver {
        EnumKeepingResolver(ParseOptions parseOptions) {
            super(parseOptions);
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public Schema resolveSchema(Schema schema) {
            Schema resolved = super.resolveSchema(schema);
            if (schema instanceof ComposedSchema && schema.getAllOf() != null && schema.getEnum() != null && resolved != null && resolved != schema && !(resolved instanceof ComposedSchema)) {
                List memberEnum = resolved.getEnum();
                resolved.setEnum(null);
                for (Object member : schema.getEnum()) {
                    resolved.addEnumItemObject(member);
                }
                List<?> ownEnum = new ArrayList<>(resolved.getEnum());
                resolved.setEnum(memberEnum);
                // the merged allOf members' enum also applies, so keep the values in both, when there are any
                if (memberEnum != null && ownEnum.stream().anyMatch(memberEnum::contains)) {
                    ownEnum.removeIf(member -> !memberEnum.contains(member));
                }
                resolved.addExtension(ExampleBuilder.ENUM_EXTENSION, ownEnum);
            }
            return resolved;
        }
    }

    private static LoadedSpec parseOpenAPI(String specUrlOrPayload, MockServerLogger mockServerLogger, boolean inlineJsonSchema, OpenAPIExpansionLimits limits, long loadCpuSeconds) {
        List<String> errorMessage = new ArrayList<>();
        SwaggerParseResult swaggerParseResult;
        CheckedOpenAPIV3Parser openAPIV3Parser = new CheckedOpenAPIV3Parser(limits);
        try {
            swaggerParseResult = OpenAPI31ResolutionBudget.whileParsing(limits, loadCpuSeconds, () -> readSpec(specUrlOrPayload, errorMessage, openAPIV3Parser));
        } catch (OpenAPISpecTooLargeException tooLarge) {
            throw OpenAPILoadRefusals.loadError(tooLarge);
        } catch (StackOverflowError tooDeep) {
            throw new IllegalArgumentException(OPEN_API_LOAD_ERROR + ", its schemas or $ref references are nested too deeply to resolve", tooDeep);
        } catch (Throwable throwable) {
            throw new IllegalArgumentException(OPEN_API_LOAD_ERROR + ", " + (errorMessage.stream().anyMatch(StringUtils::isNotBlank) ? OpenAPILoadProblems.describe(errorMessage) : throwable.getMessage()), throwable);
        }
        OpenAPI openAPI = swaggerParseResult != null ? swaggerParseResult.getOpenAPI() : null;
        if (openAPI == null) {
            if (errorMessage.stream().anyMatch(StringUtils::isNotBlank)) {
                throw new IllegalArgumentException(OPEN_API_LOAD_ERROR + ", " + OpenAPILoadProblems.describe(errorMessage));
            } else {
                throw new IllegalArgumentException(OPEN_API_LOAD_ERROR);
            }
        }
        List<OpenAPILoadProblems.Problem> problems = List.copyOf(OpenAPILoadProblems.problems(swaggerParseResult.getMessages()));
        logLoadProblems(problems, mockServerLogger, inlineJsonSchema);
        addMissingOperationIds(openAPI, mockServerLogger);
        OpenAPISchemaExpansion.Measured measured;
        try {
            measured = OpenAPISchemaExpansion.check(openAPI, limits, openAPIV3Parser.documentCharacters());
        } catch (IllegalArgumentException tooLarge) {
            throw new IllegalArgumentException(OPEN_API_LOAD_ERROR + ", " + tooLarge.getMessage(), tooLarge);
        }
        return new LoadedSpec(openAPI, problems, measured.limit(), measured.schemasTooLargeToWrite(), measured.matcherCharacters(), measured.specCharacters(), plainObjectBodies(openAPI, openAPIV3Parser.plainObjectBodyLocations()));
    }

    private static SwaggerParseResult readSpec(String specUrlOrPayload, List<String> errorMessage, CheckedOpenAPIV3Parser openAPIV3Parser) {
        SwaggerParseResult swaggerParseResult = null;
        List<AuthorizationValue> auths = null;
        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setResolveFully(true);
        parseOptions.setResolveCombinators(true);
        parseOptions.setSkipMatches(true);
        parseOptions.setAllowEmptyString(true);
        parseOptions.setCamelCaseFlattenNaming(true);

        if (OpenAPIParser.isSpecUrl(specUrlOrPayload)) {
            String location = specUrlOrPayload.replaceAll("\\\\", "/");
            for (SwaggerParserExtension extension : getExtensions()) {
                SwaggerParserExtension reader = checked(extension, openAPIV3Parser);
                swaggerParseResult = reader.readLocation(location, auths, parseOptions);
                openAPIV3Parser.throwIfRefused();
                OpenAPIYamlCheck.checkMessages(swaggerParseResult.getMessages());
                if (swaggerParseResult.getOpenAPI() != null) {
                    break;
                } else {
                    errorMessage.addAll(swaggerParseResult.getMessages());
                }
            }
        } else {
            swaggerParseResult = openAPIV3Parser.readContents(specUrlOrPayload, auths, parseOptions);
            openAPIV3Parser.throwIfRefused();
            OpenAPIYamlCheck.checkMessages(swaggerParseResult.getMessages());
            if (swaggerParseResult.getOpenAPI() == null) {
                errorMessage.addAll(swaggerParseResult.getMessages());
            }
        }
        return swaggerParseResult;
    }

    /**
     * The checked counterpart of each of swagger-parser's readers; the Swagger 2 one is named rather than referenced,
     * so the class is only loaded where swagger-parser's Swagger 2 converter is present.
     */
    private static SwaggerParserExtension checked(SwaggerParserExtension extension, CheckedOpenAPIV3Parser checks) {
        if (extension.getClass() == OpenAPIV3Parser.class) {
            return checks;
        }
        if (extension.getClass().getName().equals(SWAGGER_2_CONVERTER)) {
            return new CheckedSwaggerConverter(checks);
        }
        return extension;
    }

    /**
     * swagger-parser still returns a usable spec alongside these messages, so they are advisory: the spec loads and
     * the problems are logged once, when the spec is parsed (not on each cache hit).
     */
    private static void logLoadProblems(List<OpenAPILoadProblems.Problem> problems, MockServerLogger mockServerLogger, boolean inlineJsonSchema) {
        Level level = inlineJsonSchema ? Level.DEBUG : Level.WARN;
        if (mockServerLogger != null && !problems.isEmpty() && mockServerLogger.isEnabledForInstance(level)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(level)
                    .setMessageFormat(inlineJsonSchema ? INLINE_JSON_SCHEMA_PROBLEMS : SPEC_PROBLEMS)
                    .setArguments(OpenAPILoadProblems.describeProblems(problems))
            );
        }
    }

    /**
     * Ensures every operation has a non-blank, globally-unique operationId.
     *
     * <p>Operation ids key the converter's selection maps (and the stable expectation ids), so a
     * collision silently conflates two distinct operations. We therefore enforce global uniqueness
     * across <em>all</em> paths and webhooks in a single pass:
     * <ol>
     *   <li>author-supplied operationIds are reserved first so synthesized ids never steal one;</li>
     *   <li>blank operationIds are synthesized as {@code "<METHOD> <path>"} (paths) or
     *       {@code "<METHOD> webhook:<name>"} (webhooks);</li>
     *   <li>any id (author-supplied duplicate or colliding synthesized id) that has already been
     *       seen is disambiguated deterministically by appending {@code " (2)"}, {@code " (3)"}, …,
     *       and a WARN is logged for genuine duplicates so the conflation is visible.</li>
     * </ol>
     * A unique author-supplied operationId is always left unchanged.
     */
    private static void addMissingOperationIds(OpenAPI openAPI, MockServerLogger mockServerLogger) {
        Set<String> seenOperationIds = new HashSet<>();
        // First pass: reserve all author-supplied (non-blank) operationIds so that synthesized ids
        // are never allowed to collide with an id the author explicitly chose. A genuine duplicate
        // among author-supplied ids is disambiguated (and warned) in this pass too.
        reserveAuthoredOperationIds(openAPI.getPaths() != null ? openAPI.getPaths().values() : null, seenOperationIds, mockServerLogger);
        if (openAPI.getWebhooks() != null) {
            reserveAuthoredOperationIds(openAPI.getWebhooks().values(), seenOperationIds, mockServerLogger);
        }
        // Second pass: synthesize ids for operations with a blank operationId, disambiguating against
        // everything reserved/synthesized so far.
        if (openAPI.getPaths() != null) {
            openAPI.getPaths().forEach((path, pathItem) -> synthesizeOperationIds(pathItem, path, false, seenOperationIds, mockServerLogger));
        }
        if (openAPI.getWebhooks() != null) {
            openAPI.getWebhooks().forEach((webhookName, pathItem) -> synthesizeOperationIds(pathItem, webhookName, true, seenOperationIds, mockServerLogger));
        }
    }

    private static void reserveAuthoredOperationIds(java.util.Collection<PathItem> pathItems, Set<String> seenOperationIds, MockServerLogger mockServerLogger) {
        if (pathItems == null) {
            return;
        }
        for (PathItem pathItem : pathItems) {
            for (Pair<String, Operation> stringOperationPair : mapOperations(pathItem)) {
                Operation operation = stringOperationPair.getRight();
                String operationId = operation.getOperationId();
                if (isNotBlank(operationId)) {
                    operation.setOperationId(ensureUnique(operationId, seenOperationIds, mockServerLogger));
                }
            }
        }
    }

    private static void synthesizeOperationIds(PathItem pathItem, String name, boolean webhook, Set<String> seenOperationIds, MockServerLogger mockServerLogger) {
        for (Pair<String, Operation> stringOperationPair : mapOperations(pathItem)) {
            Operation operation = stringOperationPair.getRight();
            if (isBlank(operation.getOperationId())) {
                String synthesized = stringOperationPair.getLeft() + (webhook ? " webhook:" + name : " " + name);
                operation.setOperationId(ensureUnique(synthesized, seenOperationIds, mockServerLogger));
            }
        }
    }

    /**
     * Returns {@code candidate} if unseen, otherwise the first {@code "candidate (n)"} (n>=2) not yet
     * seen, registering the chosen id in {@code seenOperationIds}. A collision is logged at WARN.
     */
    private static String ensureUnique(String candidate, Set<String> seenOperationIds, MockServerLogger mockServerLogger) {
        if (seenOperationIds.add(candidate)) {
            return candidate;
        }
        int suffix = 2;
        String disambiguated;
        do {
            disambiguated = candidate + " (" + suffix + ")";
            suffix++;
        } while (!seenOperationIds.add(disambiguated));
        if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.WARN)) {
            mockServerLogger.logEvent(
                new org.mockserver.log.model.LogEntry()
                    .setLogLevel(org.slf4j.event.Level.WARN)
                    .setMessageFormat("duplicate OpenAPI operationId {} - disambiguating to {} to avoid conflating distinct operations")
                    .setArguments(candidate, disambiguated)
            );
        }
        return disambiguated;
    }

    public static List<Pair<String, Operation>> mapOperations(PathItem pathItem) {
        List<Pair<String, Operation>> allOperations = new ArrayList<>();
        if (pathItem.getGet() != null) {
            allOperations.add(new ImmutablePair<>("GET", pathItem.getGet()));
        }
        if (pathItem.getPut() != null) {
            allOperations.add(new ImmutablePair<>("PUT", pathItem.getPut()));
        }
        if (pathItem.getPost() != null) {
            allOperations.add(new ImmutablePair<>("POST", pathItem.getPost()));
        }
        if (pathItem.getPatch() != null) {
            allOperations.add(new ImmutablePair<>("PATCH", pathItem.getPatch()));
        }
        if (pathItem.getDelete() != null) {
            allOperations.add(new ImmutablePair<>("DELETE", pathItem.getDelete()));
        }
        if (pathItem.getHead() != null) {
            allOperations.add(new ImmutablePair<>("HEAD", pathItem.getHead()));
        }
        if (pathItem.getOptions() != null) {
            allOperations.add(new ImmutablePair<>("OPTIONS", pathItem.getOptions()));
        }
        if (pathItem.getTrace() != null) {
            allOperations.add(new ImmutablePair<>("TRACE", pathItem.getTrace()));
        }
        return allOperations;
    }
}
