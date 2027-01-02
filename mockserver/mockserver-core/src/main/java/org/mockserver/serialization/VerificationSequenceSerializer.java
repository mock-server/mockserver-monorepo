package org.mockserver.serialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.model.VerificationSequenceDTO;
import org.mockserver.validator.jsonschema.JsonSchemaVerificationSequenceValidator;
import org.mockserver.verify.VerificationSequence;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.slf4j.event.Level;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaVerificationSequenceValidator.jsonSchemaVerificationSequenceValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class VerificationSequenceSerializer implements Serializer<VerificationSequence> {

    /**
     * The first words of every error for a verification sequence that is not valid.
     */
    public static final String INCORRECT_FORMAT = "incorrect verification sequence json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonSchemaVerificationSequenceValidator verificationSequenceValidator;

    public VerificationSequenceSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    private JsonSchemaVerificationSequenceValidator getValidator() {
        if (verificationSequenceValidator == null) {
            verificationSequenceValidator = jsonSchemaVerificationSequenceValidator(mockServerLogger);
        }
        return verificationSequenceValidator;
    }

    public String serialize(VerificationSequence verificationSequence) {
        try {
            return objectWriter.writeValueAsString(new VerificationSequenceDTO(verificationSequence));
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while serializing verificationSequence to JSON with value:{}")
                    .setArguments(verificationSequence)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing verificationSequence to JSON with value " + verificationSequence, e);
        }
    }

    public VerificationSequence deserialize(String jsonVerificationSequence) {
        if (isBlank(jsonVerificationSequence)) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT)
                .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "a verification sequence is required, but the body is empty").build())
                .build());
        } else {
            SchemaProblemReport report = getValidator().reportWithoutThrowing(jsonVerificationSequence, SchemaProblems.SHOW_VALUES);
            if (report.isValid()) {
                VerificationSequence verificationSequence = null;
                try {
                    VerificationSequenceDTO verificationDTO = objectMapper.readValue(jsonVerificationSequence, VerificationSequenceDTO.class);
                    if (verificationDTO != null) {
                        verificationSequence = verificationDTO.buildObject();
                    }
                } catch (Throwable throwable) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setMessageFormat("exception while parsing{}for VerificationSequence " + throwable.getMessage())
                            .setArguments(jsonVerificationSequence)
                            .setThrowable(throwable)
                    );
                    throw RejectedBodyProblems.bindingFailure(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT, throwable, jsonVerificationSequence);
                }
                return verificationSequence;
            } else {
                throw new MockServerErrorException(MockServerError.rejected(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT, report.map(RejectedBodyProblems.oneOf(readTreeOrNull(jsonVerificationSequence), "httpRequests", "expectationIds")), jsonVerificationSequence));
            }
        }
    }

    @Override
    public Class<VerificationSequence> supportsType() {
        return VerificationSequence.class;
    }


    private JsonNode readTreeOrNull(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception notJson) {
            return null;
        }
    }
}
