package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.hash.Hashing;
import com.networknt.schema.AbsoluteIri;
import com.networknt.schema.Error;
import com.networknt.schema.ExecutionConfig;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.Specification;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.NodePath;
import com.networknt.schema.regex.RegularExpressions;
import org.mockserver.cache.LRUCache;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.ObjectMapperFactory;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;

/**
 * Checks a JSON Schema that a user wrote as a request matcher before the expectation holding it is saved.
 * <p>
 * A problem is a schema that cannot work: it does not compile (such as a {@code pattern} that is not a regular
 * expression; see {@link Result#getCompileProblems()}), it can never match (an unknown {@code type} on a part every
 * request must pass), or matching with it is always undecided (a {@code $ref} that resolves nowhere, or one that loops
 * back without moving into the request, on a part every request reaches). Everything else that is wrong is a warning,
 * and the schema matches exactly as before: another meta-schema violation, which the matcher ignores or reads its own
 * way, an unknown keyword, an unsupported {@code $schema}, or a problem on a part only some requests reach, such as an
 * optional property or a definition. Whether the schema itself must pass for its expectation to match is for the caller.
 * <p>
 * Nothing is fetched: a remote {@code $ref} is reported only when remote references are not allowed, and a
 * {@code classpath:} or {@code resource:} one is not checked. A quoted IRI loses its user info and query. The work is
 * bounded by the schema nodes visited and the meta-schema errors kept, and results are cached by the schema's hash.
 */
public final class JsonSchemaDefinitionChecker {

    static final int MAX_SCHEMA_NODES = 100_000;
    static final int MAX_REPORTED = 20;
    private static final int MAX_QUOTED_CHARACTERS = 80;
    // a location names at most this many of its innermost fields and items
    private static final int MAX_RENDERED_SEGMENTS = 32;
    // a $ref with more parts than this that overflows the stack is named as the cause
    private static final int MAX_POINTER_SEGMENTS = 1_000;
    private static final Set<String> IDENTIFIER_KEYWORDS = Set.of("$ref", "$dynamicRef", "$recursiveRef", "$id", "id");
    private static final String DEEPER_THAN_THE_SCHEMA = "its JSON pointer has more parts than the schema has levels (<depth>), and so cannot resolve to anything";
    private static final int MAX_META_SCHEMA_ERRORS = 1_000;
    private static final String TOO_DEEP = "the schema is nested too deeply to be checked or matched with";
    private static final String NOT_FETCHED = ", which MockServer does not fetch; put the schema it names in this schema, under definitions, or set mockserver.jsonSchemaAllowRemoteRefs=true to let MockServer fetch it";
    private static final String SOMETIMES = ", so matching is undecided for a request that reaches it";
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final LRUCache<String, Result> RESULTS = new LRUCache<>(new MockServerLogger(), 250, TimeUnit.MINUTES.toMillis(30));
    private static final List<String> SIMPLE_TYPES = List.of("array", "boolean", "integer", "null", "number", "object", "string");
    // annotations, OpenAPI keywords and keywords of other drafts that change nothing when present
    private static final Set<String> IGNORED_KEYWORDS = Set.of(
        "$schema", "$id", "id", "$comment", "$anchor", "$dynamicAnchor", "$recursiveAnchor", "$vocabulary", "title",
        "description", "default", "examples", "definitions", "$defs", "readOnly", "writeOnly", "deprecated",
        "contentMediaType", "contentEncoding", "contentSchema", "format",
        "nullable", "example", "discriminator", "xml", "externalDocs"
    );
    private static final Set<String> SCHEMA_KEYWORDS = Set.of(
        "additionalProperties", "additionalItems", "items", "contains", "propertyNames", "not", "if", "then", "else",
        "unevaluatedProperties", "unevaluatedItems", "contentSchema"
    );
    private static final Set<String> SCHEMA_MAP_KEYWORDS = Set.of(
        "properties", "patternProperties", "definitions", "$defs", "dependencies", "dependentSchemas"
    );
    private static final Set<String> SCHEMA_ARRAY_KEYWORDS = Set.of("allOf", "anyOf", "oneOf", "prefixItems", "items");

    private JsonSchemaDefinitionChecker() {
    }

    /**
     * The problems and warnings of one schema, each as {@code <location>: <description>}, where the location is a
     * JSONPath into the schema, such as {@code $.properties.id.type}.
     */
    public static final class Result {
        private final List<String> problems;
        private final List<String> compileProblems;
        private final List<String> warnings;
        private final int omittedProblems;
        private final int omittedCompileProblems;
        private final int omittedWarnings;

        Result(List<String> problems, List<String> compileProblems, List<String> warnings, int omittedProblems, int omittedCompileProblems, int omittedWarnings) {
            this.problems = Collections.unmodifiableList(problems);
            this.compileProblems = Collections.unmodifiableList(compileProblems);
            this.warnings = Collections.unmodifiableList(warnings);
            this.omittedProblems = omittedProblems;
            this.omittedCompileProblems = omittedCompileProblems;
            this.omittedWarnings = omittedWarnings;
        }

        /**
         * Every reason the schema cannot work: it does not compile, never matches, or is undecided for every request.
         */
        public List<String> getProblems() {
            return problems;
        }

        /**
         * The problems that hold wherever the schema is used: it does not compile, so the matcher cannot be built. The
         * other problems only stop an expectation matching when every request must pass the schema.
         */
        public List<String> getCompileProblems() {
            return compileProblems;
        }

        public List<String> getWarnings() {
            return warnings;
        }

        /**
         * How many problems there were beyond the {@code MAX_REPORTED} listed; likewise for the two getters below.
         */
        public int getOmittedProblems() {
            return omittedProblems;
        }

        public int getOmittedCompileProblems() {
            return omittedCompileProblems;
        }

        public int getOmittedWarnings() {
            return omittedWarnings;
        }
    }

    /**
     * @param schema        the schema as JSON text
     * @param ignoreRootNot true for a schema matcher of a header, cookie or parameter, which uses a {@code not} at the
     *                      root to negate the match rather than as a schema keyword
     */
    public static Result check(String schema, boolean ignoreRootNot) {
        boolean remoteRefsAllowed = JsonSchemaValidator.isRemoteRefsAllowed();
        String key = (remoteRefsAllowed ? "remote:" : "local:") + (ignoreRootNot ? "not:" : "") + Hashing.sha256().hashString(schema, StandardCharsets.UTF_8);
        return RESULTS.getOrCompute(key, k -> new Check(remoteRefsAllowed).run(schema, ignoreRootNot));
    }

    /*
     * Where a part of the schema is: a field or item of its container, linked to the container's own path, so the walk
     * keeps one small object per part and renders text only for a location a problem or warning names. Two paths are
     * equal when they name the same field or item of the same container.
     */
    static final class Path {
        static final Path ROOT = new Path(null, null, null, -1);
        private final Path parent;
        private final JsonNode container;
        private final String name;
        private final int index;

        private Path(Path parent, JsonNode container, String name, int index) {
            this.parent = parent;
            this.container = container;
            this.name = name;
            this.index = index;
        }

        Path field(JsonNode fieldContainer, String fieldName) {
            return new Path(this, fieldContainer, fieldName, -1);
        }

        Path item(JsonNode array, int itemIndex) {
            return new Path(this, array, null, itemIndex);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Path)) {
                return false;
            }
            Path path = (Path) other;
            return container == path.container && index == path.index && Objects.equals(name, path.name)
                && (container != null || parent == path.parent || (parent != null && parent.equals(path.parent)));
        }

        @Override
        public int hashCode() {
            return 31 * (31 * System.identityHashCode(container) + Objects.hashCode(name)) + index;
        }

        // the last MAX_RENDERED_SEGMENTS segments, after "$..." when there are more
        @Override
        public String toString() {
            Deque<Path> segments = new ArrayDeque<>();
            Path path = this;
            while (path.parent != null && segments.size() < MAX_RENDERED_SEGMENTS) {
                segments.push(path);
                path = path.parent;
            }
            StringBuilder location = new StringBuilder(path.parent != null ? "$..." : "$");
            for (Path segment : segments) {
                if (segment.name != null) {
                    appendName(location, segment.name);
                } else {
                    location.append('[').append(segment.index).append(']');
                }
            }
            return location.toString();
        }
    }

    // a schema object found by the walk, with what it resolves a $ref against
    private static final class Node {
        final Path location;
        final JsonNode base;
        final URI baseUri;

        Node(Path location, JsonNode base, URI baseUri) {
            this.location = location;
            this.base = base;
            this.baseUri = baseUri;
        }
    }

    private enum RefOutcome { RESOLVED, MISSING, NOT_CHECKED }

    private static final class Ref {
        final Path location;
        final String value;
        RefOutcome outcome = RefOutcome.NOT_CHECKED;
        JsonNode target;
        String reason;

        Ref(Path location, String value) {
            this.location = location;
            this.value = value;
        }
    }

    private static final class Check {
        private final boolean remoteRefsAllowed;
        private final List<String> problems = new ArrayList<>();
        private final List<String> compileProblems = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        private final Set<Path> reportedLocations = new HashSet<>();
        private final Map<JsonNode, Node> nodes = new IdentityHashMap<>();
        private final Map<JsonNode, Ref> refsByNode = new IdentityHashMap<>();
        private final Map<JsonNode, Path> badTypes = new IdentityHashMap<>();
        private final Map<String, JsonNode> resourcesById = new HashMap<>();
        private final List<Path> badPatternLocations = new ArrayList<>();
        private final List<String> badPatterns = new ArrayList<>();
        private int omittedBadPatterns;
        // the $ref with the most pointer parts, which a compile that overflows the stack is likely following
        private Ref longestRef;
        private int longestRefSegments;
        private boolean classpathRefs;
        // how deeply the schema's objects and arrays nest: a JSON pointer with more parts names nothing in it
        private int documentDepth;
        // a shorter pointer is resolved, and compiled, as written, so its problem can quote it
        private int pointerLimit;
        // a $dynamicRef whose JSON pointer has more parts than the schema is deep
        private final Map<JsonNode, Path> pointersDeeperThanTheSchema = new IdentityHashMap<>();
        private SpecificationVersion version;
        private SpecificationVersion registryVersion;
        private int omittedProblems;
        private int omittedCompileProblems;
        private int omittedWarnings;

        private Check(boolean remoteRefsAllowed) {
            this.remoteRefsAllowed = remoteRefsAllowed;
        }

        Result run(String schema, boolean ignoreRootNot) {
            JsonNode root;
            try {
                root = OBJECT_MAPPER.readTree(schema);
            } catch (Exception notJson) {
                problem(Path.ROOT, "is not valid JSON");
                return result();
            }
            if (!(root instanceof ObjectNode)) {
                // true and false are schemas too; anything else is refused only when the matcher cannot compile it
                registryVersion = JsonSchemaValidator.registryVersion("");
                if (!root.isBoolean()) {
                    compile(root.toString());
                }
                return result();
            }
            if (ignoreRootNot) {
                root = root.deepCopy();
                ((ObjectNode) root).remove("not");
            }
            version = specificationVersion(root);
            registryVersion = JsonSchemaValidator.registryVersion(textOf(root.get("$schema")));
            if (isUnloadableDialect(root.get("$schema"), remoteRefsAllowed)) {
                // as JsonSchemaValidator compiles it
                root = root.deepCopy();
                ((ObjectNode) root).remove("$schema");
            }
            String strictJson = root.toString();
            documentDepth = depth(strictJson);
            pointerLimit = Math.max(documentDepth, MAX_POINTER_SEGMENTS);
            walk(root);
            resolveRefs();
            if (isFetchedDialect(root.get("$schema"))) {
                // compiling it would fetch the meta-schema, which matching does but this check never does
                warning(Path.ROOT.field(root, "$schema"), quoteIri(root.get("$schema").textValue()) + " is fetched when a request is matched, so the schema is not checked when the expectation is saved");
                return result();
            }
            if (holdsPointerDeeperThan(root, pointerLimit)) {
                // the library builds an object per part of such a pointer when it compiles, which a long one exhausts the heap with
                warning(Path.ROOT, "a reference holds a JSON pointer with more parts than the schema is deep, which names nothing, so the schema is not compiled when the expectation is saved");
                for (int i = 0; i < badPatterns.size(); i++) {
                    warning(badPatternLocations.get(i), badPatterns.get(i));
                }
                omittedWarnings += omittedBadPatterns;
            } else if (!compile(strictJson)) {
                return result();
            }
            classify(root);
            metaValidate(root, strictJson);
            return result();
        }

        private boolean isFetchedDialect(JsonNode schemaKeyword) {
            return remoteRefsAllowed && schemaKeyword != null && schemaKeyword.isTextual() && !schemaKeyword.textValue().isBlank()
                && SpecificationVersion.fromDialectId(normalisedDialectId(schemaKeyword.textValue())).isEmpty()
                && !schemaKeyword.textValue().toLowerCase(Locale.ROOT).contains("://json-schema.org/");
        }

        private Result result() {
            return new Result(problems, compileProblems, warnings, omittedProblems, omittedCompileProblems, omittedWarnings);
        }

        // the schema does not compile, so the matcher cannot be built wherever the schema is used
        private void problem(Path location, String description) {
            unworkable(location, description);
            if (compileProblems.size() < MAX_REPORTED) {
                compileProblems.add(escapeControlCharactersForLog(location + ": " + description));
            } else {
                omittedCompileProblems++;
            }
        }

        // the schema compiles but never matches, or is undecided, for every request that must pass it
        private void unworkable(Path location, String description) {
            reportedLocations.add(location);
            if (problems.size() < MAX_REPORTED) {
                problems.add(escapeControlCharactersForLog(location + ": " + description));
            } else {
                omittedProblems++;
            }
        }

        private void warning(Path location, String description) {
            reportedLocations.add(location);
            if (warnings.size() < MAX_REPORTED) {
                warnings.add(escapeControlCharactersForLog(location + ": " + description));
            } else {
                omittedWarnings++;
            }
        }

        // the draft the schema is matched as: the one its $schema names, or that of the registry it is compiled with
        private SpecificationVersion specificationVersion(JsonNode root) {
            JsonNode schemaKeyword = root.get("$schema");
            if (schemaKeyword == null || !schemaKeyword.isTextual() || schemaKeyword.textValue().isBlank()) {
                // a $schema that is not a string is reported by the meta-schema
                return JsonSchemaValidator.registryVersion("");
            }
            Optional<SpecificationVersion> named = SpecificationVersion.fromDialectId(normalisedDialectId(schemaKeyword.textValue()));
            if (named.isPresent()) {
                return named.get();
            }
            SpecificationVersion compiledAs = JsonSchemaValidator.registryVersion(schemaKeyword.textValue());
            if (isUnloadableDialect(schemaKeyword, remoteRefsAllowed)) {
                warning(Path.ROOT.field(root, "$schema"), quoteIri(schemaKeyword.textValue())
                    + " is not a JSON Schema draft MockServer supports (draft-04, draft-06, draft-07, 2019-09 or 2020-12), so the schema is matched as " + name(compiledAs));
            }
            return compiledAs;
        }

        private void walk(JsonNode root) {
            Set<String> keywords = new HashSet<>(Specification.getDialect(version).getKeywords().keySet());
            keywords.addAll(IGNORED_KEYWORDS);
            Deque<Object[]> pending = new ArrayDeque<>();
            pending.push(new Object[]{root, Path.ROOT, root, null});
            int visited = 0;
            while (!pending.isEmpty() && visited++ < MAX_SCHEMA_NODES) {
                Object[] next = pending.pop();
                JsonNode node = (JsonNode) next[0];
                Path location = (Path) next[1];
                Node info = withBase(node, location, (JsonNode) next[2], (URI) next[3]);
                nodes.put(node, info);
                Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String name = field.getKey();
                    JsonNode value = field.getValue();
                    Path fieldLocation = location.field(node, name);
                    if (!keywords.contains(name) && !name.startsWith("x-")) {
                        String suggestion = closest(name, keywords);
                        warning(fieldLocation, "unknown keyword " + quote(name) + ", which is ignored" + (suggestion != null ? " (did you mean " + quote(suggestion) + "?)" : ""));
                        continue;
                    }
                    if ("pattern".equals(name) && value.isTextual()) {
                        checkPattern(fieldLocation, value.textValue());
                    } else if ("$ref".equals(name) && value.isTextual()) {
                        Ref ref = new Ref(fieldLocation, value.textValue());
                        refsByNode.put(node, ref);
                        int segments = segments(ref.value);
                        if (segments > longestRefSegments) {
                            longestRef = ref;
                            longestRefSegments = segments;
                        }
                    } else if ("$dynamicRef".equals(name) && value.isTextual() && pointerDeeperThan(value.textValue(), pointerLimit)) {
                        pointersDeeperThanTheSchema.put(node, fieldLocation);
                    } else if ("$recursiveRef".equals(name) && value.isTextual() && pointerDeeperThan(value.textValue(), pointerLimit)) {
                        // the library compiles only "#", and this one is not compiled at all
                        problem(fieldLocation, "is a JSON pointer, but a $recursiveRef must be \"#\", so the schema does not compile");
                    } else if ("type".equals(name) && neverMatchingType(value)) {
                        badTypes.put(node, fieldLocation);
                    }
                    if (SCHEMA_KEYWORDS.contains(name) && value.isObject()) {
                        pending.push(new Object[]{value, fieldLocation, info.base, info.baseUri});
                    } else if (SCHEMA_ARRAY_KEYWORDS.contains(name) && value.isArray()) {
                        for (int i = 0; i < value.size(); i++) {
                            if (value.get(i).isObject()) {
                                pending.push(new Object[]{value.get(i), fieldLocation.item(value, i), info.base, info.baseUri});
                            }
                        }
                    } else if (SCHEMA_MAP_KEYWORDS.contains(name) && value.isObject()) {
                        Iterator<Map.Entry<String, JsonNode>> entries = value.fields();
                        while (entries.hasNext()) {
                            Map.Entry<String, JsonNode> entry = entries.next();
                            Path entryLocation = fieldLocation.field(value, entry.getKey());
                            if ("patternProperties".equals(name)) {
                                checkPattern(entryLocation, entry.getKey());
                            }
                            if (entry.getValue().isObject()) {
                                pending.push(new Object[]{entry.getValue(), entryLocation, info.base, info.baseUri});
                            }
                        }
                    }
                }
            }
        }

        // an unknown type, or a list of them, which no value has
        private boolean neverMatchingType(JsonNode type) {
            if (type.isTextual()) {
                return !SIMPLE_TYPES.contains(type.textValue());
            }
            if (type.isArray() && type.size() > 0) {
                for (JsonNode entry : type) {
                    if (!entry.isTextual() || SIMPLE_TYPES.contains(entry.textValue())) {
                        return false;
                    }
                }
                return true;
            }
            return false;
        }

        // a node with an $id starts a resource: its $refs resolve against it, and its $id against the parent's base
        private Node withBase(JsonNode node, Path location, JsonNode parentBase, URI parentBaseUri) {
            JsonNode id = node.get(version == SpecificationVersion.DRAFT_4 ? "id" : "$id");
            JsonNode base = parentBase == null ? node : parentBase;
            if (id == null || !id.isTextual() || id.textValue().isEmpty() || id.textValue().startsWith("#")) {
                return new Node(location, base, parentBaseUri);
            }
            URI resolved = resolve(parentBaseUri, withoutFragment(id.textValue()));
            if (resolved == null) {
                return new Node(location, base, parentBaseUri);
            }
            resourcesById.putIfAbsent(resolved.toString(), node);
            return new Node(location, node, resolved);
        }

        private void checkPattern(Path location, String regex) {
            if (badPatterns.size() >= MAX_REPORTED) {
                if (!compiles(regex)) {
                    omittedBadPatterns++;
                }
                return;
            }
            try {
                Pattern.compile(RegularExpressions.replaceLongformCharacterProperties(RegularExpressions.replaceDollarAnchors(regex)));
            } catch (PatternSyntaxException invalid) {
                badPatternLocations.add(location);
                badPatterns.add(quote(regex) + " is not a valid regular expression: " + invalid.getDescription()
                    + (invalid.getIndex() >= 0 ? " near index " + invalid.getIndex() : ""));
            } catch (RuntimeException unreadable) {
                badPatternLocations.add(location);
                badPatterns.add(quote(regex) + " is not a valid regular expression");
            }
        }

        private boolean compiles(String regex) {
            try {
                Pattern.compile(RegularExpressions.replaceLongformCharacterProperties(RegularExpressions.replaceDollarAnchors(regex)));
                return true;
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private void resolveRefs() {
            for (Map.Entry<JsonNode, Ref> entry : refsByNode.entrySet()) {
                Node from = nodes.get(entry.getKey());
                Ref ref = entry.getValue();
                String resource = withoutFragment(ref.value);
                String fragment = ref.value.indexOf('#') >= 0 ? ref.value.substring(ref.value.indexOf('#') + 1) : "";
                JsonNode base;
                if (resource.isEmpty()) {
                    base = from.base;
                } else {
                    URI target = resolve(from.baseUri, resource);
                    String scheme = target != null ? target.getScheme() : null;
                    if (target != null && resourcesById.containsKey(target.toString())) {
                        base = resourcesById.get(target.toString());
                    } else if (scheme != null && ("classpath".equalsIgnoreCase(scheme) || "resource".equalsIgnoreCase(scheme))) {
                        classpathRefs = true;
                        warning(ref.location, quoteIri(ref.value) + " is read from MockServer's classpath when a request is matched, so it is not checked when the expectation is saved");
                        continue;
                    } else if (scheme != null && isRemote(target.toString())) {
                        if (!remoteRefsAllowed) {
                            ref.outcome = RefOutcome.MISSING;
                            ref.reason = quoteIri(ref.value) + " is a remote reference" + NOT_FETCHED;
                        }
                        continue;
                    } else if (scheme == null) {
                        ref.outcome = RefOutcome.MISSING;
                        ref.reason = quoteIri(ref.value) + " names a document that is not in this schema, and the schema has no absolute $id to find it from";
                        continue;
                    } else {
                        continue;
                    }
                }
                if (fragment.isEmpty()) {
                    ref.outcome = RefOutcome.RESOLVED;
                    ref.target = base;
                    continue;
                }
                if (!fragment.startsWith("/")) {
                    // an anchor, left to the library
                    continue;
                }
                if (pointerDeeperThan(ref.value, pointerLimit)) {
                    ref.outcome = RefOutcome.MISSING;
                    ref.reason = DEEPER_THAN_THE_SCHEMA.replace("<depth>", String.valueOf(documentDepth));
                    continue;
                }
                JsonNode target = pointer(base, fragment);
                if (target == null) {
                    ref.outcome = RefOutcome.MISSING;
                    ref.reason = quoteIri(ref.value) + " is not a valid JSON pointer";
                } else if (target.isMissingNode()) {
                    ref.outcome = RefOutcome.MISSING;
                    ref.reason = quoteIri(ref.value) + " does not resolve to anything in the schema";
                } else {
                    ref.outcome = RefOutcome.RESOLVED;
                    ref.target = target;
                }
            }
        }

        // as the library reads a pointer: percent-decoded, or as written when it does not decode
        private JsonNode pointer(JsonNode base, String fragment) {
            String decoded;
            try {
                decoded = URLDecoder.decode(fragment.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException notEncoded) {
                decoded = fragment;
            }
            return decoded.isEmpty() || decoded.charAt(0) == '/' ? at(base, decoded) : null;
        }

        private boolean isRemote(String iri) {
            try {
                return JsonSchemaValidator.isRemoteRef(AbsoluteIri.of(iri));
            } catch (RuntimeException notAnIri) {
                return false;
            }
        }

        // compiles the schema as matching does, without fetching or reading anything; false when it does not compile
        private boolean compile(String strictJson) {
            try {
                SchemaRegistry registry = JsonSchemaValidator.createSchemaRegistry(registryVersion, false);
                registry.getSchema(strictJson, InputFormat.JSON);
            } catch (StackOverflowError tooDeep) {
                if (longestRefSegments > MAX_POINTER_SEGMENTS) {
                    problem(longestRef.location, quoteIri(longestRef.value) + " has " + longestRefSegments + " parts, too many to resolve: following it overflows the stack");
                } else {
                    problem(Path.ROOT, TOO_DEEP);
                }
                return false;
            } catch (RuntimeException failed) {
                if (!badPatterns.isEmpty()) {
                    for (int i = 0; i < badPatterns.size(); i++) {
                        problem(badPatternLocations.get(i), badPatterns.get(i));
                    }
                    omittedProblems += omittedBadPatterns;
                    omittedCompileProblems += omittedBadPatterns;
                } else {
                    String reason = classpathRefs ? null : withoutCredentials(rootCause(failed).getMessage());
                    problem(Path.ROOT, "the schema cannot be compiled" + (reason != null && !reason.isBlank() ? ": " + abbreviate(reason.replaceAll("\\s+", " ")) : ""));
                }
                return false;
            }
            for (int i = 0; i < badPatterns.size(); i++) {
                // the library compiled it, so it reads the pattern differently; matching is unchanged
                warning(badPatternLocations.get(i), badPatterns.get(i));
            }
            omittedWarnings += omittedBadPatterns;
            return true;
        }

        /*
         * Every request reaches the root and, from a schema it reaches, its allOf, oneOf, not and if schemas, the first
         * anyOf schema and the target of its $ref. Every request must pass the root, its allOf schemas and $ref targets.
         * Up to draft-07 a $ref replaces the rest of its schema, so only the $ref is followed there.
         */
        private void classify(JsonNode root) {
            Set<JsonNode> reached = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<JsonNode> mustPass = Collections.newSetFromMap(new IdentityHashMap<>());
            close(root, reached, true);
            close(root, mustPass, false);
            Path cycle = cycle(root);
            if (cycle != null) {
                unworkable(cycle, "refers back to a schema that holds it without moving into the request, so matching never finishes");
            }
            for (Map.Entry<JsonNode, Ref> entry : refsByNode.entrySet()) {
                Ref ref = entry.getValue();
                if (ref.outcome == RefOutcome.MISSING && !ref.location.equals(cycle)) {
                    if (reached.contains(entry.getKey())) {
                        unworkable(ref.location, ref.reason + ", so matching is undecided for every request");
                    } else {
                        warning(ref.location, ref.reason + SOMETIMES);
                    }
                }
            }
            for (Map.Entry<JsonNode, Path> entry : pointersDeeperThanTheSchema.entrySet()) {
                String reason = DEEPER_THAN_THE_SCHEMA.replace("<depth>", String.valueOf(documentDepth));
                if (reached.contains(entry.getKey())) {
                    unworkable(entry.getValue(), reason + ", so matching is undecided for every request");
                } else {
                    warning(entry.getValue(), reason + SOMETIMES);
                }
            }
            for (Map.Entry<JsonNode, Path> entry : badTypes.entrySet()) {
                JsonNode type = entry.getKey().get("type");
                String description = (type.isTextual() ? quote(type.textValue()) + " is not a JSON Schema type" : abbreviate(type.toString()) + " holds no JSON Schema type")
                    + ", use one of " + String.join(", ", SIMPLE_TYPES);
                if (mustPass.contains(entry.getKey()) && !replacedByRef(entry.getKey())) {
                    unworkable(entry.getValue(), description);
                } else {
                    warning(entry.getValue(), description + "; this part of the schema never matches");
                }
            }
        }

        private void close(JsonNode root, Set<JsonNode> into, boolean reached) {
            Deque<JsonNode> pending = new ArrayDeque<>();
            pending.push(root);
            while (!pending.isEmpty() && into.size() < MAX_SCHEMA_NODES) {
                JsonNode node = pending.pop();
                if (into.add(node)) {
                    for (JsonNode next : edges(node, reached)) {
                        pending.push(next);
                    }
                }
            }
        }

        private List<JsonNode> edges(JsonNode node, boolean reached) {
            List<JsonNode> edges = new ArrayList<>();
            Ref ref = refsByNode.get(node);
            if (ref != null && ref.outcome == RefOutcome.RESOLVED && ref.target.isObject()) {
                edges.add(ref.target);
            }
            if (replacedByRef(node)) {
                return edges;
            }
            addAll(edges, node.get("allOf"), Integer.MAX_VALUE);
            if (reached) {
                addAll(edges, node.get("oneOf"), Integer.MAX_VALUE);
                addAll(edges, node.get("anyOf"), 1);
                for (String keyword : new String[]{"not", "if"}) {
                    if (node.has(keyword) && node.get(keyword).isObject()) {
                        edges.add(node.get(keyword));
                    }
                }
            }
            return edges;
        }

        private void addAll(List<JsonNode> edges, JsonNode array, int limit) {
            if (array != null && array.isArray()) {
                for (int i = 0; i < Math.min(limit, array.size()); i++) {
                    if (array.get(i).isObject()) {
                        edges.add(array.get(i));
                    }
                }
            }
        }

        private boolean replacedByRef(JsonNode node) {
            boolean upToDraft7 = version == SpecificationVersion.DRAFT_4 || version == SpecificationVersion.DRAFT_6 || version == SpecificationVersion.DRAFT_7;
            return upToDraft7 && refsByNode.containsKey(node);
        }

        // the location of a $ref that every request follows back to a schema it is still in, if there is one
        private Path cycle(JsonNode root) {
            Map<JsonNode, Integer> state = new IdentityHashMap<>();
            Deque<Object[]> stack = new ArrayDeque<>();
            stack.push(new Object[]{root, edges(root, true).iterator()});
            state.put(root, 1);
            while (!stack.isEmpty() && state.size() < MAX_SCHEMA_NODES) {
                Object[] top = stack.peek();
                @SuppressWarnings("unchecked")
                Iterator<JsonNode> next = (Iterator<JsonNode>) top[1];
                if (!next.hasNext()) {
                    state.put((JsonNode) top[0], 2);
                    stack.pop();
                    continue;
                }
                JsonNode child = next.next();
                Integer seen = state.get(child);
                if (seen == null) {
                    state.put(child, 1);
                    stack.push(new Object[]{child, edges(child, true).iterator()});
                } else if (seen == 1) {
                    for (Object[] frame : stack) {
                        Ref ref = refsByNode.get((JsonNode) frame[0]);
                        if (ref != null && ref.target == child) {
                            return ref.location;
                        }
                    }
                    Ref ref = refsByNode.get((JsonNode) top[0]);
                    return ref != null ? ref.location : nodes.getOrDefault((JsonNode) top[0], new Node(Path.ROOT, null, null)).location;
                }
            }
            return null;
        }

        // every other meta-schema violation: matching ignores it or reads it its own way, as it did before
        private void metaValidate(JsonNode root, String strictJson) {
            List<Error> errors;
            try {
                SchemaRegistry registry = JsonSchemaValidator.createSchemaRegistry(version, false);
                Schema metaSchema = registry.getSchema(SchemaLocation.of(version.getDialectId()));
                // a pattern is checked as the matcher compiles it, not as the meta-schema's regex format reads it
                ExecutionConfig config = ExecutionConfig.builder().formatAssertionsEnabled(false).build();
                errors = metaSchema.validate(new CappedErrorsExecutionContext(config, MAX_META_SCHEMA_ERRORS), strictJson, InputFormat.JSON);
            } catch (StackOverflowError | RuntimeException metaSchemaUnavailable) {
                // the meta-schemas are bundled, and this only warns
                return;
            }
            Map<Path, List<Error>> byLocation = new LinkedHashMap<>();
            for (Error error : errors) {
                if (error != CappedErrorsExecutionContext.NOT_KEPT && error.getInstanceLocation() != null) {
                    byLocation.computeIfAbsent(path(root, error.getInstanceLocation()), k -> new ArrayList<>()).add(error);
                }
            }
            byLocation.forEach((location, locationErrors) -> {
                if (!reportedLocations.contains(location)) {
                    warning(location, describe(locationErrors) + "; this is not valid JSON Schema, so it may not match the way it reads");
                }
            });
        }

        // the path of an instance location in the schema, naming the same container as the walk did
        private Path path(JsonNode root, NodePath instanceLocation) {
            Path path = Path.ROOT;
            JsonNode node = root;
            for (int i = 0; i < instanceLocation.getNameCount(); i++) {
                Object element = instanceLocation.getElement(i);
                if (element instanceof Integer) {
                    path = path.item(node, (Integer) element);
                    node = node != null ? node.get((Integer) element) : null;
                } else {
                    path = path.field(node, String.valueOf(element));
                    node = node != null ? node.get(String.valueOf(element)) : null;
                }
            }
            return path;
        }

        private String describe(List<Error> errors) {
            Set<String> messages = new LinkedHashSet<>();
            for (Error error : errors) {
                if (messages.size() < 3) {
                    messages.add(error.getMessage());
                }
            }
            return String.join("; ", messages);
        }
    }

    /**
     * Whether {@code schemaKeyword}, a schema's {@code $schema}, names no draft the library has and could not be loaded
     * when the schema is compiled: a json-schema.org URI is read only from the classpath, and any other is not fetched
     * unless remote references are allowed. Such a schema is compiled as if it had no {@code $schema}.
     */
    static boolean isUnloadableDialect(JsonNode schemaKeyword, boolean remoteRefsAllowed) {
        if (schemaKeyword == null || !schemaKeyword.isTextual() || schemaKeyword.textValue().isBlank()) {
            return false;
        }
        String dialectId = schemaKeyword.textValue();
        if (SpecificationVersion.fromDialectId(normalisedDialectId(dialectId)).isPresent()) {
            return false;
        }
        if (remoteRefsAllowed && !dialectId.toLowerCase(Locale.ROOT).contains("://json-schema.org/")) {
            return false;
        }
        try {
            // a registry that never fetches, so this reads only what compiling the schema would read
            JsonSchemaValidator.createSchemaRegistry(SpecificationVersion.DRAFT_7, false).getSchema(SchemaLocation.of(dialectId));
            return false;
        } catch (RuntimeException unloadable) {
            return true;
        }
    }

    // as the library reads a $schema, so a json-schema.org URI that differs only in its form names the same draft
    private static String normalisedDialectId(String id) {
        if (id.contains("://json-schema.org/draft")) {
            if (id.contains("/draft-07/")) {
                return SpecificationVersion.DRAFT_7.getDialectId();
            } else if (id.contains("/draft/2019-09/")) {
                return SpecificationVersion.DRAFT_2019_09.getDialectId();
            } else if (id.contains("/draft/2020-12/")) {
                return SpecificationVersion.DRAFT_2020_12.getDialectId();
            } else if (id.contains("/draft-04/")) {
                return SpecificationVersion.DRAFT_4.getDialectId();
            } else if (id.contains("/draft-06/")) {
                return SpecificationVersion.DRAFT_6.getDialectId();
            }
        }
        return id;
    }

    private static String name(SpecificationVersion version) {
        switch (version) {
            case DRAFT_4:
                return "draft-04";
            case DRAFT_6:
                return "draft-06";
            case DRAFT_2019_09:
                return "2019-09";
            case DRAFT_2020_12:
                return "2020-12";
            default:
                return "draft-07";
        }
    }

    private static String textOf(JsonNode node) {
        return node != null && node.isTextual() ? node.textValue() : "";
    }

    private static String withoutFragment(String iri) {
        return iri.indexOf('#') >= 0 ? iri.substring(0, iri.indexOf('#')) : iri;
    }

    // reference resolved against base, or reference itself when there is no base; null when either is not a URI
    private static URI resolve(URI base, String reference) {
        try {
            URI uri = new URI(reference);
            return base != null && base.isAbsolute() && !base.isOpaque() ? base.resolve(uri) : uri;
        } catch (Exception notAUri) {
            return null;
        }
    }

    private static Throwable rootCause(Throwable failed) {
        Throwable cause = failed;
        for (int depth = 0; cause.getCause() != null && cause.getCause() != cause && depth < 10; depth++) {
            cause = cause.getCause();
        }
        return cause;
    }

    // the node a JSON pointer names in base, read as JsonPointer reads it, without building a node per part
    private static JsonNode at(JsonNode base, String pointer) {
        JsonNode node = base;
        int start = 1;
        while (start <= pointer.length()) {
            int end = pointer.indexOf('/', start);
            if (end < 0) {
                end = pointer.length();
            }
            String segment = unescapePointerSegment(pointer.substring(start, end));
            node = node.isObject() ? node.get(segment) : node.isArray() ? node.get(pointerIndex(segment)) : null;
            if (node == null) {
                return MissingNode.getInstance();
            }
            start = end + 1;
        }
        return node;
    }

    private static String unescapePointerSegment(String segment) {
        if (segment.indexOf('~') < 0) {
            return segment;
        }
        StringBuilder unescaped = new StringBuilder(segment.length());
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '~' && i + 1 < segment.length() && (segment.charAt(i + 1) == '0' || segment.charAt(i + 1) == '1')) {
                unescaped.append(segment.charAt(++i) == '0' ? '~' : '/');
            } else {
                unescaped.append(c);
            }
        }
        return unescaped.toString();
    }

    // an array index as JsonPointer reads one: digits without a leading zero that fit an int, otherwise -1
    private static int pointerIndex(String segment) {
        if (segment.isEmpty() || segment.length() > 10 || (segment.length() > 1 && segment.charAt(0) == '0')) {
            return -1;
        }
        for (int i = 0; i < segment.length(); i++) {
            if (segment.charAt(i) < '0' || segment.charAt(i) > '9') {
                return -1;
            }
        }
        long index = Long.parseLong(segment);
        return index > Integer.MAX_VALUE ? -1 : (int) index;
    }

    // the deepest nesting of objects and arrays in json, read without building anything
    static int depth(String json) {
        int depth = 0;
        int deepest = 0;
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{' || c == '[') {
                deepest = Math.max(deepest, ++depth);
            } else if (c == '}' || c == ']') {
                depth--;
            }
        }
        return deepest;
    }

    /*
     * Whether reference's fragment is a JSON pointer with more parts than limit, counted without copying it and stopping
     * at the limit. Each part moves one level down, so in a document nested limit deep such a pointer names nothing; a
     * percent-encoded slash only adds parts, so the raw count is a lower bound.
     */
    static boolean pointerDeeperThan(String reference, int limit) {
        int hash = reference.indexOf('#');
        if (hash < 0 || hash + 1 >= reference.length() || reference.charAt(hash + 1) != '/') {
            return false;
        }
        int parts = 0;
        for (int i = hash + 1; i < reference.length(); i++) {
            if (reference.charAt(i) == '/' && ++parts > limit) {
                return true;
            }
        }
        return false;
    }

    // whether the fragment after reference's '#' has more '/' than limit, a pointer or not, which the library parses part by part
    private static boolean fragmentDeeperThan(String reference, int limit) {
        int parts = 0;
        for (int i = reference.indexOf('#') + 1; i > 0 && i < reference.length(); i++) {
            if (reference.charAt(i) == '/' && ++parts > limit) {
                return true;
            }
        }
        return false;
    }

    // whether any reference or id in the document, in a schema or not, has a fragment deeper than limit
    private static boolean holdsPointerDeeperThan(JsonNode root, int limit) {
        Deque<JsonNode> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (node.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    JsonNode value = field.getValue();
                    if (value.isTextual()) {
                        String name = field.getKey();
                        if (IDENTIFIER_KEYWORDS.contains(name) && fragmentDeeperThan(value.textValue(), limit)) {
                            return true;
                        }
                    } else if (value.isContainerNode()) {
                        pending.push(value);
                    }
                }
            } else {
                for (JsonNode item : node) {
                    if (item.isContainerNode()) {
                        pending.push(item);
                    }
                }
            }
        }
        return false;
    }

    private static int segments(String ref) {
        int segments = 0;
        for (int i = ref.indexOf('#') + 1; i < ref.length(); i++) {
            if (ref.charAt(i) == '/') {
                segments++;
            }
        }
        return segments;
    }

    private static void appendName(StringBuilder location, String name) {
        String shown = abbreviate(name);
        if (!shown.isEmpty() && (Character.isLetter(shown.charAt(0)) || shown.charAt(0) == '_' || shown.charAt(0) == '$') && shown.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '-')) {
            location.append('.').append(shown);
        } else {
            location.append("['").append(shown.replace("'", "\\'")).append("']");
        }
    }

    // an IRI as it is quoted in a message, without its user info or query, which may hold credentials
    private static String quoteIri(String iri) {
        String redacted = withoutCredentials(iri);
        int query = redacted.indexOf('?');
        if (query >= 0) {
            int fragment = redacted.indexOf('#', query);
            redacted = redacted.substring(0, query) + (fragment >= 0 ? redacted.substring(fragment) : "");
        }
        return quote(redacted);
    }

    /**
     * {@code text} with the user info and query of each absolute IRI in it removed, as either may hold credentials; it
     * takes time linear in the length of {@code text}, which may be any length.
     */
    public static String withoutCredentials(String text) {
        if (text == null) {
            return null;
        }
        return withoutIriQueries(withoutUserInfo(text));
    }

    // drops the user info after each "scheme://", up to its '@'
    private static String withoutUserInfo(String text) {
        StringBuilder result = new StringBuilder(text.length());
        boolean scheme = false;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            result.append(c);
            if (c == ':' && scheme && text.startsWith("//", i + 1)) {
                result.append("//");
                i += 3;
                int end = i;
                while (end < text.length() && "/?#@".indexOf(text.charAt(end)) < 0 && !endsIriPart(text.charAt(end))) {
                    end++;
                }
                if (end < text.length() && text.charAt(end) == '@') {
                    i = end + 1;
                }
                scheme = false;
                continue;
            }
            scheme = isSchemeCharacter(c) && (scheme || Character.isLetter(c) && c < 128);
            i++;
        }
        return result.toString();
    }

    // drops the query of each "scheme:...?query", up to a '#', a quote or whitespace
    private static String withoutIriQueries(String text) {
        StringBuilder result = new StringBuilder(text.length());
        boolean scheme = false;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == ':' && scheme) {
                int end = i + 1;
                while (end < text.length() && !endsIriPart(text.charAt(end)) && text.charAt(end) != '?') {
                    end++;
                }
                result.append(text, i, end);
                if (end < text.length() && text.charAt(end) == '?') {
                    while (end < text.length() && !endsIriPart(text.charAt(end))) {
                        end++;
                    }
                }
                // no IRI starts before end: each would end at the same place
                i = end;
                scheme = false;
                continue;
            }
            result.append(c);
            scheme = isSchemeCharacter(c) && (scheme || Character.isLetter(c) && c < 128);
            i++;
        }
        return result.toString();
    }

    private static boolean isSchemeCharacter(char c) {
        return c < 128 && (Character.isLetterOrDigit(c) || c == '+' || c == '.' || c == '-');
    }

    // '#', a quote, or whitespace as a regex \\s reads it
    private static boolean endsIriPart(char c) {
        return "#'\" \t\n\u000B\f\r".indexOf(c) >= 0;
    }

    private static String quote(String value) {
        return "\"" + abbreviate(value) + "\"";
    }

    private static String abbreviate(String value) {
        return abbreviate(value, MAX_QUOTED_CHARACTERS);
    }

    /**
     * {@code value} with its control characters escaped as {@code escapeControlCharactersForLog} does, then cut to its
     * first {@code maximum} characters followed by "..." when it is longer, never splitting a surrogate pair.
     */
    public static String abbreviate(String value, int maximum) {
        value = escapeControlCharactersForLog(value);
        if (value.length() <= maximum) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(maximum - 1)) ? maximum - 1 : maximum;
        return value.substring(0, end) + "...";
    }

    // the known keyword within two edits of name, if there is one
    private static String closest(String name, Set<String> keywords) {
        if (name.length() > 40) {
            return null;
        }
        String closest = null;
        int best = 3;
        for (String keyword : keywords) {
            if (Math.abs(keyword.length() - name.length()) < best) {
                int distance = editDistance(name, keyword, best);
                if (distance < best) {
                    best = distance;
                    closest = keyword;
                }
            }
        }
        return closest;
    }

    private static int editDistance(String a, String b, int limit) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            int rowMinimum = current[0];
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
                rowMinimum = Math.min(rowMinimum, current[j]);
            }
            if (rowMinimum >= limit) {
                return limit;
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
