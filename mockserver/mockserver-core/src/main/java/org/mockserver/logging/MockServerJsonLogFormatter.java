package org.mockserver.logging;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import org.mockserver.log.model.LogEntry;
import org.mockserver.version.Version;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;

/**
 * Writes each log record as one JSON object on one line ({@code mockserver.logFormat=json}): {@code timestamp}
 * (ISO-8601, UTC, milliseconds), {@code level} (SLF4J names), {@code type}, {@code correlationId},
 * {@code namespace} and {@code port} when the record comes from a MockServer log entry that has them, then
 * {@code logger}, {@code version}, {@code message} and {@code exception}. The message is the text the text format
 * writes, already redacted; Jackson escapes quotes, backslashes and control characters, so a multi-line message or
 * stack trace stays on one line.
 * <p>
 * Like {@link MockServerLogFormatter}, it must not touch {@code ConfigurationProperties}: java.util.logging creates
 * it during the logging bootstrap.
 */
public class MockServerJsonLogFormatter extends Formatter {

    private static final String VERSION = Version.getVersion();
    // escaped so a line stays lossless whatever charset the console handler encodes with
    private static final JsonFactory JSON_FACTORY = JsonFactory.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneOffset.UTC);

    public MockServerJsonLogFormatter() {
        JsonLogFields.formatterInstalled = true;
    }

    @Override
    public String format(LogRecord record) {
        LogEntry entry = JsonLogFields.ENTRY_BEING_WRITTEN.get();
        StringWriter line = new StringWriter(256);
        try (JsonGenerator json = JSON_FACTORY.createGenerator(line)) {
            json.writeStartObject();
            json.writeStringField("timestamp", TIMESTAMP.format(record.getInstant()));
            json.writeStringField("level", entry != null && entry.getLogLevel() != null ? entry.getLogLevel().name() : slf4jLevel(record.getLevel()));
            if (entry != null) {
                if (entry.getType() != null) {
                    json.writeStringField("type", entry.getType().name());
                }
                writeIfPresent(json, "correlationId", entry.getCorrelationId());
                writeIfPresent(json, "namespace", entry.getExpectationNamespace());
                if (entry.getPort() != null) {
                    json.writeNumberField("port", entry.getPort());
                }
            }
            writeIfPresent(json, "logger", record.getLoggerName());
            json.writeStringField("version", VERSION);
            json.writeStringField("message", formatMessage(record));
            if (record.getThrown() != null) {
                StringWriter stackTrace = new StringWriter();
                try (PrintWriter printWriter = new PrintWriter(stackTrace)) {
                    record.getThrown().printStackTrace(printWriter);
                }
                json.writeStringField("exception", stackTrace.toString());
            }
            json.writeEndObject();
        } catch (IOException ioException) {
            // a StringWriter does not fail; still never let a log line escape as anything but one JSON object
            return "{\"level\":\"ERROR\",\"message\":\"log record could not be written as JSON\"}" + System.lineSeparator();
        }
        return line.append(System.lineSeparator()).toString();
    }

    private static void writeIfPresent(JsonGenerator json, String field, String value) throws IOException {
        if (value != null && !value.isEmpty()) {
            json.writeStringField(field, value);
        }
    }

    // as slf4j-jdk14 maps each SLF4J level to a java.util.logging one, reversed; other loggers' levels fall between
    static String slf4jLevel(Level level) {
        int value = level == null ? Level.INFO.intValue() : level.intValue();
        if (value >= Level.SEVERE.intValue()) {
            return "ERROR";
        } else if (value >= Level.WARNING.intValue()) {
            return "WARN";
        } else if (value >= Level.INFO.intValue()) {
            return "INFO";
        } else if (value >= Level.FINE.intValue()) {
            return "DEBUG";
        } else {
            return "TRACE";
        }
    }
}
