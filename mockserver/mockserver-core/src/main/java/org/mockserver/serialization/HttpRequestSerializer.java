package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.model.HttpRequestDTO;
import org.mockserver.serialization.model.HttpRequestPrettyPrintedDTO;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaHttpRequestValidator;
import org.slf4j.event.Level;

import java.util.List;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaHttpRequestValidator.jsonSchemaHttpRequestValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class HttpRequestSerializer implements Serializer<HttpRequest> {
    public static final String INCORRECT_FORMAT = "incorrect request json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonArraySerializer jsonArraySerializer = new JsonArraySerializer();
    private JsonSchemaHttpRequestValidator httpRequestValidator;

    public HttpRequestSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    private JsonSchemaHttpRequestValidator getValidator() {
        if (httpRequestValidator == null) {
            httpRequestValidator = jsonSchemaHttpRequestValidator(mockServerLogger);
        }
        return httpRequestValidator;
    }

    public String serialize(HttpRequest httpRequest) {
        return serialize(false, httpRequest);
    }

    public String serialize(boolean prettyPrint, HttpRequest httpRequest) {
        try {
            if (prettyPrint) {
                return objectWriter.writeValueAsString(new HttpRequestPrettyPrintedDTO(httpRequest));
            } else {
                return objectWriter.writeValueAsString(new HttpRequestDTO(httpRequest));
            }
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequestIfPresent(httpRequest)
                    .setMessageFormat("exception while serializing HttpRequest to JSON with value:{}")
                    .setArguments(httpRequest)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing HttpRequest to JSON with value " + httpRequest, e);
        }
    }

    public String serialize(List<HttpRequest> httpRequests) {
        return serialize(false, httpRequests);
    }

    public String serialize(boolean prettyPrint, List<HttpRequest> httpRequests) {
        return serialize(prettyPrint, httpRequests.toArray(new HttpRequest[0]));
    }

    public String serialize(HttpRequest... httpRequests) {
        return serialize(false, httpRequests);
    }

    public String serialize(boolean prettyPrint, HttpRequest... httpRequests) {
        try {
            if (httpRequests != null && httpRequests.length > 0) {
                if (prettyPrint) {
                    HttpRequestPrettyPrintedDTO[] httpRequestTemplateObjects = new HttpRequestPrettyPrintedDTO[httpRequests.length];
                    for (int i = 0; i < httpRequests.length; i++) {
                        httpRequestTemplateObjects[i] = new HttpRequestPrettyPrintedDTO(httpRequests[i]);
                    }
                    return objectWriter.writeValueAsString(httpRequestTemplateObjects);
                } else {
                    HttpRequestDTO[] httpRequestDTOs = new HttpRequestDTO[httpRequests.length];
                    for (int i = 0; i < httpRequests.length; i++) {
                        httpRequestDTOs[i] = new HttpRequestDTO(httpRequests[i]);
                    }
                    return objectWriter.writeValueAsString(httpRequestDTOs);
                }
            } else {
                return "[]";
            }
        } catch (Exception e) {
            String description = SerializationFailure.describe(httpRequests, e);
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequests(LogEntry.nonNull(httpRequests))
                    .setMessageFormat("exception while serializing HttpRequest to JSON:{}")
                    .setArguments(description)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing HttpRequest to JSON (" + description + ")", e);
        }
    }

    public HttpRequest deserialize(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a request");
        }
        if (json.contains("\"httpRequest\"")) {
            try {
                JsonNode jsonNode = objectMapper.readTree(json);
                if (jsonNode.has("httpRequest")) {
                    json = jsonNode.get("httpRequest").toString();
                }
            } catch (JsonProcessingException notJson) {
                throw SerializedEntries.notJson(notJson);
            }
        }
        SchemaProblemReport report = getValidator().reportWithoutThrowing(json, SchemaProblems.SHOW_VALUES);
        if (!report.isValid()) {
            throw SerializedEntries.rejected(INCORRECT_FORMAT, report, json);
        }
        try {
            HttpRequestDTO dto = objectMapper.readValue(json, HttpRequestDTO.class);
            return dto != null ? dto.buildObject() : null;
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while parsing{}for HttpRequest " + throwable.getMessage())
                    .setArguments(json)
                    .setThrowable(throwable)
            );
            throw SerializedEntries.unreadable(INCORRECT_FORMAT, throwable, json);
        }
    }

    @Override
    public Class<HttpRequest> supportsType() {
        return HttpRequest.class;
    }

    public HttpRequest[] deserializeArray(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a request or array of requests");
        }
        List<String> entries = SerializedEntries.split(jsonArraySerializer, json);
        if (entries.isEmpty()) {
            throw SerializedEntries.emptyArray(INCORRECT_FORMAT, "a request or array of requests");
        }
        return SerializedEntries.each(entries, json.trim().startsWith("["), INCORRECT_FORMAT, this::deserialize).toArray(new HttpRequest[0]);
    }

}
