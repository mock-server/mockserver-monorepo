package org.mockserver.serialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.RequestDefinition;
import org.mockserver.serialization.model.HttpRequestPrettyPrintedDTO;
import org.mockserver.serialization.model.RequestDefinitionDTO;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaRequestDefinitionValidator;
import org.slf4j.event.Level;

import java.io.Writer;
import java.util.List;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaRequestDefinitionValidator.jsonSchemaRequestDefinitionValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class RequestDefinitionSerializer implements Serializer<RequestDefinition> {
    public static final String INCORRECT_FORMAT = "incorrect request matcher json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonArraySerializer jsonArraySerializer = new JsonArraySerializer();
    private JsonSchemaRequestDefinitionValidator requestDefinitionValidator;

    public RequestDefinitionSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    private JsonSchemaRequestDefinitionValidator getValidator() {
        if (requestDefinitionValidator == null) {
            requestDefinitionValidator = jsonSchemaRequestDefinitionValidator(mockServerLogger);
        }
        return requestDefinitionValidator;
    }

    public String serialize(RequestDefinition requestDefinition) {
        return serialize(false, requestDefinition);
    }

    public String serialize(boolean prettyPrint, RequestDefinition requestDefinition) {
        if (requestDefinition == null) {
            return "";
        }
        Object requestDefinitionDTO = toDTO(prettyPrint, requestDefinition);
        try {
            return objectWriter.writeValueAsString(requestDefinitionDTO);
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequestIfPresent(requestDefinition)
                    .setMessageFormat("exception while serializing RequestDefinition to JSON with value:{}")
                    .setArguments(requestDefinition)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing RequestDefinition to JSON with value " + requestDefinition, e);
        }
    }

    public String serialize(List<? extends RequestDefinition> requestDefinitions) {
        return serialize(false, requestDefinitions);
    }

    public String serialize(boolean prettyPrint, List<? extends RequestDefinition> requestDefinitions) {
        return serialize(prettyPrint, requestDefinitions.toArray(new RequestDefinition[0]));
    }

    public String serialize(RequestDefinition... requestDefinitions) {
        return serialize(false, requestDefinitions);
    }

    public String serialize(boolean prettyPrint, RequestDefinition... requestDefinitions) {
        try {
            if (requestDefinitions != null && requestDefinitions.length > 0) {
                return objectWriter.writeValueAsString(toDTOs(prettyPrint, requestDefinitions));
            } else {
                return "[]";
            }
        } catch (Exception e) {
            throw failure(requestDefinitions, e);
        }
    }

    /**
     * As {@link #serialize(List)}, writing the same text to {@code writer} rather than building it as one String.
     */
    public void serialize(List<? extends RequestDefinition> requestDefinitions, Writer writer) {
        write(objectWriter, false, requestDefinitions.toArray(new RequestDefinition[0]), writer);
    }

    private void write(ObjectWriter jsonWriter, boolean prettyPrint, RequestDefinition[] definitions, Writer writer) {
        try {
            if (definitions.length > 0) {
                jsonWriter.writeValue(writer, toDTOs(prettyPrint, definitions));
            } else {
                writer.write("[]");
            }
        } catch (Exception e) {
            throw failure(definitions, e);
        }
    }

    private static Object[] toDTOs(boolean prettyPrint, RequestDefinition[] requestDefinitions) {
        Object[] requestDefinitionDTOs = new Object[requestDefinitions.length];
        for (int i = 0; i < requestDefinitions.length; i++) {
            requestDefinitionDTOs[i] = toDTO(prettyPrint, requestDefinitions[i]);
        }
        return requestDefinitionDTOs;
    }

    private static Object toDTO(boolean prettyPrint, RequestDefinition requestDefinition) {
        if (prettyPrint && requestDefinition instanceof HttpRequest) {
            return new HttpRequestPrettyPrintedDTO((HttpRequest) requestDefinition);
        }
        return RequestDefinitionDTO.of(requestDefinition);
    }

    private RuntimeException failure(RequestDefinition[] requestDefinitions, Exception e) {
        String description = SerializationFailure.describe(requestDefinitions, e);
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setHttpRequests(LogEntry.nonNull(requestDefinitions))
                .setMessageFormat("exception while serializing RequestDefinition to JSON:{}")
                .setArguments(description)
                .setThrowable(e)
        );
        return new RuntimeException("Exception while serializing RequestDefinition to JSON (" + description + ")", e);
    }

    /**
     * Serialise recorded requests for retrieval via retrieveRecordedRequests. This is the only serialisation path
     * that emits the original wire bytes (base64 {@code rawBytes}) when they differ from the canonical JSON value,
     * so a JSON request body retrieved over the wire round-trips byte-for-byte (#2374). All other serialisation
     * (matcher/expectation serialisation, verification diagnostic logs) goes through {@link #serialize} and stays
     * clean, because the {@code emitRawBytes} attribute is scoped to this call only.
     */
    public String serializeRecordedRequests(boolean prettyPrint, List<? extends RequestDefinition> requestDefinitions) {
        RequestDefinition[] definitions = requestDefinitions.toArray(new RequestDefinition[0]);
        try {
            if (definitions.length > 0) {
                return objectWriter.withAttribute("emitRawBytes", Boolean.TRUE).writeValueAsString(toDTOs(prettyPrint, definitions));
            } else {
                return "[]";
            }
        } catch (Exception e) {
            throw failure(definitions, e);
        }
    }

    /**
     * As {@link #serializeRecordedRequests(boolean, List)}, writing the same text to {@code writer} rather than
     * building it as one String.
     */
    public void serializeRecordedRequests(boolean prettyPrint, List<? extends RequestDefinition> requestDefinitions, Writer writer) {
        write(objectWriter.withAttribute("emitRawBytes", Boolean.TRUE), prettyPrint, requestDefinitions.toArray(new RequestDefinition[0]), writer);
    }

    public RequestDefinition deserialize(String jsonRequestDefinition) {
        if (isBlank(jsonRequestDefinition)) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, INCORRECT_FORMAT)
                .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "a request matcher is required, but the body is empty").build())
                .build());
        } else {
            if (jsonRequestDefinition.contains("\"httpRequest\"") || jsonRequestDefinition.contains("\"openAPIDefinition\"")) {
                try {
                    JsonNode jsonNode = objectMapper.readTree(jsonRequestDefinition);
                    if (jsonNode.has("httpRequest")) {
                        jsonRequestDefinition = jsonNode.get("httpRequest").toString();
                    } else if (jsonNode.has("openAPIDefinition")) {
                        jsonRequestDefinition = jsonNode.get("openAPIDefinition").toString();
                    }
                } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
                    throw new MockServerErrorException(MockServerError.malformedJson(notJson));
                }
            }
            SchemaProblemReport report = getValidator().reportWithoutThrowing(jsonRequestDefinition, SchemaProblems.SHOW_VALUES);
            if (report.isValid()) {
                RequestDefinition requestDefinition = null;
                try {
                    RequestDefinitionDTO requestDefinitionDTO = objectMapper.readValue(jsonRequestDefinition, RequestDefinitionDTO.class);
                    if (requestDefinitionDTO != null) {
                        requestDefinition = requestDefinitionDTO.buildObject();
                    }
                } catch (Throwable throwable) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setMessageFormat("exception while parsing{}for RequestDefinition " + throwable.getMessage())
                            .setArguments(jsonRequestDefinition)
                            .setThrowable(throwable)
                    );
                    SchemaProblem refused = RejectedBodyProblems.refusedProblem(throwable);
                    throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, INCORRECT_FORMAT)
                        .problem(refused != null ? refused : SchemaProblem.problem(SchemaProblem.Kind.OTHER, "it could not be read" + ExpectationSerializer.rootCauseMessage(throwable)).build())
                        .build());
                }
                return requestDefinition;
            } else {
                throw new MockServerErrorException(MockServerError.rejected(ErrorKind.INVALID_REQUEST, INCORRECT_FORMAT, report, jsonRequestDefinition));
            }
        }
    }

    @Override
    public Class<RequestDefinition> supportsType() {
        return RequestDefinition.class;
    }

    public RequestDefinition[] deserializeArray(String jsonRequestDefinitions) {
        if (isBlank(jsonRequestDefinitions)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a request matcher or array of request matchers");
        }
        List<String> entries = SerializedEntries.split(jsonArraySerializer, jsonRequestDefinitions);
        if (entries.isEmpty()) {
            throw SerializedEntries.emptyArray(INCORRECT_FORMAT, "a request matcher or array of request matchers");
        }
        return SerializedEntries.each(entries, jsonRequestDefinitions.trim().startsWith("["), INCORRECT_FORMAT, this::deserialize).toArray(new RequestDefinition[0]);
    }

}
