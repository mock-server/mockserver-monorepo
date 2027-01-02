package org.mockserver.error;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.InputCoercionException;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblems;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.mockserver.validator.SchemaProblems.quote;

/**
 * Builds the {@link MockServerError} for a control-plane request the caller got wrong: a field missing or out of
 * range, an id that names nothing, a feature that is off, a body that is not JSON or does not fit the shape the
 * endpoint reads. Jackson's and other libraries' messages are translated into where the problem is and what was
 * expected, never passed on, as they can name Java classes. Only on the failure path: nothing here runs for a
 * request that succeeds.
 */
public final class RequestErrors {

    private static final int MAX_EXPLANATION_PART_CHARACTERS = 120;
    // the YAML parser's own words that contain a credential name, which are not looked at for one
    private static final String[] PARSER_PHRASES = {"simple key", "duplicate keys", "duplicate key", "unacceptable key", "expected key", "any token", "next token"};

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // the text of a library or JVM message, which is not shown: a class name, a parser's source excerpt or a stack frame
    private static final Pattern LIBRARY_TEXT = Pattern.compile("\\b(?:java|javax|jakarta|com|org|io|net|sun)\\.[a-z]\\w*\\.|Exception\\b|\\[Source:|\\bat [\\w$.]+\\(");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");
    private static final Pattern NUMBER_IN_MESSAGE = Pattern.compile("\\(([-+0-9.eE]{1,40})\\)");
    private static final Map<Class<?>, Set<String>> KNOWN_FIELDS = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Map.Entry<ObjectMapper, ObjectMapper>> REPORTING_MAPPERS = new ConcurrentHashMap<>();
    // MockServer's own wording that opens with what it is about: "'host' field is required", "query parameter 'name' is required"
    private static final Pattern FIELD_FIRST = Pattern.compile("'([A-Za-z_$][\\w$.]{0,99})' (?:field )?(.+)", Pattern.DOTALL);
    private static final Pattern PARAMETER_FIRST = Pattern.compile("(?:query )?parameter '([\\w$.-]{1,100})' (.+)", Pattern.DOTALL);

    private RequestErrors() {
    }

    /**
     * {@code summary}, with one problem at {@code location} (a JSONPath such as {@code $.host}, or null).
     */
    public static MockServerError invalid(String summary, String location, String message) {
        return invalid(summary, location, message, null);
    }

    /**
     * {@code summary}, with one problem at {@code location} and {@code hint}, what to change.
     */
    public static MockServerError invalid(String summary, String location, String message, String hint) {
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary).problem(problem(SchemaProblem.Kind.OTHER, location, message, hint)).build();
    }

    /**
     * {@code summary}, with {@code message}, MockServer's own description of one problem; one that opens with the
     * field or query parameter it is about ({@code 'host' field is required}) is located there.
     */
    public static MockServerError described(String summary, String message) {
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary).problem(described(message)).build();
    }

    /**
     * The problem {@code message} describes, located as {@link #described(String, String)} locates it.
     */
    public static SchemaProblem described(String message) {
        Matcher field = FIELD_FIRST.matcher(message);
        if (field.matches()) {
            String location = "$." + field.group(1);
            return problem(field.group(2).startsWith("is required") ? SchemaProblem.Kind.REQUIRED : SchemaProblem.Kind.OTHER, location, field.group(2), null);
        }
        Matcher parameter = PARAMETER_FIRST.matcher(message);
        if (parameter.matches()) {
            return SchemaProblem.problem(parameter.group(2).startsWith("is required") ? SchemaProblem.Kind.REQUIRED : SchemaProblem.Kind.OTHER, parameter.group(2))
                .location("?" + parameter.group(1)).build();
        }
        return problem(SchemaProblem.Kind.OTHER, null, message, null);
    }

    /**
     * {@code summary}: {@code location} is required; {@code hint} says what to give.
     */
    public static MockServerError required(String summary, String location, String hint) {
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary).problem(problem(SchemaProblem.Kind.REQUIRED, location, "is required", hint)).build();
    }

    /**
     * {@code found}, given at {@code location}, is not one of {@code allowed} (a list such as {@code "A, B, C"}), or was
     * not given when {@code found} is blank.
     */
    public static MockServerError notOneOf(String summary, String location, String found, String allowed) {
        boolean missing = found == null || found.isBlank();
        SchemaProblem.Builder problem = missing
            ? SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "is required; use one of " + allowed)
            : SchemaProblem.problem(SchemaProblem.Kind.ENUM, "expected one of " + allowed + ", found " + found).found(found);
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problem(problem.location(location).pointer(pointer(location)).expected(allowed).build())
            .build();
    }

    /**
     * Nothing is called {@code found}: a {@code 404} naming where the name was given and how to list what exists.
     */
    public static MockServerError notFound(String summary, String location, String found, String fix) {
        return MockServerError.error(ErrorKind.NOT_FOUND, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, found == null ? "names nothing that exists"
                : quote(org.mockserver.validator.SchemaProblems.shorten(found, MockServerError.MAX_VALUE_CHARACTERS)) + " names nothing that exists")
                .location(location).pointer(pointer(location)).found(found).build())
            .fix(fix)
            .build();
    }

    private static final String NO_EXPECTATION_WITH_ID = "no expectation is active with this id";

    /**
     * No active expectation has {@code id}: a {@code 404}, thrown so it passes up through callers that expect an
     * {@link IllegalArgumentException}.
     */
    public static MockServerErrorException noExpectationWithId(String id) {
        return new MockServerErrorException(notFound(NO_EXPECTATION_WITH_ID, "$.id", id,
            "list the active expectations with PUT /mockserver/retrieve?type=ACTIVE_EXPECTATIONS"));
    }

    /**
     * The same refusal as {@link #noExpectationWithId(String)} as a {@code 400}, for the operations whose status for an
     * unknown id stays {@code 400} (clear and retrieve).
     */
    public static MockServerErrorException unknownExpectationId(String id) {
        MockServerError notFound = noExpectationWithId(id).getError();
        return new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, NO_EXPECTATION_WITH_ID)
            .problems(notFound.getProblems())
            .fix(notFound.getFix())
            .build());
    }

    /**
     * A feature that is off: a {@code 403} naming the setting that turns it on.
     */
    public static MockServerError featureDisabled(String summary, String setting, String currentValue) {
        return MockServerError.error(ErrorKind.FEATURE_DISABLED, summary)
            .setting(setting, currentValue)
            .fix("set " + setting + " to true, as -Dmockserver." + setting + "=true, the MOCKSERVER_" + constantCase(setting) + " environment variable or PUT /mockserver/configuration, then try again")
            .build();
    }

    /**
     * The error for {@code throwable}, a client mistake found while reading or applying a request: a
     * {@link MockServerErrorException}'s own error, a body that is not JSON, a field of the wrong type or shape, a field
     * that is not allowed (with the closest allowed name), or a check of MockServer's own whose message says what is
     * wrong. Any other message, which may be a library's, is left out.
     */
    public static MockServerError fromException(ErrorKind kind, String summary, Throwable throwable) {
        if (throwable instanceof MockServerErrorException) {
            return ((MockServerErrorException) throwable).getError();
        }
        return MockServerError.error(kind, summary).problem(problem(throwable)).build();
    }

    /**
     * The error for a JSON or YAML document that could not be parsed: {@code summary} and where reading stopped as the
     * message, the parser's explanation in the hint, and, when the caller sent the document inline as
     * {@code inlineDocument}, the line with a caret under the position. Pass null for a document MockServer read from a
     * file or fetched, so none of it is quoted. A line that may hold a credential is never quoted; the hint says so.
     */
    public static MockServerError unparseableDocument(String summary, JsonProcessingException exception, String inlineDocument, Configuration configuration) {
        MarkedYAMLException yaml = yamlCause(exception);
        int line;
        int column;
        if (yaml != null && yaml.getProblemMark() != null) {
            // YAML's own mark is where the problem is; Jackson's location is where its reader had got to
            line = yaml.getProblemMark().getLine() + 1;
            column = yaml.getProblemMark().getColumn() + 1;
        } else {
            JsonLocation at = exception.getLocation();
            line = at != null ? at.getLineNr() : -1;
            column = at != null ? at.getColumnNr() : -1;
        }
        boolean located = line > 0 && column > 0;
        Set<String> credentialNames = Credentials.bodyFields(configuration);
        DocumentExcerpt.Result excerpt = located && inlineDocument != null ? DocumentExcerpt.quietly(inlineDocument, line, column, credentialNames) : null;
        String hint = parserExplanation(exception, yaml, credentialNames) + "; correct the document there and send it again";
        if (excerpt != null && excerpt.withheld) {
            hint += "; the line is not shown because it may hold a credential";
        }
        String where = located ? " at line " + line + ", column " + column : "";
        return MockServerError.error(ErrorKind.INVALID_REQUEST, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "it is not valid JSON or YAML" + where).hint(hint).build())
            .shownExcerpt(excerpt == null ? null : excerpt.text)
            .build();
    }

    private static MarkedYAMLException yamlCause(Throwable exception) {
        Throwable cause = exception;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof MarkedYAMLException) {
                return (MarkedYAMLException) cause;
            }
        }
        return null;
    }

    // YAML's own words (what it was parsing and what it found), which name at most a token of the document; each part
    // is bounded, and a part that may name a credential is left out
    private static String parserExplanation(JsonProcessingException exception, MarkedYAMLException yaml, Set<String> credentialNames) {
        if (yaml != null) {
            String context = explanationPart(yaml.getContext(), credentialNames);
            String problem = explanationPart(yaml.getProblem(), credentialNames);
            String explanation = context.isEmpty() ? problem : problem.isEmpty() ? context : context + ", " + problem;
            if (!explanation.isEmpty()) {
                return explanation;
            }
        }
        return SchemaProblems.notJsonReason(exception);
    }

    private static String explanationPart(String part, Set<String> credentialNames) {
        if (part == null) {
            return "";
        }
        String line = part.replace('\n', ' ').replace('\r', ' ').trim();
        if (line.length() > MAX_EXPLANATION_PART_CHARACTERS) {
            int end = Character.isHighSurrogate(line.charAt(MAX_EXPLANATION_PART_CHARACTERS - 1)) ? MAX_EXPLANATION_PART_CHARACTERS - 1 : MAX_EXPLANATION_PART_CHARACTERS;
            line = line.substring(0, end) + "...";
        }
        String checked = line.toLowerCase(Locale.ROOT);
        for (String phrase : PARSER_PHRASES) {
            checked = checked.replace(phrase, " ");
        }
        return DocumentExcerpt.mayHoldCredential(checked, credentialNames) ? "" : line;
    }

    /**
     * The problem {@code throwable} describes, as {@link #fromException} gives it.
     */
    public static SchemaProblem problem(Throwable throwable) {
        if (throwable instanceof UnrecognizedPropertyException) {
            UnrecognizedPropertyException unknown = (UnrecognizedPropertyException) throwable;
            Collection<Object> known = unknown.getKnownPropertyIds();
            List<String> names = new ArrayList<>();
            if (known != null) {
                known.forEach(id -> names.add(String.valueOf(id)));
            }
            return notAllowed(location(unknown), unknown.getPropertyName(), names);
        }
        if (throwable instanceof JsonMappingException) {
            JsonMappingException mapping = (JsonMappingException) throwable;
            String location = location(mapping);
            Throwable root = root(mapping);
            if (root instanceof InputCoercionException) {
                InputCoercionException coercion = (InputCoercionException) root;
                Matcher number = NUMBER_IN_MESSAGE.matcher(String.valueOf(coercion.getOriginalMessage()));
                return SchemaProblem.problem(SchemaProblem.Kind.RANGE, "is too large or too small for " + describe(coercion.getTargetType()))
                    .location(location).pointer(pointer(location)).found(number.find() ? number.group(1) : null).build();
            }
            if (root != mapping && root instanceof IllegalArgumentException && !(root instanceof MockServerErrorException) && isOwnMessage(root.getMessage())) {
                return problem(SchemaProblem.Kind.OTHER, location, root.getMessage(), null);
            }
            if (mapping instanceof InvalidFormatException) {
                InvalidFormatException format = (InvalidFormatException) mapping;
                Object value = format.getValue();
                return SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected " + describe(format.getTargetType()) + (value == null ? "" : ", found " + shown(value)))
                    .location(location).pointer(pointer(location)).expected(describe(format.getTargetType())).found(value == null ? null : String.valueOf(value)).build();
            }
            if (mapping instanceof MismatchedInputException && ((MismatchedInputException) mapping).getTargetType() != null) {
                Class<?> target = ((MismatchedInputException) mapping).getTargetType();
                return SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected " + describe(target))
                    .location(location).pointer(pointer(location)).expected(describe(target)).build();
            }
            if (mapping.getLocation() != null && (mapping.getPath() == null || mapping.getPath().isEmpty())) {
                return SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, MockServerError.malformedJson(mapping).getMessage()).build();
            }
            return problem(SchemaProblem.Kind.TYPE, location, "has the wrong type or shape", null);
        }
        if (throwable instanceof JsonProcessingException) {
            return SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, MockServerError.malformedJson((JsonProcessingException) throwable).getMessage()).build();
        }
        if (throwable != null && isOwnMessage(throwable.getMessage())) {
            return described(throwable.getMessage());
        }
        return problem(SchemaProblem.Kind.OTHER, null, "it could not be read", null);
    }

    /**
     * {@code body} as JSON; an empty body is refused, and one that is not JSON with {@link ErrorKind#MALFORMED_JSON}.
     */
    public static JsonNode readJson(String body) {
        return readJson(OBJECT_MAPPER, body);
    }

    private static JsonNode readJson(ObjectMapper objectMapper, String body) {
        if (body == null || body.isBlank()) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, "the request body is empty")
                .fix("send a JSON body, as the REST API specification describes for this endpoint")
                .build());
        }
        try {
            return objectMapper.readTree(body);
        } catch (JsonProcessingException notJson) {
            throw new MockServerErrorException(MockServerError.malformedJson(notJson));
        }
    }

    /**
     * {@code json} read as a {@code type} by {@code objectMapper}, refusing each top-level field that it would have
     * ignored (with the closest name {@code type} does have) as well as a value of the wrong type; each refusal is
     * {@code kind}, or {@code unknownFieldKind} for a field that is not allowed, with {@code summary}. A name the mapper
     * reads, under whatever spelling its rules accept (case, aliases), is never refused.
     */
    public static <T> T read(ObjectMapper objectMapper, String json, Class<T> type, ErrorKind kind, ErrorKind unknownFieldKind, String summary) {
        return read(objectMapper, json, type, kind, unknownFieldKind, summary, (name, known) -> null);
    }

    /**
     * As {@link #read(ObjectMapper, String, Class, ErrorKind, ErrorKind, String)}, with the hint for a field that is not
     * allowed from {@code unknownFieldHint}, given its name and the fields {@code type} has; a null hint gives the usual one.
     */
    public static <T> T read(ObjectMapper objectMapper, String json, Class<T> type, ErrorKind kind, ErrorKind unknownFieldKind, String summary,
                             BiFunction<String, Set<String>, String> unknownFieldHint) {
        JsonNode node = readJson(objectMapper, json);
        IgnoredFields ignored = new IgnoredFields(type, node, unknownFieldHint);
        T value;
        try {
            value = reporting(objectMapper, type).readerFor(type).withHandler(ignored).readValue(node);
        } catch (IOException | IllegalArgumentException invalid) {
            if (invalid instanceof MockServerErrorException) {
                throw (MockServerErrorException) invalid;
            }
            ignored.refuseAny(objectMapper, unknownFieldKind, summary);
            // the caller's document may hold secrets under credential names; the error must not show them
            throw new MockServerErrorException(MockServerError.error(kind, summary).problem(problem(invalid)).credentials(Credentials.in(node)).build());
        }
        ignored.refuseAny(objectMapper, unknownFieldKind, summary);
        return value;
    }

    // a type marked to ignore every unknown field skips them without telling a handler, so it is read by a copy of the
    // mapper that reports them; as the mapper does not fail on an unknown field, the copy reads the same value
    private static ObjectMapper reporting(ObjectMapper objectMapper, Class<?> type) {
        com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value ignorals = objectMapper.getDeserializationConfig()
            .getDefaultPropertyIgnorals(type, objectMapper.getDeserializationConfig().introspectClassAnnotations(type).getClassInfo());
        if (ignorals == null || !ignorals.getIgnoreUnknown() || !ignorals.getIgnored().isEmpty()) {
            return objectMapper;
        }
        Map.Entry<ObjectMapper, ObjectMapper> cached = REPORTING_MAPPERS.get(type);
        if (cached == null || cached.getKey() != objectMapper) {
            cached = new AbstractMap.SimpleImmutableEntry<>(objectMapper, objectMapper.copy().addMixIn(type, ReportUnknownFields.class));
            REPORTING_MAPPERS.put(type, cached);
        }
        return cached.getValue();
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = false)
    private abstract static class ReportUnknownFields {
    }

    // asks the mapper itself which top-level fields it ignores, so its own spelling rules decide what is known
    private static final class IgnoredFields extends DeserializationProblemHandler {
        private final Class<?> type;
        private final JsonNode node;
        private final BiFunction<String, Set<String>, String> hint;
        private final List<String> names = new ArrayList<>();

        private IgnoredFields(Class<?> type, JsonNode node, BiFunction<String, Set<String>, String> hint) {
            this.type = type;
            this.node = node;
            this.hint = hint;
        }

        @Override
        public boolean handleUnknownProperty(DeserializationContext context, JsonParser parser, JsonDeserializer<?> deserializer, Object beanOrClass, String propertyName) {
            if (deserializer != null && deserializer.handledType() == type && node.has(propertyName) && !names.contains(propertyName)) {
                names.add(propertyName);
            }
            return false;
        }

        private void refuseAny(ObjectMapper objectMapper, ErrorKind kind, String summary) {
            if (names.isEmpty()) {
                return;
            }
            Set<String> known = KNOWN_FIELDS.computeIfAbsent(type, ignored -> knownFields(objectMapper, type));
            List<SchemaProblem> problems = new ArrayList<>();
            for (String name : names) {
                String given = name.length() > 200 ? null : hint.apply(name, known);
                problems.add(given == null ? notAllowed(child("$", name), name, known) : notAllowed(child("$", name), given));
            }
            throw new MockServerErrorException(MockServerError.error(kind, summary).problems(problems).credentials(Credentials.in(node)).build());
        }
    }

    /**
     * The closest of {@code candidates} to {@code name}, as {@code did you mean "x"?}, or null when none is close.
     */
    public static String didYouMean(String name, Collection<String> candidates) {
        String best = closest(name, candidates);
        return best == null ? null : "did you mean " + quote(best) + "?";
    }

    /**
     * The closest of {@code candidates} to {@code name}, ignoring case, within a third of its length; or null.
     */
    public static String closest(String name, Collection<String> candidates) {
        if (name == null || name.length() > 200) {
            return null;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        String best = null;
        int bestDistance = Math.max(2, name.length() / 3) + 1;
        for (String candidate : candidates) {
            if (candidate.equalsIgnoreCase(name)) {
                return candidate;
            }
            int distance = editDistance(lower, candidate.toLowerCase(Locale.ROOT), bestDistance);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        return best != null || lower.length() < 3 ? best : onlyCandidateStartingWith(lower, candidates);
    }

    // a name cut short, such as "tool" for "toolName", when just one candidate starts with it
    private static String onlyCandidateStartingWith(String lower, Collection<String> candidates) {
        String only = null;
        for (String candidate : candidates) {
            if (candidate.toLowerCase(Locale.ROOT).startsWith(lower)) {
                if (only != null) {
                    return null;
                }
                only = candidate;
            }
        }
        return only;
    }

    /**
     * {@code location} extended with {@code name}: {@code $.a.b}, or {@code $.a['b c']} for a name that is not an
     * identifier.
     */
    public static String child(String location, String name) {
        String parent = location == null ? "$" : location;
        return IDENTIFIER.matcher(name).matches() ? parent + "." + name : parent + "[" + quote(name).replace("'", "\\'").replaceAll("^\"|\"$", "'") + "]";
    }

    /**
     * The JSON pointer for a JSONPath {@code location} of the simple form {@code $.a.b[0]}, or null for another form.
     */
    public static String pointer(String location) {
        if (location == null || !location.startsWith("$") || location.contains("['") || location.contains("[\"")) {
            return null;
        }
        StringBuilder pointer = new StringBuilder();
        for (String step : location.substring(1).split("(?=[.\\[])")) {
            if (step.isEmpty()) {
                continue;
            }
            String token = step.startsWith(".") ? step.substring(1) : step.substring(1, step.length() - 1);
            pointer.append('/').append(token.replace("~", "~0").replace("/", "~1"));
        }
        return pointer.toString();
    }

    private static SchemaProblem problem(SchemaProblem.Kind kind, String location, String message, String hint) {
        return SchemaProblem.problem(kind, message).location(location).pointer(pointer(location)).hint(hint).build();
    }

    private static SchemaProblem notAllowed(String location, String name, Collection<String> known) {
        return notAllowed(location, Objects.requireNonNullElse(didYouMean(name, known), "remove it; the fields allowed here are listed in the REST API specification"));
    }

    private static SchemaProblem notAllowed(String location, String hint) {
        return SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, "field is not allowed")
            .location(location)
            .pointer(pointer(location))
            .hint(hint)
            .build();
    }

    /**
     * The hint for {@code name}, a field {@code PUT /mockserver/configuration} does not accept, when it is a setting
     * MockServer reads only at startup, such as {@code serverPort}, or a setting of {@code known} given with its
     * {@code mockserver.} prefix; null for any other name.
     */
    public static String configurationFieldHint(String name, Set<String> known) {
        String bare = name.startsWith("mockserver.") ? name.substring("mockserver.".length()) : name;
        if (!bare.equals(name) && known.contains(bare)) {
            return "send it as " + quote(bare) + ", without the mockserver. prefix";
        }
        String[] startupKeys = ConfigurationProperties.startupKeysFor(name);
        if (startupKeys == null) {
            return null;
        }
        return bare + " is read only at startup; set it with -D" + startupKeys[0] + (startupKeys[1] == null ? "" : " or " + startupKeys[1]);
    }

    private static Set<String> knownFields(ObjectMapper objectMapper, Class<?> type) {
        JavaType javaType = objectMapper.constructType(type);
        BeanDescription description = objectMapper.getDeserializationConfig().introspect(javaType);
        if (description.findAnySetterAccessor() != null || type.isInterface() || Map.class.isAssignableFrom(type)) {
            return Collections.emptySet();
        }
        Set<String> known = new TreeSet<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            known.add(property.getName());
            property.findAliases().forEach(alias -> known.add(alias.getSimpleName()));
        }
        known.addAll(description.getIgnoredPropertyNames());
        com.fasterxml.jackson.annotation.JsonIgnoreProperties.Value ignorals = objectMapper.getDeserializationConfig().getDefaultPropertyIgnorals(type, description.getClassInfo());
        if (ignorals != null) {
            known.addAll(ignorals.getIgnored());
        }
        return Collections.unmodifiableSet(known);
    }

    private static String location(JsonMappingException exception) {
        StringBuilder location = new StringBuilder("$");
        for (JsonMappingException.Reference reference : exception.getPath()) {
            if (reference.getFieldName() != null) {
                location.replace(0, location.length(), child(location.toString(), reference.getFieldName()));
            } else if (reference.getIndex() >= 0) {
                location.append('[').append(reference.getIndex()).append(']');
            }
        }
        return location.length() == 1 ? null : location.toString();
    }

    private static Throwable root(Throwable throwable) {
        Throwable root = throwable;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 20; depth++) {
            root = root.getCause();
        }
        return root;
    }

    /**
     * An upstream that failed, naming the network's reason (such as a refused connection) unless it reads as a library's text.
     */
    public static MockServerError upstreamFailed(String summary, Throwable throwable, String fix) {
        MockServerError.Builder error = MockServerError.error(ErrorKind.UPSTREAM_FAILED, summary).fix(fix);
        String reason = throwable == null ? null : root(throwable).getMessage();
        if (isOwnMessage(reason)) {
            error.problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, reason).location("upstream").build());
        }
        return error.build();
    }

    // MockServer's own wording for a check it made; a library's, which could name a class or quote a parser, is not
    private static boolean isOwnMessage(String message) {
        return message != null && !message.isBlank() && !LIBRARY_TEXT.matcher(message).find();
    }

    private static String describe(Class<?> type) {
        if (type == null) {
            return "a value of another type";
        }
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class || type == short.class || type == Short.class
            || type == byte.class || type == Byte.class || type == java.math.BigInteger.class) {
            return "an integer";
        }
        if (type == double.class || type == Double.class || type == float.class || type == Float.class || Number.class.isAssignableFrom(type)) {
            return "a number";
        }
        if (type == boolean.class || type == Boolean.class) {
            return "true or false";
        }
        if (CharSequence.class.isAssignableFrom(type) || type == char.class || type == Character.class) {
            return "a string";
        }
        if (type.isEnum()) {
            StringJoiner values = new StringJoiner(", ", "one of ", "");
            for (Object constant : type.getEnumConstants()) {
                values.add(String.valueOf(constant));
            }
            return values.toString();
        }
        if (type.isArray() || Collection.class.isAssignableFrom(type)) {
            return "an array";
        }
        return "an object";
    }

    private static String shown(Object value) {
        return value instanceof String ? quote((String) value) : String.valueOf(value);
    }

    private static String constantCase(String camelCase) {
        return camelCase.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
    }

    // Levenshtein distance, stopping once it cannot be below limit
    private static int editDistance(String a, String b, int limit) {
        if (Math.abs(a.length() - b.length()) >= limit) {
            return limit;
        }
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            int rowMinimum = current[0];
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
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
