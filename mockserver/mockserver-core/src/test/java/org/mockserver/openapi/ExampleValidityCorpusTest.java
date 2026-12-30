package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.OpenAPIDefinition;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;

/**
 * Generates the example request and response of every operation of every OpenAPI spec in the repository, the way
 * {@link OpenAPIConverter#buildExampleRequests} and {@link OpenAPIConverter#buildExpectations} do on import, and
 * checks each one with {@link OpenAPIRequestValidator} and {@link OpenAPIResponseValidator} against its own spec. A
 * response with no body where the spec declares one counts as invalid, because the validator accepts a blank body.
 * <p>
 * The examples known to be invalid are listed, each with the cause that makes it invalid, in
 * {@code ExampleValidityCorpusTest.ledger} next to this test. The test fails on an invalid example the ledger does not
 * list, and on a ledger entry whose example is now valid, so the ledger can only shrink. When it fails it writes the
 * ledger it would accept to {@code target/example-validity/actual.ledger}.
 * <p>
 * A listed example is only checked for still being invalid: a new error in it goes unnoticed, unless the entry carries
 * a fingerprint of its errors, which every cause that {@link Cause#fingerprinted} must. A fingerprint is each error's
 * location and schema keyword, so a new error, or a {@code minLength} error that becomes a {@code maxLength} one, fails
 * the test, while a reworded validator message or a different number does not (see {@link #fingerprint}). That assumes
 * the English locale the surefire argLine sets, and the test fails fast in any other.
 * <p>
 * Set {@code -Dmockserver.exampleValidityCorpus.dump=<file>} to write every generated example to a file, for a
 * before-and-after comparison of a generator change.
 */
public class ExampleValidityCorpusTest {

    private static final Path REPOSITORY_ROOT = Paths.get("../..");
    private static final Path LEDGER = Paths.get("src/test/resources/org/mockserver/openapi/ExampleValidityCorpusTest.ledger");
    private static final Path ACTUAL_LEDGER = Paths.get("target/example-validity/actual.ledger");
    private static final String DUMP_PROPERTY = "mockserver.exampleValidityCorpus.dump";
    private static final List<String> CORPUS_ROOTS = List.of("mockserver", "examples", "test-fixtures");
    private static final Pattern SPEC_FILE = Pattern.compile(".*/src/(test|main)/resources/.*\\.(ya?ml|json)|examples/.*\\.(ya?ml|json)|test-fixtures/.*\\.(ya?ml|json)");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new YAMLMapper();
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("node_modules", "target", ".git", "build", "dist");
    private static final int MINIMUM_SPECS = 30;
    private static final String MESSAGE_BUNDLE = "jsv-messages.properties";
    private static final Set<String> TYPE_KEYWORDS = Set.of("type", "unionType");
    private static final List<MessageTemplate> MESSAGE_TEMPLATES = messageTemplates();
    /** the phrases MockServer's schema problems start with, with their keyword */
    private static final Map<String, String> MOCKSERVER_REWORDINGS = Map.of(
        "required field is missing", "required",
        "field is not allowed, the schema does not allow additional properties", "additionalProperties",
        "field is not allowed, the schema does not allow unevaluated properties", "unevaluatedProperties",
        "must match exactly one of ", "oneOf",
        "must match at least one of ", "anyOf",
        "expected one of ", "enum"
    );
    /** a type problem, such as {@code expected an integer, found "abc"}, kept as the type found and the one expected */
    private static final Pattern MOCKSERVER_TYPE = Pattern.compile("expected (?:an? )?([a-z]+(?:(?:, | or )(?:an? )?[a-z]+)*), found (.*?)(?: \\((?:anyOf |oneOf )?alternative \\d+(?: of \\d+)?\\))?");
    /** one schema problem as the OpenAPI validators report it: where, the location below it unless the root, the message */
    private static final Pattern LOCATED_SCHEMA_ERROR = Pattern.compile("((?:request|response) body|response header '[^']*'|(?:path|query|header|cookie) parameter '[^']*')(?: (\\$.*?))?: (.*)", Pattern.DOTALL);
    private static final MockServerLogger LOGGER = new MockServerLogger(ExampleValidityCorpusTest.class);
    /** the validators log each exception they report, with its stack trace, and the test checks the reported error instead */
    private static final MockServerLogger QUIET_LOGGER = new MockServerLogger(Configuration.configuration(), ExampleValidityCorpusTest.class) {
        @Override
        public void logEvent(LogEntry logEntry) {
        }
    };
    private static final String LEDGER_HEADER = "# Generated examples that are invalid against their own spec; see ExampleValidityCorpusTest, whose Cause enum\n"
        + "# explains each cause. Fields, tab-separated: causes (comma-separated), spec, mode, part, operationId and, for\n"
        + "# the causes that need one, a fingerprint of the errors.\n";

    enum Mode {
        DEFAULT(false),
        REALISTIC(true);

        private final boolean realisticValues;

        Mode(boolean realisticValues) {
            this.realisticValues = realisticValues;
        }

        Configuration configuration() {
            return Configuration.configuration().generateRealisticExampleValues(realisticValues);
        }
    }

    enum Part {
        IMPORT,
        REQUEST,
        RESPONSE
    }

    /**
     * Why a generated example is invalid against its own spec, and which unit of the coverage programme removes it.
     * A cause whose errors are schema-validation messages without generated values has its entries fingerprinted.
     */
    enum Cause {
        /** D U5 (D-07): the validator parses an XML, text or other non-JSON body as JSON */
        VALIDATOR_NON_JSON_BODY(false),
        /** D U5 (D-07): the validator cannot resolve a $ref the parser left in a recursive schema */
        VALIDATOR_UNRESOLVED_REF(false),
        /** D U5 (D-12): the validator requires a required readOnly property in a request, or writeOnly in a response */
        VALIDATOR_READ_WRITE_ONLY(true),
        /** D U7 (D-11): a generated string breaks minLength, maxLength or pattern */
        CONSTRAINT_STRING(true),
        /** D U7 (D-11): a generated string breaks its format */
        CONSTRAINT_FORMAT(true),
        /** D U7 (D-11): a generated number breaks minimum, maximum or multipleOf */
        CONSTRAINT_NUMBER(true),
        /** D U7 (D-11): a generated array breaks minItems, maxItems or uniqueItems */
        CONSTRAINT_ARRAY(true),
        /** D U7 (D-11): a generated object breaks minProperties or maxProperties */
        CONSTRAINT_OBJECT(true),
        /** the spec declares a response body, but its schema gives none; a JSON body of only an object gets the smallest valid object */
        RESPONSE_BODY_MISSING(true),
        /** no unit queued: a oneOf member with required and another keyword, such as not, so the required-only fallback leaves it */
        COMBINATOR_MEMBER_NOT_REQUIRED_ONLY(true),
        /** the spec's own example is invalid: an example $ref that cannot be resolved becomes null */
        SPEC_EXAMPLE_INVALID(true),
        /** not yet classified; replace with a cause before committing */
        UNCLASSIFIED(false);

        final boolean fingerprinted;

        Cause(boolean fingerprinted) {
            this.fingerprinted = fingerprinted;
        }
    }

    record Key(String spec, Mode mode, Part part, String operationId) implements Comparable<Key> {
        @Override
        public int compareTo(Key other) {
            return Comparator.comparing(Key::spec).thenComparing(Key::mode).thenComparing(Key::part).thenComparing(Key::operationId).compare(this, other);
        }

        @Override
        public String toString() {
            return spec + "\t" + mode.name().toLowerCase(Locale.ROOT) + "\t" + part.name().toLowerCase(Locale.ROOT) + "\t" + operationId;
        }
    }

    record Entry(Set<Cause> causes, String fingerprint) {
        boolean needsFingerprint() {
            return causes.stream().anyMatch(cause -> cause.fingerprinted);
        }
    }

    record Spec(String name, String payload) {
    }

    @Test
    public void everyGeneratedExampleIsValidAgainstItsOwnSpecOrIsInTheLedger() throws IOException {
        if (!"en".equals(Locale.getDefault().getLanguage())) {
            throw new IllegalStateException("this test needs an English default locale, which the surefire argLine sets with -Duser.language=en,"
                + " because the ledger's fingerprints are read from the validator's English messages; the default locale is " + Locale.getDefault());
        }
        List<Spec> corpus = corpus();
        assertThat("the corpus of OpenAPI specs under " + REPOSITORY_ROOT.toAbsolutePath().normalize(), corpus.size(), greaterThanOrEqualTo(MINIMUM_SPECS));

        Map<Key, List<String>> invalid = new TreeMap<>();
        StringBuilder dump = System.getProperty(DUMP_PROPERTY) != null ? new StringBuilder() : null;
        for (Spec spec : corpus) {
            for (Mode mode : Mode.values()) {
                check(spec, mode, invalid, dump);
            }
        }
        if (dump != null) {
            Path dumpFile = Paths.get(System.getProperty(DUMP_PROPERTY));
            Files.createDirectories(dumpFile.toAbsolutePath().getParent());
            Files.writeString(dumpFile, dump);
        }

        Map<Key, Entry> ledger = readLedger();
        Set<String> specNames = corpus.stream().map(Spec::name).collect(Collectors.toSet());
        List<String> problems = new ArrayList<>();
        for (Map.Entry<Key, List<String>> entry : invalid.entrySet()) {
            if (!ledger.containsKey(entry.getKey())) {
                problems.add("NEW invalid example " + entry.getKey() + "\n      " + entry.getValue().stream().map(ExampleValidityCorpusTest::oneLine).collect(Collectors.joining("\n      ")));
            }
        }
        for (Map.Entry<Key, Entry> entry : ledger.entrySet()) {
            Key key = entry.getKey();
            Entry listed = entry.getValue();
            if (!specNames.contains(key.spec())) {
                problems.add("STALE ledger entry " + key + ": no such spec in the corpus");
            } else if (!invalid.containsKey(key)) {
                problems.add("STALE ledger entry " + key + ": the example is now valid, remove it from the ledger");
            } else if (listed.causes().contains(Cause.UNCLASSIFIED)) {
                problems.add("UNCLASSIFIED ledger entry " + key + ": give it a cause");
            } else if (listed.fingerprint() == null && listed.needsFingerprint()) {
                problems.add("UNFINGERPRINTED ledger entry " + key + ": its cause needs the fingerprint " + fingerprint(invalid.get(key)));
            } else if (listed.fingerprint() != null && !listed.fingerprint().equals(fingerprint(invalid.get(key)))) {
                problems.add("CHANGED errors for ledger entry " + key + "\n      listed: " + listed.fingerprint() + "\n      now:    " + fingerprint(invalid.get(key)));
            }
        }
        if (!problems.isEmpty()) {
            writeActualLedger(invalid, ledger);
            throw new AssertionError(problems.size() + " difference(s) between the generated examples and " + LEDGER
                + " (the ledger that would pass is in " + ACTUAL_LEDGER.toAbsolutePath().normalize() + "):\n  " + String.join("\n  ", problems));
        }
    }

    private static void check(Spec spec, Mode mode, Map<Key, List<String>> invalid, StringBuilder dump) {
        Configuration configuration = mode.configuration();
        OpenAPIConverter converter = new OpenAPIConverter(LOGGER, configuration);
        OpenAPI openAPI;
        Map<String, HttpRequest> requests;
        Map<String, HttpResponse> responses = new LinkedHashMap<>();
        try {
            openAPI = OpenAPIParser.buildOpenAPI(spec.payload(), LOGGER, configuration);
            requests = converter.buildExampleRequests(spec.payload());
            for (Expectation expectation : converter.buildExpectations(spec.payload(), null)) {
                responses.putIfAbsent(((OpenAPIDefinition) expectation.getHttpRequest()).getOperationId(), expectation.getHttpResponse());
            }
        } catch (RuntimeException importFailed) {
            invalid.put(new Key(spec.name(), mode, Part.IMPORT, "-"), List.of(String.valueOf(importFailed.getMessage())));
            return;
        }

        for (Pair<String, Pair<String, Operation>> pathAndOperation : operations(openAPI)) {
            String pathTemplate = pathAndOperation.getLeft();
            Operation operation = pathAndOperation.getRight().getRight();
            String operationId = operation.getOperationId();
            HttpRequest request = requests.get(operationId);
            HttpResponse response = responses.get(operationId);
            if (dump != null) {
                dump.append("### ").append(spec.name()).append(' ').append(mode).append(' ').append(operationId).append('\n')
                    .append(request).append('\n').append(response).append('\n');
            }

            List<String> requestErrors = request == null
                ? List.of("no example request was generated for " + pathAndOperation.getRight().getLeft() + " " + pathTemplate)
                : OpenAPIRequestValidator.validate(spec.payload(), request, QUIET_LOGGER, pathTemplate.startsWith("/webhook:") ? null : pathTemplate, configuration);
            if (!requestErrors.isEmpty()) {
                invalid.put(new Key(spec.name(), mode, Part.REQUEST, operationId), requestErrors);
            }

            List<String> responseErrors = new ArrayList<>();
            if (response == null) {
                responseErrors.add("no expectation was generated");
            } else {
                responseErrors.addAll(OpenAPIResponseValidator.validate(spec.payload(), operationId, response, QUIET_LOGGER, configuration));
                if (isBlank(response.getBodyAsString()) && declaresResponseBody(operation, response)) {
                    responseErrors.add("the spec declares a response body for status " + statusCode(response) + " but the example has none");
                }
            }
            if (!responseErrors.isEmpty()) {
                invalid.put(new Key(spec.name(), mode, Part.RESPONSE, operationId), responseErrors);
            }
        }
    }

    private static int statusCode(HttpResponse response) {
        return response.getStatusCode() != null ? response.getStatusCode() : 200;
    }

    /**
     * Whether the response the validator picks for this status (exact, then range such as {@code 2XX}, then
     * {@code default}) has a media type with a schema or an example.
     */
    private static boolean declaresResponseBody(Operation operation, HttpResponse response) {
        if (operation.getResponses() == null) {
            return false;
        }
        String status = String.valueOf(statusCode(response));
        ApiResponse apiResponse = operation.getResponses().get(status);
        if (apiResponse == null) {
            apiResponse = operation.getResponses().entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(status.charAt(0) + "XX"))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(operation.getResponses().get("default"));
        }
        if (apiResponse == null || apiResponse.getContent() == null) {
            return false;
        }
        for (MediaType mediaType : apiResponse.getContent().values()) {
            if (mediaType != null && (mediaType.getSchema() != null || mediaType.getExample() != null || (mediaType.getExamples() != null && !mediaType.getExamples().isEmpty()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Each operation with its path template: the paths, then the webhooks under the {@code /webhook:<name>}
     * pseudo-path {@link OpenAPIRequestValidator} matches them by.
     */
    private static List<Pair<String, Pair<String, Operation>>> operations(OpenAPI openAPI) {
        List<Pair<String, Pair<String, Operation>>> operations = new ArrayList<>();
        if (openAPI.getPaths() != null) {
            for (Map.Entry<String, PathItem> entry : openAPI.getPaths().entrySet()) {
                OpenAPIParser.mapOperations(entry.getValue()).forEach(operation -> operations.add(Pair.of(entry.getKey(), operation)));
            }
        }
        if (openAPI.getWebhooks() != null) {
            for (Map.Entry<String, PathItem> entry : openAPI.getWebhooks().entrySet()) {
                OpenAPIParser.mapOperations(entry.getValue()).forEach(operation -> operations.add(Pair.of("/webhook:" + entry.getKey(), operation)));
            }
        }
        return operations;
    }

    /**
     * Every OpenAPI document under the module resources, {@code examples} and {@code test-fixtures}, one per distinct
     * content, plus MockServer's own spec with its remote meta-schema refs made local (see {@link MockServerOwnSpec}).
     * A document with any other {@code $ref} that is not local fails the test, so the test never fetches anything.
     */
    private static List<Spec> corpus() throws IOException {
        Map<String, Spec> byContent = new LinkedHashMap<>();
        Path ownSpec = REPOSITORY_ROOT.resolve("mockserver/mockserver-core/src/main/resources").resolve(MockServerOwnSpec.EMBEDDED_SPEC).normalize();
        for (Path file : specFiles()) {
            String name = REPOSITORY_ROOT.normalize().relativize(file.normalize()).toString().replace('\\', '/');
            String payload = file.equals(ownSpec) ? MockServerOwnSpec.hermeticSpec() : Files.readString(file, StandardCharsets.UTF_8);
            JsonNode root = openAPIDocument(file, payload);
            if (root != null) {
                Optional<String> nonLocalRef = root.findValues("$ref").stream().filter(JsonNode::isTextual).map(JsonNode::asText).filter(ref -> !ref.startsWith("#")).findFirst();
                if (nonLocalRef.isPresent()) {
                    throw new IllegalStateException(name + " has the $ref " + nonLocalRef.get() + ", which is not local, so generating its examples would fetch it; make the ref local or leave the spec out of the corpus");
                }
                byContent.putIfAbsent(payload, new Spec(name, payload));
            }
        }
        return new ArrayList<>(byContent.values());
    }

    /**
     * @return the parsed document when its top level has an {@code openapi} or {@code swagger} key, else {@code null}
     */
    private static JsonNode openAPIDocument(Path file, String payload) {
        JsonNode root;
        try {
            root = (file.toString().endsWith(".json") ? JSON : YAML).readTree(payload);
        } catch (IOException notJsonOrYaml) {
            return null;
        }
        return root != null && root.isObject() && (root.has("openapi") || root.has("swagger")) ? root : null;
    }

    private static List<Path> specFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (String root : CORPUS_ROOTS) {
            Path directory = REPOSITORY_ROOT.resolve(root);
            if (!Files.isDirectory(directory)) {
                throw new IllegalStateException("expected the corpus directory " + directory.toAbsolutePath().normalize());
            }
            try (Stream<Path> walk = Files.walk(directory)) {
                walk
                    .filter(Files::isRegularFile)
                    .filter(path -> {
                        Path relative = REPOSITORY_ROOT.relativize(path);
                        for (Path segment : relative) {
                            if (SKIPPED_DIRECTORIES.contains(segment.toString())) {
                                return false;
                            }
                        }
                        return SPEC_FILE.matcher(relative.toString().replace('\\', '/')).matches();
                    })
                    .forEach(files::add);
            }
        }
        files.sort(Comparator.comparing(path -> REPOSITORY_ROOT.relativize(path).toString()));
        return files;
    }

    /**
     * Each error as its context, location and keyword, such as {@code response body $.name minLength}, sorted and
     * joined; a {@code type} error also keeps the type found and the one expected, such as {@code type string->integer}.
     * The keyword is found by matching the message against the validator's English message templates and MockServer's
     * rewordings of them, so the fingerprint survives a reworded message or a changed number, in the English locale the
     * surefire argLine sets. A message that matches none is kept with its digits masked.
     */
    static String fingerprint(List<String> errors) {
        SortedSet<String> parts = new TreeSet<>();
        for (String error : errors) {
            Matcher located = LOCATED_SCHEMA_ERROR.matcher(error);
            if (located.matches()) {
                String location = located.group(2) == null ? "$" : located.group(2).replaceAll("\\[\\d+]", "[#]");
                parts.add(located.group(1).replaceAll("\\d+", "#") + " " + location + " " + keyword(located.group(3)));
                continue;
            }
            String[] lines = error.split("\\R");
            String context = lines[0].contains(" validation error") ? lines[0].substring(0, lines[0].indexOf(" validation error")).trim() : lines[0].trim();
            boolean items = false;
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.startsWith("- ")) {
                    String item = line.substring(2).trim();
                    int separator = item.indexOf(": ");
                    String location = separator > 0 ? item.substring(0, separator).replaceAll("\\[\\d+]", "[#]") : "";
                    String message = separator > 0 ? item.substring(separator + 2) : item;
                    parts.add(context.replaceAll("\\d+", "#") + " " + location + " " + keyword(message));
                    items = true;
                }
            }
            if (!items) {
                parts.add(context.replaceAll("\\d+", "#"));
            }
        }
        return String.join("; ", parts);
    }

    private static String keyword(String message) {
        for (Map.Entry<String, String> rewording : MOCKSERVER_REWORDINGS.entrySet()) {
            if (message.startsWith(rewording.getKey())) {
                return rewording.getValue();
            }
        }
        Matcher type = MOCKSERVER_TYPE.matcher(message);
        if (type.matches()) {
            return "type " + foundType(type.group(2)) + "->" + type.group(1).replaceAll("(^|, | or )an? ", "$1").replace(", ", ",").replace(" or ", ",");
        }
        return MESSAGE_TEMPLATES.stream()
            .filter(template -> template.pattern().matcher(message).matches())
            .max(Comparator.comparingInt(MessageTemplate::literalLength).thenComparing(MessageTemplate::keyword, Comparator.reverseOrder()))
            .map(template -> template.describe(message))
            .orElse("unmatched: " + message.replaceAll("\\d+", "#"));
    }

    private static String foundType(String found) {
        if (found.equals("null") || found.equals("true") || found.equals("false")) {
            return found.equals("null") ? "null" : "boolean";
        }
        if (found.equals("an object")) {
            return "object";
        }
        if (found.startsWith("an array")) {
            return "array";
        }
        if (found.startsWith("\"") || found.startsWith("a string") || found.equals("a redacted value")) {
            return "string";
        }
        return found.matches("-?\\d+") ? "integer" : "number";
    }

    record MessageTemplate(String keyword, Pattern pattern, int literalLength) {
        String describe(String message) {
            if (TYPE_KEYWORDS.contains(keyword)) {
                Matcher matcher = pattern.matcher(message);
                if (matcher.matches() && matcher.groupCount() == 2) {
                    return keyword + " " + matcher.group(1).trim() + "->" + matcher.group(2).trim();
                }
            }
            return keyword;
        }
    }

    /**
     * The templates of the validator's default, English, {@code jsv-messages.properties}, as patterns with each
     * {@code {n}} argument captured.
     */
    private static List<MessageTemplate> messageTemplates() {
        Properties properties = new Properties();
        try (InputStream bundle = ExampleValidityCorpusTest.class.getClassLoader().getResourceAsStream(MESSAGE_BUNDLE)) {
            if (bundle == null) {
                throw new IllegalStateException("expected the validator's " + MESSAGE_BUNDLE + " on the test classpath");
            }
            properties.load(bundle);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<MessageTemplate> templates = new ArrayList<>();
        properties.forEach((key, value) -> {
            String[] literals = value.toString().replace("''", "'").split("\\{\\d+}", -1);
            int literalLength = Arrays.stream(literals).mapToInt(literal -> literal.trim().length()).sum();
            String regex = Arrays.stream(literals).map(Pattern::quote).collect(Collectors.joining("(.*)"));
            templates.add(new MessageTemplate(key.toString(), Pattern.compile(regex, Pattern.DOTALL), literalLength));
        });
        if (templates.isEmpty()) {
            throw new IllegalStateException("found no message templates in " + MESSAGE_BUNDLE);
        }
        return templates;
    }

    private static Map<Key, Entry> readLedger() throws IOException {
        Map<Key, Entry> ledger = new TreeMap<>();
        List<String> lines = Files.readAllLines(LEDGER, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber <= lines.size(); lineNumber++) {
            String line = lines.get(lineNumber - 1);
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] fields = line.split("\t", 6);
            if (fields.length < 5) {
                throw new IllegalStateException(LEDGER + ":" + lineNumber + " needs tab-separated fields: causes, spec, mode, part, operationId and an optional fingerprint");
            }
            Key key = new Key(fields[1], Mode.valueOf(fields[2].toUpperCase(Locale.ROOT)), Part.valueOf(fields[3].toUpperCase(Locale.ROOT)), fields[4]);
            Set<Cause> causes = Arrays.stream(fields[0].split(",")).map(Cause::valueOf).collect(Collectors.toCollection(() -> EnumSet.noneOf(Cause.class)));
            if (ledger.put(key, new Entry(causes, fields.length == 6 ? fields[5] : null)) != null) {
                throw new IllegalStateException(LEDGER + ":" + lineNumber + " repeats " + key);
            }
        }
        return ledger;
    }

    private static void writeActualLedger(Map<Key, List<String>> invalid, Map<Key, Entry> ledger) {
        StringBuilder actual = new StringBuilder(LEDGER_HEADER);
        invalid.forEach((key, errors) -> {
            Entry listed = ledger.getOrDefault(key, new Entry(EnumSet.of(Cause.UNCLASSIFIED), null));
            actual.append(listed.causes().stream().map(Cause::name).collect(Collectors.joining(","))).append('\t').append(key);
            if (listed.needsFingerprint() || listed.causes().contains(Cause.UNCLASSIFIED)) {
                actual.append('\t').append(fingerprint(errors));
            }
            actual.append('\n');
        });
        try {
            Files.createDirectories(ACTUAL_LEDGER.getParent());
            Files.writeString(ACTUAL_LEDGER, actual);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String oneLine(String error) {
        return error.replaceAll("\\s*\\R\\s*", " ");
    }
}
