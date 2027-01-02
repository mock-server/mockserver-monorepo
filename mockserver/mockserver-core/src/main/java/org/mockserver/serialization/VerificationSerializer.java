package org.mockserver.serialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.model.VerificationDTO;
import org.mockserver.validator.jsonschema.JsonSchemaVerificationValidator;
import org.mockserver.verify.Verification;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;
import org.slf4j.event.Level;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.validator.jsonschema.JsonSchemaVerificationValidator.jsonSchemaVerificationValidator;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class VerificationSerializer implements Serializer<Verification> {

    /**
     * The first words of every error for a verification that is not valid.
     */
    public static final String INCORRECT_FORMAT = "incorrect verification json format";
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);
    private ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
    private JsonSchemaVerificationValidator verificationValidator;

    public VerificationSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    private JsonSchemaVerificationValidator getValidator() {
        if (verificationValidator == null) {
            verificationValidator = jsonSchemaVerificationValidator(mockServerLogger);
        }
        return verificationValidator;
    }

    public String serialize(Verification verification) {
        try {
            return objectWriter.writeValueAsString(new VerificationDTO(verification));
        } catch (Exception e) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while serializing verification to JSON with value:{}")
                    .setArguments(verification)
                    .setThrowable(e)
            );
            throw new RuntimeException("Exception while serializing verification to JSON with value " + verification, e);
        }
    }

    public Verification deserialize(String jsonVerification) {
        if (isBlank(jsonVerification)) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT)
                .problem(SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, "a verification is required, but the body is empty").build())
                .build());
        } else {
            SchemaProblemReport report = getValidator().reportWithoutThrowing(jsonVerification, SchemaProblems.SHOW_VALUES);
            if (report.isValid()) {
                Verification verification = null;
                try {
                    VerificationDTO verificationDTO = objectMapper.readValue(jsonVerification, VerificationDTO.class);
                    if (verificationDTO != null) {
                        verification = verificationDTO.buildObject();
                    }
                } catch (Throwable throwable) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setMessageFormat("exception while parsing{}for Verification " + throwable.getMessage())
                            .setArguments(jsonVerification)
                            .setThrowable(throwable)
                    );
                    throw RejectedBodyProblems.bindingFailure(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT, throwable, jsonVerification);
                }
                return verification;
            } else {
                throw new MockServerErrorException(MockServerError.rejected(ErrorKind.INVALID_VERIFICATION, INCORRECT_FORMAT, report.map(RejectedBodyProblems.oneOf(readTreeOrNull(jsonVerification), "httpRequest", "expectationId")), jsonVerification));
            }
        }
    }

    @Override
    public Class<Verification> supportsType() {
        return Verification.class;
    }


    private JsonNode readTreeOrNull(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception notJson) {
            return null;
        }
    }
}
