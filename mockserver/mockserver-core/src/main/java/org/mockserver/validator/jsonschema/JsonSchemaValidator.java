package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.base.Joiner;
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
import org.apache.commons.lang3.StringUtils;
import org.mockserver.cache.LRUCache;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.file.FileReader;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.ObjectWithReflectiveEqualsHashCodeToString;
import org.mockserver.model.RequestDefinition;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.Validator;
import org.mockserver.version.Version;
import org.slf4j.event.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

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
     * cross-spec collisions. The cache is bounded (250 entries / 30 minute TTL, matching
     * {@code OpenAPIParser}), thread-safe, and participates in {@link LRUCache#clearAllCaches()}.
     * Schemas longer than {@link #LARGE_SCHEMA_CHARACTERS} go to a separate cache of a few entries, so what
     * the caches keep is bounded by size as well as by count.
     */
    private final static LRUCache<String, CompiledSchema> COMPILED_SCHEMA_CACHE =
        new LRUCache<>(new MockServerLogger(), 250, java.util.concurrent.TimeUnit.MINUTES.toMillis(30));
    static final int LARGE_SCHEMA_CHARACTERS = 2_000_000;
    private final static LRUCache<String, CompiledSchema> LARGE_COMPILED_SCHEMA_CACHE =
        new LRUCache<>(new MockServerLogger(), 4, java.util.concurrent.TimeUnit.MINUTES.toMillis(30));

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
        LRUCache<String, CompiledSchema> cache = schemaJson.length() > LARGE_SCHEMA_CHARACTERS ? LARGE_COMPILED_SCHEMA_CACHE : COMPILED_SCHEMA_CACHE;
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
        LRUCache<String, CompiledSchema> cache = schemaJson.length() > LARGE_SCHEMA_CHARACTERS ? LARGE_COMPILED_SCHEMA_CACHE : COMPILED_SCHEMA_CACHE;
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
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(this.schemaJsonNode.toString(), InputFormat.JSON);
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
            throw new IllegalArgumentException("Schema must either be a path reference to a *.json file or a json string");
        }
        this.schemaJsonNode = getSchemaJsonNode();
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(this.schema, InputFormat.JSON);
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
        this.validator = getSchemaRegistry(this.schemaJsonNode).getSchema(schemaJson, InputFormat.JSON);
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
        if (metaSchemaValue.contains("draft-03") || metaSchemaValue.contains("draft-04")) {
            return createSchemaRegistry(SpecificationVersion.DRAFT_4, allowRemoteRefs());
        } else if (metaSchemaValue.contains("draft-05") || metaSchemaValue.contains("draft-06")) {
            return createSchemaRegistry(SpecificationVersion.DRAFT_6, allowRemoteRefs());
        } else if (metaSchemaValue.contains("draft-07")) {
            return createSchemaRegistry(SpecificationVersion.DRAFT_7, allowRemoteRefs());
        } else if (metaSchemaValue.contains("draft/2019-09")) {
            return createSchemaRegistry(SpecificationVersion.DRAFT_2019_09, allowRemoteRefs());
        }
        return createSchemaRegistry(DEFAULT_JSON_SCHEMA_VERSION, allowRemoteRefs());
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

    private static SchemaRegistry createSchemaRegistry(SpecificationVersion version, boolean allowRemoteRefs) {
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

    private static boolean isRemoteRef(AbsoluteIri absoluteIri) {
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
        return validate(json, addOpenAPISpecificationMessage, true, false, true);
    }

    /**
     * As {@link #isValid(String, boolean)}, but a validation that fails without deciding, such as a
     * {@code $ref} that cannot be resolved, throws rather than reporting the document invalid. A
     * document that is not JSON is still reported invalid.
     *
     * @return an empty string when {@code json} is valid, otherwise why it is invalid
     */
    public String validate(String json, boolean addOpenAPISpecificationMessage) {
        return validate(json, addOpenAPISpecificationMessage, true, true, true);
    }

    /**
     * As {@link #isValid(String, boolean)} with no OpenAPI message, except that an invalid {@code json} gives
     * {@link #ERRORS_NOT_REPORTED} rather than a report, so it is empty exactly when that report would be.
     */
    public String isValidWithoutReport(String json) {
        return validate(json, false, true, false, false);
    }

    /**
     * As {@link #validate(String, boolean)} with no OpenAPI message, except that an invalid {@code json} gives
     * {@link #ERRORS_NOT_REPORTED} rather than a report; a validation that fails without deciding still throws.
     */
    public String validateWithoutReport(String json) {
        return validate(json, false, true, true, false);
    }

    /**
     * @param allowMetaSchemaRetry when true, a one-shot "Unknown MetaSchema" failure rebuilds the
     *                             validator against the dialect named in the error and retries exactly
     *                             once (with this flag false), so a retry that also fails propagates
     *                             instead of recursing unboundedly.
     * @param throwUndecided       rethrow a failure that is not a JSON parse error, rather than returning it as invalid
     * @param report               false when only whether {@code json} is valid is needed, so no report is built
     */
    private String validate(String json, boolean addOpenAPISpecificationMessage, boolean allowMetaSchemaRetry, boolean throwUndecided, boolean report) {
        String validationResult = "";
        if (isNotBlank(json)) {
            try {
                // parse with MockServer's lenient ObjectMapper (unquoted fields, comments, etc.)
                // then serialize back to strict JSON for the json-schema-validator 3.x parser
                String strictJson = OBJECT_MAPPER.writeValueAsString(OBJECT_MAPPER.readTree(json));
                List<Error> errors = validator.validate(executionContext(validator), strictJson, InputFormat.JSON);
                validationResult = report ? formatProcessingReport(errors, addOpenAPISpecificationMessage) : errors.isEmpty() ? "" : ERRORS_NOT_REPORTED;
            } catch (Throwable throwable) {
                if (allowMetaSchemaRetry && isNotBlank(throwable.getMessage()) && throwable.getMessage().contains("Unknown MetaSchema")) {
                    validator = getSchemaRegistry(throwable.getMessage()).getSchema(this.schema, InputFormat.JSON);
                    return validate(json, addOpenAPISpecificationMessage, false, throwUndecided, report);
                }
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setMessageFormat("exception validating JSON")
                        .setThrowable(throwable)
                );
                // the only checked exception is Jackson's, for a document that is not JSON
                if (throwUndecided && throwable instanceof RuntimeException) {
                    throw (RuntimeException) throwable;
                }
                if (throwUndecided && throwable instanceof java.lang.Error) {
                    throw (java.lang.Error) throwable;
                }
                return throwable.getClass().getSimpleName() + " - " + throwable.getMessage();
            }
        }
        return validationResult;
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

    // json-schema-validator 1.5.x reworded several validation messages; translate them back
    // to the 1.0.x wording so consumer-visible error text and the downstream message massaging
    // below stay unchanged. Pure rewording — no information gained or lost.
    private static String normalizeValidationMessageFormat(String text) {
        text = text.replaceFirst(
            "(\\$[^:]*): property '([^']+)' is not defined in the schema and the schema does not allow additional properties",
            "$1.$2: is not defined in the schema and the schema does not allow additional properties"
        );
        text = text.replaceFirst(
            "(\\$[^:]*): required property '([^']+)' not found",
            "$1.$2: is missing but it is required"
        );
        text = text.replace("must be valid to one and only one schema", "should be valid to one and only one schema");
        return text;
    }

    private String formatProcessingReport(List<Error> validationMessages, boolean addOpenAPISpecificationMessage) {
        if (validationMessages.isEmpty()) {
            return "";
        } else {
            Set<String> extraMessages = new HashSet<>();
            // stop formatting once the text kept reaches the limit; errors past it, and errors not kept, are counted
            long maxCharacters = ConfigurationProperties.maxJsonSchemaErrorCharacters();
            long characters = 0;
            int formatted = 0;
            Set<String> formattedMessages = new HashSet<>();
            for (Error validationMessage : validationMessages) {
                if (characters >= maxCharacters) {
                    break;
                }
                if (validationMessage == CappedErrorsExecutionContext.NOT_KEPT) {
                    continue;
                }
                formatted++;
                String formattedMessage = formatValidationMessage(validationMessage, extraMessages);
                if (formattedMessage != null && formattedMessages.add(formattedMessage)) {
                    characters += formattedMessage.length();
                }
            }
            int omitted = validationMessages.size() - formatted;
            formattedMessages.addAll(extraMessages);
            List<String> validationMessageTexts = formattedMessages
                .stream()
                .filter(formattedMessage -> !formattedMessage.endsWith("object expected") || !formattedMessages.contains(formattedMessage.replace("object expected", "string expected")))
                .sorted().collect(Collectors.toCollection(ArrayList::new));
            int errorCount = validationMessageTexts.size() + omitted;
            if (omitted > 0) {
                validationMessageTexts.add(omitted + (validationMessageTexts.isEmpty() ? " error" : " more error") + (omitted > 1 ? "s" : "") + " not shown, " + raiseLimitToShowMore(maxCharacters));
            }
            return errorCount + " error" + (errorCount > 1 ? "s" : "") + ":" + NEW_LINE
                + " - " + Joiner.on(NEW_LINE + " - ").join(validationMessageTexts) +
                (addOpenAPISpecificationMessage ? NEW_LINE + NEW_LINE + OPEN_API_SPECIFICATION_URL : "");
        }
    }

    /**
     * How to see the errors a report left out, for a report limited to {@code maxCharacters}.
     */
    public static String raiseLimitToShowMore(long maxCharacters) {
        return "raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above " + maxCharacters + " to show more";
    }

    private String formatValidationMessage(Error validationMessage, Set<String> extraMessages) {
        String validationMessageText = normalizeValidationMessageFormat(String.valueOf(validationMessage));
        if (((validationMessageText.startsWith("$.httpRequest") && validationMessageText.contains(".body: ")) || validationMessageText.contains("$.body: "))
        && !validationMessageText.contains("is not defined in the schema and the schema does not allow additional properties")) {
            return StringUtils.substringBefore(validationMessageText, ":") + ": should match one of its valid types: " + FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/body.json")
                .replaceAll("#/definitions/draft-07", "http://json-schema.org/draft-07/schema")
                .replaceAll(NEW_LINE, NEW_LINE + "   ");
        }
        if (validationMessageText.startsWith("$.specKey: ") && "pattern".equals(validationMessage.getKeyword())) {
            return "$.specKey: invalid specKey, " + OpenApiSyncPlanner.CALLER_SPEC_KEY_RULE;
        }
        if (validationMessageText.contains(".specUrlOrPayload: is missing but it is required")) {
            return StringUtils.substringBefore(validationMessageText, ":") + ": is missing, but is required, if specifying OpenAPI request matcher";
        }
        if (validationMessageText.startsWith("$.httpResponse.body: ")) {
            return "$.httpResponse.body: should match one of its valid types: " + FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/bodyWithContentType.json")
                .replaceAll(NEW_LINE, NEW_LINE + "   ");
        }
        if (validationMessageText.contains(".httpRequest") || RequestDefinition.class.equals(type)) {
            if (validationMessageText.contains(".secure: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".keepAlive: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".method: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".path: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".pathParameters: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".queryStringParameters: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".body: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".headers: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".cookies: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".socketAddress: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".localAddress: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".remoteAddress: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".specUrlOrPayload: is not defined in the schema and the schema does not allow additional properties") ||
                validationMessageText.contains(".operationId: is not defined in the schema and the schema does not allow additional properties")) {
                return null;
            }
        }
        if (validationMessageText.endsWith("cookies: object found, array expected")) {
            return StringUtils.substringBefore(validationMessageText, ":") + ": invalid cookie format, the following are valid examples: " + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleRegexCookie\": \"^some +regex$\", " + NEW_LINE +
                "         \"exampleNottedRegexCookie\": \"!notThisValue\", " + NEW_LINE +
                "         \"exampleSimpleStringCookie\": \"simpleStringMatch\"" + NEW_LINE +
                "     }" + NEW_LINE +
                "  " + NEW_LINE +
                "  or:" + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleNumberSchemaCookie\": {" + NEW_LINE +
                "             \"type\": \"number\"" + NEW_LINE +
                "         }, " + NEW_LINE +
                "         \"examplePatternSchemaCookie\": {" + NEW_LINE +
                "             \"type\": \"string\", " + NEW_LINE +
                "             \"pattern\": \"^some regex$\"" + NEW_LINE +
                "         }, " + NEW_LINE +
                "         \"exampleFormatSchemaCookie\": {" + NEW_LINE +
                "             \"type\": \"string\", " + NEW_LINE +
                "             \"format\": \"ipv4\"" + NEW_LINE +
                "         }" + NEW_LINE +
                "     }";
        }
        if (validationMessageText.endsWith("headers: object found, array expected")) {
            return StringUtils.substringBefore(validationMessageText, ":") + ": invalid header format, the following are valid examples: " + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleRegexHeader\": [" + NEW_LINE +
                "             \"^some +regex$\"" + NEW_LINE +
                "         ], " + NEW_LINE +
                "         \"exampleNottedAndSimpleStringHeader\": [" + NEW_LINE +
                "             \"!notThisValue\", " + NEW_LINE +
                "             \"simpleStringMatch\"" + NEW_LINE +
                "         ]" + NEW_LINE +
                "     }" + NEW_LINE +
                "  " + NEW_LINE +
                "  or:" + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleSchemaHeader\": [" + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"number\"" + NEW_LINE +
                "             }" + NEW_LINE +
                "         ], " + NEW_LINE +
                "         \"exampleMultiSchemaHeader\": [" + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"string\", " + NEW_LINE +
                "                 \"pattern\": \"^some +regex$\"" + NEW_LINE +
                "             }, " + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"string\", " + NEW_LINE +
                "                 \"format\": \"ipv4\"" + NEW_LINE +
                "             }" + NEW_LINE +
                "         ]" + NEW_LINE +
                "     }";
        }
        if (validationMessageText.endsWith("pathParameters: object found, array expected") || validationMessageText.endsWith("queryStringParameters: object found, array expected")) {
            return StringUtils.substringBefore(validationMessageText, ":") + ": invalid parameter format, the following are valid examples: " + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleRegexParameter\": [" + NEW_LINE +
                "             \"^some +regex$\"" + NEW_LINE +
                "         ], " + NEW_LINE +
                "         \"exampleNottedAndSimpleStringParameter\": [" + NEW_LINE +
                "             \"!notThisValue\", " + NEW_LINE +
                "             \"simpleStringMatch\"" + NEW_LINE +
                "         ]" + NEW_LINE +
                "     }" + NEW_LINE +
                "  " + NEW_LINE +
                "  or:" + NEW_LINE +
                "  " + NEW_LINE +
                "     {" + NEW_LINE +
                "         \"exampleSchemaParameter\": [" + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"number\"" + NEW_LINE +
                "             }" + NEW_LINE +
                "         ], " + NEW_LINE +
                "         \"exampleMultiSchemaParameter\": [" + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"string\", " + NEW_LINE +
                "                 \"pattern\": \"^some +regex$\"" + NEW_LINE +
                "             }, " + NEW_LINE +
                "             {" + NEW_LINE +
                "                 \"type\": \"string\", " + NEW_LINE +
                "                 \"format\": \"ipv4\"" + NEW_LINE +
                "             }" + NEW_LINE +
                "         ]" + NEW_LINE +
                "     }";
        }
        if (validationMessageText.startsWith("$.http") && validationMessageText.endsWith(": is missing but it is required")) {
            extraMessages.add("oneOf of the following must be specified [" +
                "httpError, " +
                "httpForward, " +
                "httpForwardClassCallback, " +
                "httpForwardObjectCallback, " +
                "httpForwardTemplate, " +
                "httpForwardValidateAction, " +
                "httpForwardWithFallback, " +
                "httpOverrideForwardedRequest, " +
                "httpResponse, " +
                "httpResponseClassCallback, " +
                "httpResponseObjectCallback, " +
                "httpResponseTemplate" +
                "]");
            return StringUtils.substringBefore(validationMessageText, ":") + ": is missing, but is required, if specifying action of type " + StringUtils.substringBefore(StringUtils.substringAfter(validationMessageText, "$.http"), ":");
        }
        if (validationMessageText.startsWith("$.grpc") && validationMessageText.endsWith(": is missing but it is required")) {
            String fieldName = StringUtils.substringBefore(StringUtils.substringAfter(validationMessageText, "$."), ":");
            String actionType = fieldName.substring(0, 1).toUpperCase() + fieldName.substring(1);
            return StringUtils.substringBefore(validationMessageText, ":") + ": is missing, but is required, if specifying action of type " + actionType;
        }
        return validationMessageText;
    }

}
