package org.mockserver.serialization;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.RequestErrors;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.PortBinding;
import org.slf4j.event.Level;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class PortBindingSerializer implements Serializer<PortBinding> {
    private static final ObjectMapper READER = ObjectMapperFactory.createObjectMapper();
    private final MockServerLogger mockServerLogger;
    private ObjectWriter objectWriter = ObjectMapperFactory.createObjectMapper(true, false);

    public PortBindingSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    public String serialize(PortBinding portBinding) {
        try {
            return objectWriter.writeValueAsString(portBinding);
        } catch (Throwable throwable) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception while serializing portBinding to JSON with value:{}")
                    .setArguments(portBinding)
                    .setThrowable(throwable)
            );
            throw new RuntimeException("Exception while serializing portBinding to JSON with value " + portBinding, throwable);
        }
    }

    public PortBinding deserialize(String jsonPortBinding) {
        if (jsonPortBinding == null || jsonPortBinding.isEmpty()) {
            return null;
        }
        return RequestErrors.read(READER, jsonPortBinding, PortBinding.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid port binding");
    }

    @Override
    public Class<PortBinding> supportsType() {
        return PortBinding.class;
    }
}
