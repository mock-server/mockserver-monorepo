package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.serialization.model.HttpRequestAndHttpResponseDTO;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.mockserver.validator.jsonschema.JsonSchemaHttpRequestAndHttpResponseValidator;
import org.slf4j.event.Level;

import java.util.Arrays;
import java.util.List;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaHttpRequestAndHttpResponseValidator.jsonSchemaHttpRequestAndHttpResponseValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class HttpRequestAndHttpResponseSerializer implements Serializer<HttpRequestAndHttpResponse> {
    public static final String INCORRECT_FORMAT = "incorrect request and response json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonArraySerializer jsonArraySerializer = new JsonArraySerializer();
    private JsonSchemaHttpRequestAndHttpResponseValidator jsonSchemaHttpRequestAndHttpResponseValidator;

    public HttpRequestAndHttpResponseSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;

    }

    private JsonSchemaHttpRequestAndHttpResponseValidator getValidator() {
        if (jsonSchemaHttpRequestAndHttpResponseValidator == null) {
            jsonSchemaHttpRequestAndHttpResponseValidator = jsonSchemaHttpRequestAndHttpResponseValidator(mockServerLogger);
        }
        return jsonSchemaHttpRequestAndHttpResponseValidator;
    }

    public String serialize(HttpRequestAndHttpResponse httpRequestAndHttpResponse) {
        try {
            return objectWriter.writeValueAsString(new HttpRequestAndHttpResponseDTO(httpRequestAndHttpResponse));
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequestIfPresent(httpRequestAndHttpResponse != null ? httpRequestAndHttpResponse.getHttpRequest() : null)
                    .setHttpResponse(httpRequestAndHttpResponse != null ? httpRequestAndHttpResponse.getHttpResponse() : null)
                    .setMessageFormat("exception while serializing HttpRequestAndHttpResponse to JSON with value:{}")
                    .setArguments(httpRequestAndHttpResponse)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing HttpRequestAndHttpResponse to JSON with value " + httpRequestAndHttpResponse, e);
        }
    }

    public String serialize(List<HttpRequestAndHttpResponse> httpRequests) {
        return serialize(httpRequests.toArray(new HttpRequestAndHttpResponse[0]));
    }

    public String serialize(HttpRequestAndHttpResponse... httpRequests) {
        try {
            if (httpRequests != null && httpRequests.length > 0) {
                HttpRequestAndHttpResponseDTO[] httpRequestDTOs = new HttpRequestAndHttpResponseDTO[httpRequests.length];
                for (int i = 0; i < httpRequests.length; i++) {
                    httpRequestDTOs[i] = new HttpRequestAndHttpResponseDTO(httpRequests[i]);
                }
                return objectWriter.writeValueAsString(httpRequestDTOs);
            } else {
                return "[]";
            }
        } catch (Exception e) {
            String description = SerializationFailure.describe(httpRequests, e);
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setHttpRequests(LogEntry.nonNull(httpRequests == null ? null : Arrays.stream(httpRequests).filter(java.util.Objects::nonNull).map(HttpRequestAndHttpResponse::getHttpRequest).toArray(org.mockserver.model.RequestDefinition[]::new)))
                    .setMessageFormat("exception while serializing HttpRequestAndHttpResponse to JSON:{}")
                    .setArguments(description)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing HttpRequestAndHttpResponse to JSON (" + description + ")", e);
        }
    }

    public HttpRequestAndHttpResponse deserialize(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a request and response");
        }
        if (json.contains("\"httpRequestAndHttpResponse\"")) {
            try {
                JsonNode jsonNode = objectMapper.readTree(json);
                if (jsonNode.has("httpRequestAndHttpResponse")) {
                    json = jsonNode.get("httpRequestAndHttpResponse").toString();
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
            HttpRequestAndHttpResponseDTO dto = objectMapper.readValue(json, HttpRequestAndHttpResponseDTO.class);
            return dto != null ? dto.buildObject() : null;
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while parsing{}for HttpRequestAndHttpResponse " + throwable.getMessage())
                    .setArguments(json)
                    .setThrowable(throwable)
            );
            throw SerializedEntries.unreadable(INCORRECT_FORMAT, throwable, json);
        }
    }

    @Override
    public Class<HttpRequestAndHttpResponse> supportsType() {
        return HttpRequestAndHttpResponse.class;
    }

    public HttpRequestAndHttpResponse[] deserializeArray(String json) {
        if (isBlank(json)) {
            throw SerializedEntries.empty(INCORRECT_FORMAT, "a request and response or an array of them");
        }
        List<String> entries = SerializedEntries.split(jsonArraySerializer, json);
        if (entries.isEmpty()) {
            throw SerializedEntries.emptyArray(INCORRECT_FORMAT, "a request and response or an array of them");
        }
        return SerializedEntries.each(entries, json.trim().startsWith("["), INCORRECT_FORMAT, this::deserialize).toArray(new HttpRequestAndHttpResponse[0]);
    }

}
