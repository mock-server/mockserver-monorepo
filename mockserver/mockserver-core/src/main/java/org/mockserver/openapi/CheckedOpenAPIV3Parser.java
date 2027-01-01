package org.mockserver.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.parser.OpenAPIResolver;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.AuthorizationValue;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.swagger.v3.parser.reference.DereferencerContext;
import io.swagger.v3.parser.reference.DereferencersFactory;
import io.swagger.v3.parser.reference.OpenAPIDereferencer;
import io.swagger.v3.parser.util.DeserializationUtils;
import io.swagger.v3.parser.util.InlineModelResolver;
import io.swagger.v3.parser.util.ResolverFully;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.apache.commons.lang3.StringUtils.isBlank;

/**
 * swagger-parser's reader for OpenAPI 3 documents, checking each spec document it is given or reads by URL, each
 * document an OpenAPI 3.0 spec references, and the work of combining its schemas, before swagger-parser builds them.
 *
 * <p>swagger-parser offers no hook between reading a referenced document and building it, so the document is parsed
 * without resolving and then resolved here, as swagger-parser's own (private) {@code resolve} does, with the
 * resolver's store of referenced documents replaced by one that checks each document as it is stored.</p>
 */
final class CheckedOpenAPIV3Parser extends OpenAPIV3Parser {
    private static final Logger SWAGGER_PARSER_LOGGER = LoggerFactory.getLogger(OpenAPIV3Parser.class);
    // read by swagger-parser's ResolverCache.loadRef before it reads a referenced document, and stored before it is built
    private static final String REFERENCED_DOCUMENTS_FIELD = "canonicalExternalFileCache";
    // where ResolverCache.loadRef stores what it builds from a referenced document, once per distinct reference
    private static final String BUILT_REFERENCES_FIELD = "canonicalResolutionCache";

    private final OpenAPIExpansionLimits limits;
    private RuntimeException refused;
    private long documentCharacters;
    private Set<OpenAPIParser.PlainObjectBodyLocation> plainObjectBodyLocations;
    private long expandedCharacters;
    private long expandedCollections;
    // each document's characters counted, by length and hash: the Swagger 2 reader reads the spec the OpenAPI 3
    // one could not, and a referenced document may be read under many addresses
    private final Set<Long> countedDocuments = new HashSet<>();

    CheckedOpenAPIV3Parser(OpenAPIExpansionLimits limits) {
        this.limits = limits;
    }

    @Override
    public SwaggerParseResult readContents(String content, List<AuthorizationValue> auth, ParseOptions options, String location) {
        checkDocument(content);
        if (options == null || !(options.isResolve() || options.isResolveFully() || options.isFlatten())) {
            return super.readContents(content, auth, options, location);
        }
        boolean resolve = options.isResolve();
        boolean resolveFully = options.isResolveFully();
        boolean flatten = options.isFlatten();
        SwaggerParseResult result;
        try {
            options.setResolve(false);
            options.setResolveFully(false);
            options.setFlatten(false);
            result = super.readContents(content, auth, options, location);
        } finally {
            options.setResolve(resolve);
            options.setResolveFully(resolveFully);
            options.setFlatten(flatten);
        }
        if (result.getOpenAPI() != null) {
            resolve(result, auth, options, location);
        }
        return result;
    }

    private void resolve(SwaggerParseResult result, List<AuthorizationValue> auth, ParseOptions options, String location) {
        String resolvedLocation = location != null ? location.replace('\\', '/') : null;
        try {
            if (options.isResolve() || options.isResolveFully()) {
                OpenAPI openAPI = result.getOpenAPI();
                if (openAPI.getOpenapi() != null && openAPI.getOpenapi().startsWith("3.1")) {
                    if (isBlank(System.getenv("disableOas31Resolve"))) {
                        recordPlainObjectBodies(openAPI);
                        OpenAPI31ResolutionBudget.countDocumentsWith(this);
                        DereferencerContext context = new DereferencerContext(result, auth, resolvedLocation, options, null, null, true);
                        List<OpenAPIDereferencer> dereferencers = DereferencersFactory.getInstance().getDereferencers();
                        if (dereferencers.iterator().hasNext()) {
                            dereferencers.iterator().next().dereference(context, dereferencers.iterator());
                        }
                        resolveFully(result, options);
                    } else {
                        String disabled = "Resolution of OAS 3.1 spec disabled by 'disableOas31Resolve' env variable";
                        SWAGGER_PARSER_LOGGER.warn(disabled);
                        result.getMessages().add(disabled);
                    }
                } else {
                    recordPlainObjectBodies(openAPI);
                    OpenAPIResolver resolver = new OpenAPIResolver(openAPI, auth != null ? auth : new ArrayList<>(), resolvedLocation, null, options);
                    checkReferencedDocuments(resolver.getCache(), REFERENCED_DOCUMENTS_FIELD, BUILT_REFERENCES_FIELD);
                    resolver.resolve(result);
                    resolveFully(result, options, new OpenAPIParser.EnumKeepingResolver(options));
                }
            }
            if (options.isFlatten()) {
                InlineModelResolver inlineModelResolver = new InlineModelResolver(options.isFlattenComposedSchemas(), options.isCamelCaseFlattenNaming(), options.isSkipMatches());
                if (result.getOpenAPI() != null) {
                    inlineModelResolver.flatten(result.getOpenAPI());
                }
            }
        } catch (Exception exception) {
            if (exception != refused) {
                SWAGGER_PARSER_LOGGER.warn("Exception while resolving:", exception);
                result.getMessages().add(exception.getMessage());
            }
        }
    }

    void resolveFully(SwaggerParseResult result, ParseOptions options) {
        resolveFully(result, options, new TimedResolver(options));
    }

    private void resolveFully(SwaggerParseResult result, ParseOptions options, ResolverFully resolverFully) {
        if (options.isResolveFully() && refused == null) {
            OpenAPICombinatorCheck.check(result.getOpenAPI(), this);
            try {
                resolverFully.resolveFully(result.getOpenAPI());
            } catch (OpenAPISpecTooLargeException outOfCpuTime) {
                throw refuse(outOfCpuTime);
            }
        }
    }

    /**
     * Refuses the spec, so nothing more is read or built, once the load has used more CPU time than it may.
     */
    private void refuseIfOutOfCpuTime() {
        OpenAPISpecTooLargeException outOfCpuTime = OpenAPI31ResolutionBudget.cpuTimeRefusal();
        if (outOfCpuTime != null) {
            refuse(outOfCpuTime);
        }
    }

    /**
     * swagger-parser's full resolution, which checks the load's CPU time as it resolves each schema, and stops once
     * that is used up. Otherwise it resolves exactly as swagger-parser's does.
     */
    static class TimedResolver extends ResolverFully {
        TimedResolver(ParseOptions options) {
            super(options);
        }

        @Override
        @SuppressWarnings("rawtypes")
        public Schema resolveSchema(Schema schema) {
            OpenAPISpecTooLargeException outOfCpuTime = OpenAPI31ResolutionBudget.cpuTimeRefusal();
            if (outOfCpuTime != null) {
                throw outOfCpuTime;
            }
            return super.resolveSchema(schema);
        }
    }

    /**
     * Replaces the store of referenced documents in one of swagger-parser's resolver caches, and the store of what it
     * builds from them, which it builds again, the whole document included, for each distinct reference into one.
     */
    void checkReferencedDocuments(Object resolverCache, String documentsField, String builtReferencesField) {
        try {
            CheckedDocuments checkedDocuments = new CheckedDocuments(this);
            Field documents = resolverCache.getClass().getDeclaredField(documentsField);
            documents.setAccessible(true);
            documents.set(resolverCache, checkedDocuments);
            Field builtReferences = resolverCache.getClass().getDeclaredField(builtReferencesField);
            builtReferences.setAccessible(true);
            builtReferences.set(resolverCache, new ChargedReferences(checkedDocuments));
        } catch (ReflectiveOperationException | RuntimeException uncheckable) {
            throw uncheckable(uncheckable);
        }
    }

    RuntimeException uncheckable(Exception cause) {
        return refuse(new IllegalStateException("the documents it references cannot be checked against MockServer's OpenAPI size limits with this version of swagger-parser", cause));
    }

    /**
     * Checks a spec document, which the OpenAPI 3 and Swagger 2 readers may each read, so it is counted once.
     */
    void checkDocument(String content) {
        boolean first = content != null && firstContent(content);
        check(content, first, first);
    }

    /**
     * Checks a referenced document. Its characters count once per distinct content, so reading one document under
     * many addresses cannot raise the limit; what its aliases add counts each time it is read, as each one read is built.
     */
    OpenAPIYamlCheck.Expansion checkReferencedDocument(String content) {
        if (content == null) {
            return check(null, false, false);
        }
        boolean first = firstContent(content);
        return check(content, first, true, first);
    }

    /**
     * @return whether no document with this content has been counted in this parse yet, recording it as counted
     */
    boolean firstContent(String content) {
        return countedDocuments.add(((long) content.hashCode() << 32) | content.length());
    }

    private OpenAPIYamlCheck.Expansion check(String content, boolean countCharacters, boolean countExpansion) {
        return check(content, countCharacters, countExpansion, true);
    }

    private OpenAPIYamlCheck.Expansion check(String content, boolean countCharacters, boolean countExpansion, boolean firstRead) {
        if (refused != null) {
            throw refused;
        }
        try {
            OpenAPIYamlCheck.Expansion expansion = OpenAPIYamlCheck.check(content, limits);
            if (countCharacters) {
                countDocument(content.length());
            }
            if (countExpansion) {
                countExpansion(firstRead ? expansion : expansion.reread());
            }
            return expansion;
        } catch (OpenAPISpecTooLargeException tooLarge) {
            // swagger-parser turns an exception into a parse error, so it is kept to be thrown once the parse returns
            throw refuse(tooLarge);
        }
    }

    /**
     * Charges what a further build of a referenced document keeps.
     */
    void countRebuild(long keptCharacters) {
        if (refused != null) {
            throw refused;
        }
        try {
            countExpansion(new OpenAPIYamlCheck.Expansion(keptCharacters, 0, keptCharacters));
        } catch (OpenAPISpecTooLargeException tooLarge) {
            throw refuse(tooLarge);
        }
    }

    /**
     * Adds what a document builds to what every document of the parse builds, which may be no more than one spec
     * of their combined size, so the minimum that small documents may each grow to is allowed once per parse.
     *
     * @throws OpenAPISpecTooLargeException when the documents together build more than that
     */
    void countExpansion(OpenAPIYamlCheck.Expansion expansion) {
        expandedCharacters = OpenAPISchemaExpansion.add(expandedCharacters, expansion.characters());
        expandedCollections = OpenAPISchemaExpansion.add(expandedCollections, expansion.collections());
        long limit = limits.aliasLimit(documentCharacters);
        if (expandedCharacters > limit) {
            throw new OpenAPISpecTooLargeException("its documents' YAML aliases would grow them past an estimated " + limit + " bytes of memory to build together, " + limits.describeAliases(documentCharacters));
        }
        long collectionLimit = DeserializationUtils.getOptions().getMaxYamlReferences();
        if (expandedCollections > collectionLimit) {
            throw new OpenAPISpecTooLargeException("its documents' YAML aliases would expand them to more than " + collectionLimit + " mappings and sequences together, the most swagger-parser reads with its aliases; raise the maxYamlReferences system property to load it");
        }
    }

    RuntimeException refuse(RuntimeException refusal) {
        if (refused == null) {
            refused = refusal;
        }
        return refusal;
    }

    boolean isRefused() {
        return refused != null;
    }

    OpenAPIExpansionLimits limits() {
        return limits;
    }

    /** only the root document's, which is resolved first */
    private void recordPlainObjectBodies(OpenAPI openAPI) {
        if (plainObjectBodyLocations == null) {
            plainObjectBodyLocations = OpenAPIParser.plainObjectBodyLocations(openAPI);
        }
    }

    Set<OpenAPIParser.PlainObjectBodyLocation> plainObjectBodyLocations() {
        return plainObjectBodyLocations != null ? plainObjectBodyLocations : Set.of();
    }

    /**
     * @return the characters of the documents read, as read: the base of every limit that grows with a spec's size,
     * so a YAML alias, which expands where it is used, raises none of them
     */
    long documentCharacters() {
        return documentCharacters;
    }

    void countDocument(long characters) {
        documentCharacters = OpenAPISchemaExpansion.add(documentCharacters, characters);
    }

    void throwIfRefused() {
        if (refused != null) {
            throw refused;
        }
    }

    /**
     * swagger-parser's store of the documents a spec references, by location, checking each one as it is stored.
     * Once a document is refused every lookup finds an empty document, so nothing more is read or built.
     */
    static final class CheckedDocuments extends HashMap<String, String> {
        private static final long serialVersionUID = 1L;
        private final transient CheckedOpenAPIV3Parser parser;
        // each document's alias growth, by location, and the locations whose first build its read has paid for
        private final transient Map<String, Long> aliasGrowth = new HashMap<>();
        private final transient Set<String> unbuilt = new HashSet<>();

        CheckedDocuments(CheckedOpenAPIV3Parser parser) {
            this.parser = parser;
        }

        @Override
        public String get(Object location) {
            parser.refuseIfOutOfCpuTime();
            return parser.isRefused() ? "{}" : super.get(location);
        }

        @Override
        public String put(String location, String content) {
            record(location, parser.checkReferencedDocument(content));
            return super.put(location, content);
        }

        @Override
        public String putIfAbsent(String location, String content) {
            if (!containsKey(location)) {
                record(location, parser.checkReferencedDocument(content));
            }
            return super.putIfAbsent(location, content);
        }

        private void record(String location, OpenAPIYamlCheck.Expansion expansion) {
            aliasGrowth.put(location, expansion.aliasGrowth());
            unbuilt.add(location);
        }

        /**
         * Charges a build after a document's first, which its read has paid for, as what the build keeps, up to what
         * the document's aliases add: the document built again to find the part is not kept.
         */
        void built(String reference, Object kept) {
            // loadRef keys both stores by the reference's document part, as it splits it, normalised when it can be
            String location = reference.split("#/")[0];
            if (!aliasGrowth.containsKey(location)) {
                location = normalised(location);
            }
            if (!unbuilt.remove(location)) {
                long growth = aliasGrowth.getOrDefault(location, 0L);
                if (growth > 0) {
                    parser.countRebuild(Math.min(growth, keptCharacters(kept, growth)));
                }
            }
        }

        private static long keptCharacters(Object kept, long cap) {
            if (kept == null) {
                return 0;
            }
            try {
                return OpenAPI31ResolutionBudget.weightedCharacters(kept, cap);
            } catch (RuntimeException unmeasurable) {
                return cap;
            }
        }

        /**
         * As swagger-parser's {@code ResolverCache.canonicalize}.
         */
        private static String normalised(String location) {
            try {
                return new URI(location).normalize().toString();
            } catch (URISyntaxException unnormalisable) {
                return location;
            }
        }
    }

    /**
     * swagger-parser's store of what it builds from each distinct reference into a referenced document; each build
     * reads the whole document again, copying what its aliases name again, and keeps the part named.
     * {@code putIfAbsent}, which it uses for a reference into the spec document itself, builds nothing more.
     */
    static final class ChargedReferences extends HashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        private final transient CheckedDocuments documents;

        ChargedReferences(CheckedDocuments documents) {
            this.documents = documents;
        }

        @Override
        public Object put(String reference, Object built) {
            documents.parser.refuseIfOutOfCpuTime();
            if (reference != null) {
                documents.built(reference, built);
            }
            return super.put(reference, built);
        }
    }
}
