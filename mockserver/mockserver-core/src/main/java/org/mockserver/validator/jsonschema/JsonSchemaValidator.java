package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.hash.Hashing;
import com.networknt.schema.AbsoluteIri;
import com.networknt.schema.Error;
import com.networknt.schema.ExecutionConfig;
import com.networknt.schema.ExecutionContext;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.PathType;
import org.mockserver.cache.HeapShare;
import org.mockserver.cache.LRUCache;
import org.mockserver.cache.RetainedSize;
import org.mockserver.cache.WeightedLRUCache;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.file.FileReader;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.ObjectWithReflectiveEqualsHashCodeToString;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.Validator;
import org.mockserver.version.Version;
import org.slf4j.event.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.character.Character.NEW_LINE;

/**
 * @author jamesdbloom
 */
public class JsonSchemaValidator extends ObjectWithReflectiveEqualsHashCodeToString implements Validator<String> {

    /**
     * What {@link #isValidWithoutReport} gives for invalid JSON.
     */
    public static final String ERRORS_NOT_REPORTED = "validation errors not reported";
    public static final String OPEN_API_SPECIFICATION_URL = "OpenAPI Specification: https://app.swaggerhub.com/apis/jamesdbloom/mock-server-openapi/" + Version.getMajorMinorVersion() + ".x" + NEW_LINE +
        "Documentation: https://mock-server.com/mock_server/creating_expectations.html";

    /**
     * System property opt-in to allow remote {@code $ref} resolution in JSON schemas.
     * <p>
     * SECURITY: by default MockServer blocks resolution of remote {@code $ref}s
     * (http, https, ftp and external file URIs) when matching a request/response body
     * against a JSON Schema, to avoid an SSRF / unexpected-network-fetch risk where a
     * schema could cause the server to fetch arbitrary external resources. Schemas that
     * use only internal references ({@code #/...}) and inline definitions are unaffected.
     * <p>
     * Set {@code -Dmockserver.jsonSchemaAllowRemoteRefs=true} to opt in to remote
     * {@code $ref} resolution for the rare case where it is genuinely required.
     */
    public static final String JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY = "mockserver.jsonSchemaAllowRemoteRefs";
    /**
     * Default for {@code maxJsonSchemaErrorCharacters}: the most characters of error text one validation formats.
     */
    public static final long DEFAULT_MAX_ERROR_CHARACTERS = 1_000_000L;
    private static final Map<String, String> schemaCache = new ConcurrentHashMap<>();
    // using draft 07 as default due to TLS issues downloading draft 2019-09 which causes errors
    private static final SpecificationVersion DEFAULT_JSON_SCHEMA_VERSION = SpecificationVersion.DRAFT_7;
    private final MockServerLogger mockServerLogger;
    private final Class<?> type;
    private final String schema;
    private final JsonNode schemaJsonNode;
    private Schema validator;
    /** never fetch a remote or file {@code $ref}, whatever {@link #JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY} says */
    private final boolean localRefsOnly;
    private final static ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();

    /**
     * Immutable, thread-safe holder for the result of compiling a schema once: the resolved schema
     * string, its parsed {@link JsonNode}, and the compiled networknt {@link Schema}. A networknt
     * {@link Schema} is immutable and safe for concurrent {@code validate} calls, so a single holder
     * can be shared across request threads. Caching this holder — rather than a whole
     * {@link JsonSchemaValidator} — keeps each request's validator instance (and therefore its
     * {@code mockServerLogger} and the post-construction {@code validator}-field reassignment in the
     * rare "Unknown MetaSchema" recovery branch) thread-confined, so cached reuse is byte-for-byte
     * equivalent to constructing a fresh validator per request.
     */
    private static final class CompiledSchema {
        private final String schema;
        private final JsonNode schemaJsonNode;
        private final Schema validator;
        private final boolean localRefsOnly;

        private CompiledSchema(String schema, JsonNode schemaJsonNode, Schema validator, boolean localRefsOnly) {
            this.schema = schema;
            this.schemaJsonNode = schemaJsonNode;
            this.validator = validator;
            this.localRefsOnly = localRefsOnly;
        }
    }

    /**
     * Caches the compiled-schema holder keyed by the SHA-256 of the schema JSON. Compiling a networknt
     * {@link Schema}/{@link SchemaRegistry} is expensive and allocation-heavy and was previously
     * repeated per request on the OpenAPI request/response validation hot path even though the
     * operation schema never changes. Keying by schema <em>content</em> (not operationId/spec) means
     * identical schemas — within one spec or across specs — share a single compilation with no
     * cross-spec collisions. Each entry is weighed by the heap its compilation holds, and the cache should fit in a
     * quarter of {@code openAPICacheHeapPercentage} of the maximum heap (a thirty-second by default) and holds at most
     * 250 entries for 30 minutes after each use, matching {@code OpenAPIParser}; a compilation used within those 30
     * minutes is never dropped for its weight, so one in use is not compiled again for each request. It is thread-safe
     * and participates in {@link LRUCache#clearAllCaches()}. Schemas longer than {@link #LARGE_SCHEMA_CHARACTERS} go
     * to a separate cache of a few entries, with the same budget.
     */
    private final static WeightedLRUCache<String, CompiledSchema> COMPILED_SCHEMA_CACHE = compiledSchemaCache(250);
    static final int LARGE_SCHEMA_CHARACTERS = 2_000_000;
    private final static WeightedLRUCache<String, CompiledSchema> LARGE_COMPILED_SCHEMA_CACHE = compiledSchemaCache(4);

    private static WeightedLRUCache<String, CompiledSchema> compiledSchemaCache(int maxEntries) {
        return new WeightedLRUCache<>(maxEntries, HeapShare::compiledSchemaCacheBytes, java.util.concurrent.TimeUnit.MINUTES.toMillis(30),
            (String key, CompiledSchema compiled) -> RetainedSize.estimate(HeapShare.compiledSchemaCacheBytes(), key, compiled.schema, compiled.schemaJsonNode, compiled.validator), true,
            HeapShare.<String>warning("compiled JSON Schemas", key -> "a schema of hash " + key));
    }

    /** Test seam: the estimated heap held by the compiled schemas cached, in both caches. */
    @VisibleForTesting
    public static long compiledSchemaCacheBytes() {
        return COMPILED_SCHEMA_CACHE.totalWeight() + LARGE_COMPILED_SCHEMA_CACHE.totalWeight();
    }

    /** Test seam: how many compiled schemas are cached, in both caches. */
    @VisibleForTesting
    public static int compiledSchemaCacheEntries() {
        return COMPILED_SCHEMA_CACHE.size() + LARGE_COMPILED_SCHEMA_CACHE.size();
    }

    /**
     * Returns a {@link JsonSchemaValidator} for {@code schemaJson} that reuses a cached one-time
     * compilation of the schema when the same content has been seen before. The returned validator is
     * behaviour-identical to {@code new JsonSchemaValidator(logger, schemaJson)} for the same input —
     * same validation outcomes and error messages, the caller's own {@code logger}, and an independent
     * per-call instance — only the expensive {@code Schema}/{@code SchemaRegistry} compilation is
     * elided on a cache hit. Intended for the per-request OpenAPI validation path.
     */
    public static JsonSchemaValidator cachedJsonSchemaValidator(MockServerLogger mockServerLogger, String schemaJson) {
        String key = Hashing.sha256().hashString(schemaJson, java.nio.charset.StandardCharsets.UTF_8).toString();
        WeightedLRUCache<String, CompiledSchema> cache = schemaJson.length() > LARGE_SCHEMA_CHARACTERS ? LARGE_COMPILED_SCHEMA_CACHE : COMPILED_SCHEMA_CACHE;
        CompiledSchema compiled = cache.getOrCompute(key, k -> {
            // compile exactly as the (MockServerLogger, String) constructor does — same resolution,
            // same registry selection, same getSchema call — but store the result for reuse. A detached
            // logger is used only for any compile-time logging; per-call validation logging still uses
            // the caller's logger via the wrapper instance below.
            JsonSchemaValidator built = new JsonSchemaValidator(new MockServerLogger(), schemaJson);
            return new CompiledSchema(built.schema, built.schemaJsonNode, built.validator, false);
        });
        // wrap a fresh, thread-confined instance around the shared immutable compilation, carrying the
        // caller's logger so error-log routing is identical to constructing a validator per request
        return new JsonSchemaValidator(mockServerLogger, compiled);
    }

    /**
     * As {@link #cachedJsonSchemaValidator}, but never fetching a remote or file {@code $ref}, even when
     * {@link #JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY} allows it, so such a {@code $ref} fails validation.
     */
    public static JsonSchemaValidator cachedLocalRefsOnlyJsonSchemaValidator(MockServerLogger mockServerLogger, String schemaJson) {
        String key = "local-refs-only:" + Hashing.sha256().hashString(schemaJson, java.nio.charset.StandardCharsets.UTF_8);
        WeightedLRUCache<String, CompiledSchema> cache = schemaJson.length() > LARGE_SCHEMA_CHARACTERS ? LARGE_COMPILED_SCHEMA_CACHE : COMPILED_SCHEMA_CACHE;
        CompiledSchema compiled = cache.getOrCompute(key, k -> {
            JsonSchemaValidator built = new JsonSchemaValidator(new MockServerLogger(), schemaJson, true);
            return new CompiledSchema(built.schema, built.schemaJsonNode, built.validator, true);
        });
        return new JsonSchemaValidator(mockServerLogger, compiled);
    }

    private JsonSchemaValidator(MockServerLogger mockServerLogger, String schema, boolean localRefsOnly) {
        this.mockServerLogger = mockServerLogger;
        this.type = null;
        this.localRefsOnly = localRefsOnly;
        this.schema = schema;
        this.schemaJsonNode = getSchemaJsonNode();
        // strict JSON from the lenient parse, as the constructor given a parsed node does
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(loadable(this.schemaJsonNode.toString()), InputFormat.JSON);
    }

    private JsonSchemaValidator(MockServerLogger mockServerLogger, CompiledSchema compiled) {
        this.mockServerLogger = mockServerLogger;
        this.type = null;
        this.schema = compiled.schema;
        this.schemaJsonNode = compiled.schemaJsonNode;
        this.validator = compiled.validator;
        this.localRefsOnly = compiled.localRefsOnly;
    }

    /**
     * A validator of {@code compiled}'s schema that logs to {@code mockServerLogger}, sharing {@code compiled}'s
     * compilation.
     */
    protected JsonSchemaValidator(JsonSchemaValidator compiled, MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
        this.type = compiled.type;
        this.schema = compiled.schema;
        this.schemaJsonNode = compiled.schemaJsonNode;
        this.validator = compiled.validator;
        this.localRefsOnly = compiled.localRefsOnly;
    }

    public JsonSchemaValidator(MockServerLogger mockServerLogger, String schema) {
        this.mockServerLogger = mockServerLogger;
        this.type = null;
        this.localRefsOnly = false;
        if (schema.trim().endsWith(".json")) {
            this.schema = FileReader.readFileFromClassPathOrPath(schema);
        } else if (schema.trim().endsWith("}")) {
            this.schema = schema;
        } else {
            throw new IllegalArgumentException("a JSON schema must be an object, or a path to a .json file; true and false are not supported here");
        }
        this.schemaJsonNode = getSchemaJsonNode();
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(loadable(this.schema), InputFormat.JSON);
    }

    public JsonSchemaValidator(MockServerLogger mockServerLogger, String schema, JsonNode schemaJsonNode) {
        this.mockServerLogger = mockServerLogger;
        this.type = null;
        this.localRefsOnly = false;
        this.schema = schema;
        this.schemaJsonNode = schemaJsonNode;
        // use the pre-parsed JsonNode serialized to strict JSON for schema loading,
        // because the raw schema string may contain non-JSON prefixes (e.g. "!" for notted schemas)
        String schemaJson = schemaJsonNode != null ? schemaJsonNode.toString() : this.schema;
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(loadable(schemaJson), InputFormat.JSON);
    }

    public JsonSchemaValidator(MockServerLogger mockServerLogger, Class<?> type, String routePath, String mainSchemeFile, String... referenceFiles) {
        this.mockServerLogger = mockServerLogger;
        this.type = type;
        this.localRefsOnly = false;
        if (!schemaCache.containsKey(mainSchemeFile)) {
            schemaCache.put(mainSchemeFile, addReferencesIntoSchema(routePath, mainSchemeFile, referenceFiles));
        }
        this.schema = schemaCache.get(mainSchemeFile);
        this.schemaJsonNode = getSchemaJsonNode();
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(this.schema, InputFormat.JSON);
    }

    /**
     * {@code schemaJson} without its {@code $schema} when that names no draft the library has and could not be
     * fetched, so the default draft applies (see {@link JsonSchemaDefinitionChecker#isUnloadableDialect}).
     */
    private String loadable(String schemaJson) {
        if (schemaJsonNode instanceof ObjectNode && JsonSchemaDefinitionChecker.isUnloadableDialect(schemaJsonNode.get("$schema"), allowRemoteRefs())) {
            ObjectNode withoutDialect = ((ObjectNode) schemaJsonNode).deepCopy();
            withoutDialect.remove("$schema");
            return withoutDialect.toString();
        }
        return schemaJson;
    }

    private static final SchemaRegistryConfig SCHEMA_REGISTRY_CONFIG = SchemaRegistryConfig.builder()
        .pathType(PathType.JSON_PATH)
        .build();

    private SchemaRegistry getSchemaRegistry(JsonNode schema) {
        if (schema != null) {
            JsonNode metaSchema = schema.get("$schema");
            if (metaSchema != null) {
                String metaSchemaValue = metaSchema.textValue();
                if (isNotBlank(metaSchemaValue)) {
                    return getSchemaRegistry(metaSchemaValue);
                }
            }
        }
        return createSchemaRegistry(DEFAULT_JSON_SCHEMA_VERSION, allowRemoteRefs());
    }

    private SchemaRegistry getSchemaRegistry(String metaSchemaValue) {
        return createSchemaRegistry(registryVersion(metaSchemaValue), allowRemoteRefs());
    }

    // the default draft of the registry a schema with this $schema is compiled with
    static SpecificationVersion registryVersion(String metaSchemaValue) {
        if (metaSchemaValue.contains("draft-03") || metaSchemaValue.contains("draft-04")) {
            return SpecificationVersion.DRAFT_4;
        } else if (metaSchemaValue.contains("draft-05") || metaSchemaValue.contains("draft-06")) {
            return SpecificationVersion.DRAFT_6;
        } else if (metaSchemaValue.contains("draft-07")) {
            return SpecificationVersion.DRAFT_7;
        } else if (metaSchemaValue.contains("draft/2019-09")) {
            return SpecificationVersion.DRAFT_2019_09;
        }
        return DEFAULT_JSON_SCHEMA_VERSION;
    }

    // SECURITY: schemes that the IriResourceLoader would fetch over the network or from
    // the local filesystem. Blocking these prevents a schema $ref from triggering an
    // outbound request (SSRF) or reading an arbitrary local file during body matching.
    private static final Set<String> BLOCKED_REF_SCHEMES = new HashSet<>(Arrays.asList(
        "http", "https", "ftp", "ftps", "file", "jar"
    ));

    /**
     * Whether remote {@code $ref} resolution is currently permitted, read at
     * validator-build time from {@link #JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY}.
     */
    static boolean isRemoteRefsAllowed() {
        return Boolean.parseBoolean(System.getProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "false"));
    }

    private boolean allowRemoteRefs() {
        return !localRefsOnly && isRemoteRefsAllowed();
    }

    static SchemaRegistry createSchemaRegistry(SpecificationVersion version, boolean allowRemoteRefs) {
        return SchemaRegistry.withDefaultDialect(version, builder -> {
            builder.schemaRegistryConfig(SCHEMA_REGISTRY_CONFIG);
            if (allowRemoteRefs) {
                // opt-in: register the IriResourceLoader so remote/file $refs are fetched
                builder.schemaLoader(schemaLoader -> schemaLoader.fetchRemoteResources());
            } else {
                // secure default: never fetch remote/file $refs. The networknt default
                // SchemaLoader already omits the IriResourceLoader, but we also install an
                // explicit block predicate so any remote/external-file $ref is rejected with
                // a clear error (treated as unresolved) rather than silently fetched — this
                // keeps the control independent of the library's default behaviour.
                builder.schemaLoader(schemaLoader -> schemaLoader.block(JsonSchemaValidator::isRemoteRef));
            }
        });
    }

    static boolean isRemoteRef(AbsoluteIri absoluteIri) {
        if (absoluteIri == null) {
            return false;
        }
        String scheme = absoluteIri.getScheme();
        if (scheme == null || !BLOCKED_REF_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            return false;
        }
        // The standard JSON Schema meta-schemas (e.g. http(s)://json-schema.org/draft-07/schema)
        // are NOT fetched over the network — the library re-maps them to bundled classpath
        // resources — so they must not be blocked or all validation would fail.
        String iri = absoluteIri.toString().toLowerCase(Locale.ROOT);
        return !iri.startsWith("http://json-schema.org/") && !iri.startsWith("https://json-schema.org/");
    }

    private JsonNode getSchemaJsonNode() {
        try {
            return OBJECT_MAPPER.readTree(this.schema);
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception loading JSON Schema " + throwable.getMessage())
                    .setThrowable(throwable)
            );
            throw new RuntimeException("Unable to parse JSON schema", throwable);
        }
    }

    public String getSchema() {
        return schema;
    }

    private String addReferencesIntoSchema(String routePath, String mainSchemeFile, String... referenceFiles) {
        String combinedSchema = "";
        try {
            ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            JsonNode jsonSchema = objectMapper.readTree(FileReader.readFileFromClassPathOrPath(routePath + mainSchemeFile + ".json"));
            JsonNode definitions = jsonSchema.get("definitions");
            if (definitions instanceof ObjectNode) {
                for (String definitionName : referenceFiles) {
                    JsonNode definition = objectMapper.readTree(FileReader.readFileFromClassPathOrPath(routePath + definitionName + ".json"));
                    ((ObjectNode) definitions).set(
                        definitionName,
                        definition
                    );
                    if (definition != null && definition.get("definitions") != null) {
                        definition.get("definitions").properties()
                            .forEach(stringJsonNodeEntry -> ((ObjectNode) definitions).set(stringJsonNodeEntry.getKey(), stringJsonNodeEntry.getValue()));
                    }
                }
            }
            combinedSchema = ObjectMapperFactory
                .createObjectMapper(true, false)
                .writeValueAsString(jsonSchema);
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception loading JSON Schema " + throwable.getMessage())
                    .setThrowable(throwable)
            );
        }
        return combinedSchema;
    }

    @Override
    public String isValid(String json) {
        return isValid(json, true);
    }

    public String isValid(String json, boolean addOpenAPISpecificationMessage) {
        return report(json, false, SchemaProblems.SHOW_VALUES).text(addOpenAPISpecificationMessage ? OPEN_API_SPECIFICATION_URL : null);
    }

    /**
     * As {@link #isValid(String, boolean)} with no OpenAPI message, each value the report quotes shown as
     * {@code foundValues} allows (see {@link SchemaProblems#showString}).
     */
    public String isValid(String json, UnaryOperator<String> foundValues) {
        return report(json, false, foundValues).text(null);
    }

    /**
     * As {@link #isValid(String, boolean)}, but a validation that fails without deciding, such as a
     * {@code $ref} that cannot be resolved, throws rather than reporting the document invalid. A
     * document that is not JSON is still reported invalid.
     *
     * @return an empty string when {@code json} is valid, otherwise why it is invalid
     */
    public String validate(String json, boolean addOpenAPISpecificationMessage) {
        return report(json, true, SchemaProblems.SHOW_VALUES).text(addOpenAPISpecificationMessage ? OPEN_API_SPECIFICATION_URL : null);
    }

    /**
     * The problems that make {@code json} invalid, each value it quotes shown as {@code foundValues} allows (see
     * {@link SchemaProblems#showString}); a validation that fails without deciding throws, as {@link #validate} does.
     */
    public SchemaProblemReport report(String json, UnaryOperator<String> foundValues) {
        return report(json, true, foundValues);
    }

    /**
     * As {@link #report(String, UnaryOperator)}, but a validation that fails without deciding gives an
     * {@code UNDECIDED} problem, as {@link #isValid(String, boolean)} reports it, rather than throwing.
     */
    public SchemaProblemReport reportWithoutThrowing(String json, UnaryOperator<String> foundValues) {
        return report(json, false, foundValues);
    }

    /**
     * As {@link #isValid(String, boolean)} with no OpenAPI message, except that an invalid {@code json} gives
     * {@link #ERRORS_NOT_REPORTED} rather than a report, so it is empty exactly when that report would be.
     */
    public String isValidWithoutReport(String json) {
        return validateWithoutReport(json, false);
    }

    /**
     * As {@link #validate(String, boolean)} with no OpenAPI message, except that an invalid {@code json} gives
     * {@link #ERRORS_NOT_REPORTED} rather than a report; a validation that fails without deciding still throws.
     */
    public String validateWithoutReport(String json) {
        return validateWithoutReport(json, true);
    }

    private String validateWithoutReport(String json, boolean throwUndecided) {
        if (isNotBlank(json)) {
            try {
                return errors(json, true).isEmpty() ? "" : ERRORS_NOT_REPORTED;
            } catch (Throwable throwable) {
                undecidedOrNotJson(throwable, throwUndecided);
                return ERRORS_NOT_REPORTED;
            }
        }
        return "";
    }

    private SchemaProblemReport report(String json, boolean throwUndecided, UnaryOperator<String> foundValues) {
        if (isNotBlank(json)) {
            List<Error> errors;
            try {
                errors = errors(json, true);
            } catch (Throwable throwable) {
                undecidedOrNotJson(throwable, throwUndecided);
                return SchemaProblemReport.of(throwable instanceof JsonProcessingException ? SchemaProblems.notJson((JsonProcessingException) throwable, foundValues) : SchemaProblems.undecided(throwable));
            }
            if (type != null) {
                return ExpectationSchemaHints.report(errors, foundValues, ConfigurationProperties.maxJsonSchemaErrorCharacters(), type, validator);
            }
            return NetworkntSchemaProblems.report(errors, foundValues, ConfigurationProperties.maxJsonSchemaErrorCharacters(), null, validator);
        }
        return SchemaProblemReport.valid();
    }

    /**
     * Logs {@code throwable}, then rethrows it when {@code throwUndecided} and it is not Jackson's, for a document
     * that is not JSON (the only checked exception validation throws).
     */
    private void undecidedOrNotJson(Throwable throwable, boolean throwUndecided) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setMessageFormat("exception validating JSON")
                .setThrowable(throwable)
        );
        if (throwUndecided && throwable instanceof RuntimeException) {
            throw (RuntimeException) throwable;
        }
        if (throwUndecided && throwable instanceof java.lang.Error) {
            throw (java.lang.Error) throwable;
        }
    }

    /**
     * @param allowMetaSchemaRetry when true, a one-shot "Unknown MetaSchema" failure rebuilds the
     *                             validator against the dialect named in the error and retries exactly
     *                             once (with this flag false), so a retry that also fails propagates
     *                             instead of recursing unboundedly.
     */
    private List<Error> errors(String json, boolean allowMetaSchemaRetry) throws JsonProcessingException {
        try {
            // parse with MockServer's lenient ObjectMapper (unquoted fields, comments, etc.)
            // then serialize back to strict JSON for the json-schema-validator 3.x parser
            String strictJson = OBJECT_MAPPER.writeValueAsString(OBJECT_MAPPER.readTree(json));
            return validator.validate(executionContext(validator), strictJson, InputFormat.JSON);
        } catch (RuntimeException runtimeException) {
            if (allowMetaSchemaRetry && isNotBlank(runtimeException.getMessage()) && runtimeException.getMessage().contains("Unknown MetaSchema")) {
                validator = getSchemaRegistry(runtimeException.getMessage()).getSchema(this.schema, InputFormat.JSON);
                return errors(json, false);
            }
            throw runtimeException;
        }
    }

    /**
     * The context {@link Schema#createExecutionContext()} would build, except that its error lists keep a bounded
     * number of errors (see {@link CappedErrorsExecutionContext}).
     */
    static ExecutionContext executionContext(Schema schema) {
        SchemaRegistryConfig config = schema.getSchemaContext().getSchemaRegistryConfig();
        ExecutionContext executionContext = new CappedErrorsExecutionContext(ExecutionConfig.builder()
            .locale(config.getLocale())
            .formatAssertionsEnabled(config.getFormatAssertionsEnabled())
            .failFast(config.isFailFast())
            .build());
        if (config.getExecutionContextCustomizer() != null) {
            config.getExecutionContextCustomizer().customize(executionContext, schema.getSchemaContext());
        }
        return executionContext;
    }

    /**
     * How to see the errors a report left out, for a report limited to {@code maxCharacters}.
     */
    public static String raiseLimitToShowMore(long maxCharacters) {
        return "raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above " + maxCharacters + " to show more";
    }

}
