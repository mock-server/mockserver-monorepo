package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.base.Joiner;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.mockserver.configuration.Configuration;
import org.mockserver.error.Credentials;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.serialization.model.ExpectationDTO;
import org.mockserver.validator.BoundedValidationErrors;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator;
import org.slf4j.event.Level;

import javax.annotation.Nullable;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator.jsonSchemaExpectationValidator;
import static org.slf4j.event.Level.DEBUG;
import static org.slf4j.event.Level.INFO;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class ExpectationSerializer implements Serializer<Expectation> {

    /**
     * The first words of every error for an expectation that is not valid.
     */
    public static final String INCORRECT_FORMAT = "incorrect expectation json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter;
    private ObjectWriter openTargetObjectWriter;
    private ObjectMapper objectMapper;
    private JsonArraySerializer jsonArraySerializer = new JsonArraySerializer();
    private JsonSchemaExpectationValidator expectationValidator;
    private OpenAPIExpectationSerializer openAPIExpectationSerializer;
    private final Configuration configuration;
    private static boolean printedECMA262Warning = false;

    public ExpectationSerializer(MockServerLogger mockServerLogger) {
        this(mockServerLogger, false);
    }

    public ExpectationSerializer(MockServerLogger mockServerLogger, boolean serialiseDefaultValues) {
        this(mockServerLogger, serialiseDefaultValues, null);
    }

    /**
     * @param configuration the running server's configuration, which applies to what parsing the spec of an OpenAPI
     *                      expectation fetches; null only where no server is running (a client), for the global properties
     */
    public ExpectationSerializer(MockServerLogger mockServerLogger, @Nullable Configuration configuration) {
        this(mockServerLogger, false, configuration);
    }

    public ExpectationSerializer(MockServerLogger mockServerLogger, boolean serialiseDefaultValues, @Nullable Configuration configuration) {
        this.mockServerLogger = mockServerLogger;
        this.configuration = configuration;
        this.openAPIExpectationSerializer = new OpenAPIExpectationSerializer(mockServerLogger, configuration);
        this.objectWriter = ObjectMapperFactory.createObjectMapper(true, serialiseDefaultValues);
        this.openTargetObjectWriter = objectWriter.without(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
        this.objectMapper = ObjectMapperFactory.createObjectMapper();
    }

    private JsonSchemaExpectationValidator getValidator() {
        if (expectationValidator == null) {
            if (!printedECMA262Warning) {
                try {
                    this.getClass().getClassLoader().loadClass("org.graalvm.polyglot.Context");
                    System.err.println("Loading JavaScript to validate ECMA262 regular expression in JsonSchema because java.util.regex package in Java does not match ECMA262");
                } catch (ClassNotFoundException ignore) {
                }
                printedECMA262Warning = true;
            }
            expectationValidator = jsonSchemaExpectationValidator(mockServerLogger);
        }
        return expectationValidator;
    }

    public String serialize(Expectation expectation) {
        if (expectation != null) {
            try {
                return objectWriter
                    .writeValueAsString(new ExpectationDTO(expectation));
            } catch (Exception e) {
                throw failure(expectation, e);
            }
        } else {
            return "";
        }
    }

    /**
     * As {@link #serialize(Expectation)}, writing the same text to {@code writer}, which is left open.
     */
    public void serialize(Expectation expectation, Writer writer) {
        if (expectation != null) {
            try {
                openTargetObjectWriter.writeValue(writer, new ExpectationDTO(expectation));
            } catch (Exception e) {
                throw failure(expectation, e);
            }
        }
    }

    private RuntimeException failure(Expectation expectation, Exception e) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setMessageFormat("exception while serializing expectation to JSON with value:{}")
                .setArguments(expectation)
                .setThrowable(e)
        );
        return new RuntimeException("Exception while serializing expectation to JSON with value " + expectation, e);
    }

    public String serialize(List<Expectation> expectations) {
        return serialize(expectations.toArray(new Expectation[0]));
    }

    public String serialize(Expectation... expectations) {
        try {
            if (expectations != null && expectations.length > 0) {
                return objectWriter
                    .writeValueAsString(toDTOs(expectations));
            } else {
                return "[]";
            }
        } catch (Exception e) {
            throw failure(expectations, e);
        }
    }

    /**
     * As {@link #serialize(List)}, writing the same text to {@code writer} rather than building it as one String.
     */
    public void serialize(List<Expectation> expectations, Writer writer) {
        Expectation[] array = expectations.toArray(new Expectation[0]);
        try {
            if (array.length > 0) {
                objectWriter.writeValue(writer, toDTOs(array));
            } else {
                writer.write("[]");
            }
        } catch (Exception e) {
            throw failure(array, e);
        }
    }

    private static ExpectationDTO[] toDTOs(Expectation[] expectations) {
        ExpectationDTO[] expectationDTOs = new ExpectationDTO[expectations.length];
        for (int i = 0; i < expectations.length; i++) {
            expectationDTOs[i] = new ExpectationDTO(expectations[i]);
        }
        return expectationDTOs;
    }

    private RuntimeException failure(Expectation[] expectations, Exception e) {
        String description = SerializationFailure.describe(expectations, e);
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setMessageFormat("exception while serializing expectation to JSON:{}")
                .setArguments(description)
                .setThrowable(e)
        );
        return new RuntimeException("Exception while serializing expectation to JSON (" + description + ")", e);
    }

    public Expectation deserialize(String jsonExpectation) {
        if (isBlank(jsonExpectation)) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT)
                .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "an expectation is required, but the body is empty").build())
                .build());
        } else {
            SchemaProblemReport report = getValidator().reportWithoutThrowing(jsonExpectation, SchemaProblems.SHOW_VALUES);
            if (report.isValid()) {
                Expectation expectation = null;
                try {
                    ExpectationDTO expectationDTO = objectMapper.readValue(jsonExpectation, ExpectationDTO.class);
                    if (expectationDTO != null) {
                        expectation = expectationDTO.buildObject();
                    }
                } catch (Throwable throwable) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setMessageFormat("exception while parsing{}for Expectation " + throwable.getMessage())
                            .setArguments(jsonExpectation)
                            .setThrowable(throwable)
                    );
                    throw RejectedBodyProblems.bindingFailure(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT, throwable, jsonExpectation);
                }
                return expectation;
            } else {
                throw new MockServerErrorException(MockServerError.rejected(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT, report, jsonExpectation));
            }
        }
    }

    // the innermost message says what is wrong, for example why a date-time matcher value is not valid; a library's
    // message, which can name its classes, is left out
    // as trim() would find it, without copying, as this runs for every expectation body
    private static char firstNonWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > ' ') {
                return text.charAt(i);
            }
        }
        return 0;
    }

    static String rootCauseMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return isBlank(root.getMessage()) || root instanceof JsonProcessingException || !(root instanceof IllegalArgumentException) ? "" : ", because " + root.getMessage();
    }

    // a problem of entry i of an array, located in the array: $.httpRequest becomes $[i].httpRequest
    private static SchemaProblem locatedInArray(SchemaProblem problem, int i) {
        String location = problem.getLocation();
        String pointer = problem.getPointer();
        return problem.toBuilder()
            .location(location == null ? "$[" + i + "]" : location.startsWith("$") ? "$[" + i + "]" + location.substring(1) : location)
            .pointer(pointer == null ? "/" + i : pointer.startsWith("/") || pointer.isEmpty() ? "/" + i + pointer : pointer)
            .build();
    }

    @Override
    public Class<Expectation> supportsType() {
        return Expectation.class;
    }

    public Expectation[] deserializeArray(String jsonExpectations, boolean allowEmpty) {
        return deserializeArray(jsonExpectations, allowEmpty, (s, expectation) -> expectation);
    }

    public Expectation[] deserializeArray(String jsonExpectations, boolean allowEmpty, BiFunction<String, List<Expectation>, List<Expectation>> expectationModifier) {
        return deserializeArray(jsonExpectations, allowEmpty, expectationModifier, null, null, null);
    }

    /**
     * The expectations of one array, and the namespace prefixes ({@code openapi:key=<specKey>:}) of its OpenAPI entries
     * that give a {@code specKey}, which the caller prunes to the new ids.
     */
    public record DeserializedExpectations(Expectation[] expectations, Set<String> callerNamespacePrefixes) {
    }

    /**
     * As {@link #deserializeArray(String, boolean)}, also returning the namespaces of the OpenAPI entries that give a
     * {@code specKey}.
     */
    public DeserializedExpectations deserializeArrayWithCallerNamespaces(String jsonExpectations, boolean allowEmpty) {
        Set<String> callerNamespacePrefixes = new LinkedHashSet<>();
        Expectation[] expectations = deserializeArray(jsonExpectations, allowEmpty, (s, expectation) -> expectation, null, null, callerNamespacePrefixes);
        return new DeserializedExpectations(expectations, callerNamespacePrefixes);
    }

    /**
     * @param importTotal the generated-example total its OpenAPI ({@code specUrlOrPayload}) entries share with
     *                    other arrays of the same request, or {@code null} for a total of this array's own
     */
    public Expectation[] deserializeArray(String jsonExpectations, boolean allowEmpty, @Nullable GenerationBudget importTotal) {
        return deserializeArray(jsonExpectations, allowEmpty, (s, expectation) -> expectation, null, importTotal, null);
    }

    /**
     * Like {@link #deserializeArray(String, boolean, BiFunction)}, except that an entry which fails validation is
     * left out and passed to {@code invalidEntryHandler} (as a description naming the entry, and the validation
     * errors) instead of failing the whole array. For loading expectation files, where one bad entry should not
     * cost the rest; the control-plane API stays strict.
     */
    public Expectation[] deserializeArrayDroppingInvalidEntries(String jsonExpectations, BiFunction<String, List<Expectation>, List<Expectation>> expectationModifier, BiConsumer<String, String> invalidEntryHandler) {
        return deserializeArray(jsonExpectations, true, expectationModifier, invalidEntryHandler, null, null);
    }

    /**
     * As {@link #deserializeArrayDroppingInvalidEntries(String, BiFunction, BiConsumer)}, adding to
     * {@code callerNamespacePrefixes} the namespace of each OpenAPI entry that gives a {@code specKey}.
     */
    public Expectation[] deserializeArrayDroppingInvalidEntries(String jsonExpectations, BiFunction<String, List<Expectation>, List<Expectation>> expectationModifier, BiConsumer<String, String> invalidEntryHandler, Set<String> callerNamespacePrefixes) {
        return deserializeArray(jsonExpectations, true, expectationModifier, invalidEntryHandler, null, callerNamespacePrefixes);
    }

    /**
     * Names an entry of an expectation array for a log message: its position, and its id and request path when
     * it has them.
     */
    static String describeEntry(JsonNode entry, int index, int count) {
        StringBuilder description = new StringBuilder("expectation ").append(index + 1).append(" of ").append(count);
        JsonNode id = entry.get("id");
        if (id != null && id.isTextual()) {
            description.append(" (id \"").append(id.asText()).append("\")");
        }
        JsonNode httpRequest = entry.get("httpRequest");
        JsonNode path = httpRequest != null ? httpRequest.get("path") : null;
        if (path != null && path.isValueNode()) {
            description.append(" for path \"").append(path.asText()).append("\"");
        }
        return description.toString();
    }

    /**
     * @param callerNamespacePrefixes receives the namespace of each OpenAPI entry that gives a {@code specKey}, or
     *                                {@code null}; either way a {@code specKey} given to two entries fails that entry
     */
    private Expectation[] deserializeArray(String jsonExpectations, boolean allowEmpty, BiFunction<String, List<Expectation>, List<Expectation>> expectationModifier, @Nullable BiConsumer<String, String> invalidEntryHandler, @Nullable GenerationBudget importTotal, @Nullable Set<String> callerNamespacePrefixes) {
        List<Expectation> expectations = new ArrayList<>();
        Set<String> seenCallerNamespacePrefixes = callerNamespacePrefixes != null ? callerNamespacePrefixes : new LinkedHashSet<>();
        // every OpenAPI entry of the array shares one generated-example total; created only when one is present
        GenerationBudget sharedImportTotal = importTotal;
        boolean importTotalExceeded = false;
        if (isBlank(jsonExpectations)) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT)
                .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "an expectation or expectation array is required, but the body is empty").build())
                .build());
        } else {
            BoundedValidationErrors.Budget validationErrorsBudget = new BoundedValidationErrors.Budget();
            BoundedValidationErrors validationErrorsList = new BoundedValidationErrors(validationErrorsBudget);
            // each entry's problems, located in the whole body, while every entry that fails has them
            List<SchemaProblem> problems = new ArrayList<>();
            long problemsNotShown = 0;
            boolean allStructured = true;
            int entriesNotChecked = 0;
            List<JsonNode> jsonExpectationList;
            try {
                jsonExpectationList = jsonArraySerializer.splitJSONArrayToJSONNodes(jsonExpectations);
            } catch (IllegalArgumentException notJson) {
                if (notJson.getCause() instanceof JsonProcessingException) {
                    throw new MockServerErrorException(MockServerError.malformedJson((JsonProcessingException) notJson.getCause()));
                }
                throw notJson;
            }
            boolean array = firstNonWhitespace(jsonExpectations) == '[';
            if (!jsonExpectationList.isEmpty()) {
                for (int i = 0; i < jsonExpectationList.size(); i++) {
                    if (validationErrorsList.isFull()) {
                        // the request already fails, so the remaining entries are only counted
                        validationErrorsList.notChecked(jsonExpectationList.size() - i);
                        entriesNotChecked = jsonExpectationList.size() - i;
                        break;
                    }
                    String jsonExpectation = JsonPrettyPrinter.prettyPrint(jsonExpectationList.get(i));
                    if (jsonExpectationList.size() > 100) {
                        if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(DEBUG)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setLogLevel(DEBUG)
                                    .setMessageFormat("processing JSON expectation " + (i + 1) + " of " + jsonExpectationList.size() + ":{}")
                                    .setArguments(jsonExpectation)
                            );
                        } else if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(INFO)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setLogLevel(INFO)
                                    .setMessageFormat("processing JSON expectation " + (i + 1) + " of " + jsonExpectationList.size())
                            );
                        }
                    }
                    try {
                        if (jsonExpectationList.get(i).has("specUrlOrPayload")) {
                            if (importTotalExceeded) {
                                // the request already fails with the shared total's error, once
                                continue;
                            }
                            if (sharedImportTotal == null) {
                                sharedImportTotal = GenerationBudget.newImportTotal(configuration);
                            }
                            List<Expectation> openAPIExpectations = openAPIExpectationSerializer.deserializeToExpectations(jsonExpectation, sharedImportTotal);
                            JsonNode specKey = jsonExpectationList.get(i).get("specKey");
                            // validated by deserializeToExpectations, so a textual key here is a valid one
                            if (specKey != null && specKey.isTextual() && !seenCallerNamespacePrefixes.add(OpenApiSyncPlanner.callerNamespacePrefix(specKey.asText()))) {
                                throw new IllegalArgumentException(OpenApiSyncPlanner.duplicateCallerSpecKeyMessage(specKey.asText()));
                            }
                            expectations.addAll(expectationModifier.apply(jsonExpectation, openAPIExpectations));
                        } else {
                            expectations.addAll(expectationModifier.apply(jsonExpectation, Collections.singletonList(deserialize(jsonExpectation))));
                        }
                    } catch (IllegalArgumentException iae) {
                        if (invalidEntryHandler != null) {
                            invalidEntryHandler.accept(describeEntry(jsonExpectationList.get(i), i, jsonExpectationList.size()), validationErrorsBudget.keep(iae.getMessage()));
                        } else {
                            if (allStructured && iae instanceof MockServerErrorException && ((MockServerErrorException) iae).getError().getKind() == ErrorKind.INVALID_EXPECTATION) {
                                MockServerError entryError = ((MockServerErrorException) iae).getError();
                                for (SchemaProblem problem : entryError.getProblems()) {
                                    problems.add(array ? locatedInArray(problem, i) : problem);
                                }
                                problemsNotShown += entryError.getProblemsNotShown();
                            } else {
                                allStructured = false;
                            }
                            validationErrorsList.add(iae.getMessage());
                            if (iae instanceof GeneratedExampleTooLargeException tooLarge && tooLarge.isImportTotalExceeded()) {
                                importTotalExceeded = true;
                            }
                        }
                    }
                }
                if (!validationErrorsList.isEmpty()) {
                    if (allStructured) {
                        MockServerError.Builder error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT)
                            .problems(problems)
                            .problemsNotShown(problemsNotShown)
                            .credentials(Credentials.in(jsonExpectations));
                        if (entriesNotChecked > 0) {
                            error.fix(ErrorKind.INVALID_EXPECTATION.fix(problems.size() + problemsNotShown) + "; " + validationErrorsList.notCheckedText());
                        }
                        throw new MockServerErrorException(error.build());
                    }
                    if (validationErrorsList.size() > 1) {
                        throw new IllegalArgumentException(("[" + NEW_LINE + Joiner.on("," + NEW_LINE + NEW_LINE).join(validationErrorsList)).replaceAll(NEW_LINE, NEW_LINE + "  ") + NEW_LINE + "]");
                    } else {
                        throw new IllegalArgumentException(validationErrorsList.get(0));
                    }
                }
            } else if (!allowEmpty) {
                throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_EXPECTATION, INCORRECT_FORMAT)
                    .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "an expectation or array of expectations is required, but the array is empty").build())
                    .build());
            }
        }
        return expectations.toArray(new Expectation[0]);
    }

}
