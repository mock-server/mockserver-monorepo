package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaHttpResponseValidator;
import org.slf4j.event.Level;

import java.util.List;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaHttpResponseValidator.jsonSchemaHttpResponseValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class HttpResponseSerializer implements Serializer<HttpResponse> {
    public static final String INCORRECT_FORMAT = "incorrect response json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonArraySerializer jsonArraySerializer = new JsonArraySerializer();
    private JsonSchemaHttpResponseValidator httpResponseValidator;

    public HttpResponseSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    private JsonSchemaHttpResponseValidator getValidator() {
        if (httpResponseValidator == null) {
            httpResponseValidator = jsonSchemaHttpResponseValidator(mockServerLogger);
        }
        return httpResponseValidator;
    }

    public String serialize(HttpResponse httpResponse) {
        try {
            return objectWriter.writeValueAsString(new HttpResponseDTO(httpResponse));
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpResponse(httpResponse)
                    .setMessageFormat("exception while serializing httpResponse to JSON with value:{}")
                    .setArguments(httpResponse)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing httpResponse to JSON with value " + httpResponse, e);
        }
    }

    public String serialize(List<HttpResponse> httpResponses) {
        return serialize(httpResponses.toArray(new HttpResponse[0]));
    }

    public String serialize(HttpResponse... httpResponses) {
        try {
            if (httpResponses != null && httpResponses.length > 0) {
                HttpResponseDTO[] httpResponseDTOs = new HttpResponseDTO[httpResponses.length];
                for (int i = 0; i < httpResponses.length; i++) {
                    httpResponseDTOs[i] = new HttpResponseDTO(httpResponses[i]);
                }
                return objectWriter.writeValueAsString(httpResponseDTOs);
            } else {
                return "[]";
            }
        } catch (Exception e) {
            String description = SerializationFailure.describe(httpResponses, e);
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpResponse(httpResponses != null && httpResponses.length == 1 ? httpResponses[0] : null)
                    .setMessageFormat("exception while serializing HttpResponse to JSON:{}")
                    .setArguments(description)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing HttpResponse to JSON (" + description + ")", e);
        }
    }

    public HttpResponse deserialize(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a response");
        }
        if (json.contains("\"httpResponse\"")) {
            try {
                JsonNode jsonNode = objectMapper.readTree(json);
                if (jsonNode.has("httpResponse")) {
                    json = jsonNode.get("httpResponse").toString();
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
            HttpResponseDTO dto = objectMapper.readValue(json, HttpResponseDTO.class);
            return dto != null ? dto.buildObject() : null;
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while parsing{}for HttpResponse " + throwable.getMessage())
                    .setArguments(json)
                    .setThrowable(throwable)
            );
            throw SerializedEntries.unreadable(INCORRECT_FORMAT, throwable, json);
        }
    }

    @Override
    public Class<HttpResponse> supportsType() {
        return HttpResponse.class;
    }

    public HttpResponse[] deserializeArray(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a response or array of responses");
        }
        List<String> entries = SerializedEntries.split(jsonArraySerializer, json);
        if (entries.isEmpty()) {
            throw SerializedEntries.emptyArray(INCORRECT_FORMAT, "a response or array of responses");
        }
        return SerializedEntries.each(entries, json.trim().startsWith("["), INCORRECT_FORMAT, this::deserialize).toArray(new HttpResponse[0]);
    }

}
