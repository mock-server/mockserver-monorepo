package org.mockserver.logging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.StreamHandler;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.log.model.LogEntry.LogMessageType.SERVER_CONFIGURATION;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code mockserver.logFormat=json}: each entry MockServer writes becomes one JSON object on one line, carrying the
 * entry's fields and the same redacted message the text format writes. Creating the formatter switches the
 * process-wide JSON path on, so this class runs in the sequential phase and switches it off again afterwards.
 */
public class MockServerJsonLogFormatterTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private java.util.logging.Logger julLogger;
    private StreamHandler handler;
    private org.slf4j.Logger logger;

    @Before
    public void installJsonFormatter() {
        // initialised first: initialising it configures java.util.logging, which removes every handler, this one included
        ConfigurationProperties.logLevel();
        String name = "org.mockserver.logging.json." + UUID.randomUUID().toString().replace("-", "");
        julLogger = java.util.logging.Logger.getLogger(name);
        julLogger.setUseParentHandlers(false);
        julLogger.setLevel(Level.ALL);
        handler = new StreamHandler(output, new MockServerJsonLogFormatter());
        handler.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        logger = LoggerFactory.getLogger(name);
    }

    @After
    public void removeJsonFormatter() {
        julLogger.removeHandler(handler);
        JsonLogFields.formatterInstalled = false;
    }

    // pinned, as the test JVM's own log level is ERROR
    private static Configuration info() {
        return configuration().logLevel("INFO");
    }

    private List<String> lines() {
        handler.flush();
        return Arrays.stream(new String(output.toByteArray(), StandardCharsets.UTF_8).split(System.lineSeparator()))
            .filter(line -> !line.isEmpty())
            .collect(Collectors.toList());
    }

    private JsonNode onlyLine() throws Exception {
        List<String> lines = lines();
        assertThat(lines, hasSize(1));
        return OBJECT_MAPPER.readTree(lines.get(0));
    }

    @Test
    public void shouldWriteOneJsonObjectWithTheEntrysFields() throws Exception {
        HttpRequest request = request("/orders").withMethod("POST");
        LogEntry entry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setLogLevel(org.slf4j.event.Level.INFO)
            .setCorrelationId("correlation-1")
            .setPort(1080)
            .setHttpRequest(request)
            .setExpectation(new Expectation(request("/orders")).withNamespace("team-a").thenRespond(response()))
            .setMessageFormat("received request:{}")
            .setArguments(request);

        MockServerLogger.writeToSystemOut(logger, entry, info());

        JsonNode line = onlyLine();
        assertThat(line.get("level").asText(), is("INFO"));
        assertThat(line.get("type").asText(), is("RECEIVED_REQUEST"));
        assertThat(line.get("correlationId").asText(), is("correlation-1"));
        assertThat(line.get("namespace").asText(), is("team-a"));
        assertThat(line.get("port").asInt(), is(1080));
        assertThat(line.get("logger").asText(), is(julLogger.getName()));
        assertThat(line.get("timestamp").asText(), matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
        assertThat(line.has("version"), is(true));
        // the text format's message, without the port prefix the text format puts in front of it
        assertThat(line.get("message").asText(), is(entry.redactedView(info()).getMessage()));
        assertThat(line.get("message").asText(), containsString("/orders"));
        assertThat(line.has("exception"), is(false));
    }

    @Test
    public void shouldLeaveOutFieldsTheEntryDoesNotHave() throws Exception {
        LogEntry entry = new LogEntry()
            .setType(SERVER_CONFIGURATION)
            .setLogLevel(org.slf4j.event.Level.WARN)
            .setMessageFormat("plain message");

        MockServerLogger.writeToSystemOut(logger, entry, info());

        JsonNode line = onlyLine();
        assertThat(line.get("level").asText(), is("WARN"));
        assertThat(line.get("type").asText(), is("SERVER_CONFIGURATION"));
        assertThat(line.get("message").asText(), is("plain message"));
        assertThat(line.has("correlationId"), is(false));
        assertThat(line.has("namespace"), is(false));
        assertThat(line.has("port"), is(false));
    }

    @Test
    public void shouldKeepMultiLineMessagesQuotesAndControlCharactersOnOneLine() throws Exception {
        String awkward = "line one\nline two\r\n\t\"quoted\" back\\slash {} \u0001 \u2028 caf\u00e9";
        LogEntry entry = new LogEntry()
            .setType(SERVER_CONFIGURATION)
            .setLogLevel(org.slf4j.event.Level.ERROR)
            .setMessageFormat("failed:{}")
            .setArguments(awkward)
            .setThrowable(new IllegalStateException("boom\n\"inner\""));

        MockServerLogger.writeToSystemOut(logger, entry, info());

        List<String> lines = lines();
        assertThat("a multi-line message and stack trace stay on one line", lines, hasSize(1));
        JsonNode line = OBJECT_MAPPER.readTree(lines.get(0));
        assertThat(line.get("level").asText(), is("ERROR"));
        String message = line.get("message").asText();
        assertThat(message, is(entry.redactedView(info()).getMessage()));
        assertThat(message, allOf(containsString("line one\n"), containsString("\t\"quoted\" back\\slash {} \u0001 \u2028"), containsString("caf\u00e9")));
        assertThat(line.get("exception").asText(), startsWith("java.lang.IllegalStateException: boom\n\"inner\""));
        assertThat(line.get("exception").asText(), containsString("\tat "));
    }

    @Test
    public void shouldRedactCapturedTrafficExactlyAsTheTextFormatDoes() throws Exception {
        Configuration configuration = info().redactSecretsInLog(true);
        HttpRequest request = request("/login")
            .withMethod("POST")
            .withHeader("Authorization", "Bearer JSON-LOG-SECRET-1")
            .withCookie("session", "JSON-LOG-SECRET-2");
        LogEntry entry = new LogEntry()
            .setType(RECEIVED_REQUEST)
            .setLogLevel(org.slf4j.event.Level.INFO)
            .setHttpRequest(request)
            .setMessageFormat("received request:{}")
            .setArguments(request);

        MockServerLogger.writeToSystemOut(logger, entry, configuration);

        String line = lines().get(0);
        assertThat(line, not(containsString("JSON-LOG-SECRET-1")));
        assertThat(line, not(containsString("JSON-LOG-SECRET-2")));
        assertThat(OBJECT_MAPPER.readTree(line).get("message").asText(), is(entry.redactedView(configuration).getMessage()));
        assertThat(OBJECT_MAPPER.readTree(line).get("message").asText(), containsString("Authorization"));
    }

    @Test
    public void shouldWriteRecordsFromOtherLoggersAsJsonToo() throws Exception {
        LogRecord record = new LogRecord(Level.WARNING, "netty said \"hi\"\nthen more");
        record.setLoggerName("io.netty.util.ResourceLeakDetector");

        String formatted = new MockServerJsonLogFormatter().format(record);

        assertThat(formatted, endsWith(System.lineSeparator()));
        assertThat(formatted.trim().contains("\n"), is(false));
        JsonNode line = OBJECT_MAPPER.readTree(formatted);
        assertThat(line.get("level").asText(), is("WARN"));
        assertThat(line.get("logger").asText(), is("io.netty.util.ResourceLeakDetector"));
        assertThat(line.get("message").asText(), is("netty said \"hi\"\nthen more"));
        assertThat(line.has("type"), is(false));
    }

    @Test
    public void shouldMapJavaLoggingLevelsToSlf4jNames() {
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.SEVERE), is("ERROR"));
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.WARNING), is("WARN"));
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.INFO), is("INFO"));
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.CONFIG), is("DEBUG"));
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.FINE), is("DEBUG"));
        assertThat(MockServerJsonLogFormatter.slf4jLevel(Level.FINEST), is("TRACE"));
    }

    @Test
    public void shouldClearTheEntryOnceWritten() {
        LogEntry entry = new LogEntry().setType(SERVER_CONFIGURATION).setLogLevel(org.slf4j.event.Level.INFO).setMessageFormat("message");

        MockServerLogger.writeToSystemOut(logger, entry, info());

        assertThat(JsonLogFields.ENTRY_BEING_WRITTEN.get(), is(nullValue()));
    }

    @Test
    public void shouldInstallTheJsonFormatterOnTheConsoleOnlyWhileLogFormatIsJson() {
        String original = ConfigurationProperties.logFormat();
        try {
            ConfigurationProperties.logFormat("JSON");
            assertThat(ConfigurationProperties.logFormat(), is("json"));
            assertThat(consoleFormatter(), instanceOf(MockServerJsonLogFormatter.class));
            assertThat(JsonLogFields.formatterInstalled, is(true));

            ConfigurationProperties.logFormat("text");
            assertThat(consoleFormatter(), instanceOf(MockServerLogFormatter.class));
            assertThat(JsonLogFields.formatterInstalled, is(false));
        } finally {
            ConfigurationProperties.logFormat(original.equals("json") ? "json" : "text");
        }
    }

    @Test
    public void shouldWriteTextWithThePortThroughAnotherSlf4jBackend() {
        org.slf4j.Logger otherBackend = mock(org.slf4j.Logger.class);
        when(otherBackend.isInfoEnabled()).thenReturn(true);
        LogEntry entry = new LogEntry().setType(SERVER_CONFIGURATION).setLogLevel(org.slf4j.event.Level.INFO).setPort(1080).setMessageFormat("message");

        assertThat(JsonLogFields.formatterInstalled, is(true));
        assertThat(LogOutputProbe.writesToJavaUtilLogging(logger), is(true));
        assertThat(LogOutputProbe.writesToJavaUtilLogging(otherBackend), is(false));
        MockServerLogger.writeToSystemOut(otherBackend, entry, info());

        verify(otherBackend).info(argThat((String message) -> message.startsWith("1080 ") && message.endsWith("message")), isNull(Throwable.class));
        assertThat(lines(), is(empty()));
    }

    @Test
    public void shouldRefuseAnUnknownLogFormat() {
        String original = ConfigurationProperties.logFormat();

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ConfigurationProperties.logFormat("xml"));

        assertThat(refused.getMessage(), containsString("must be \"text\" or \"json\""));
        assertThat(ConfigurationProperties.logFormat(), is(original));
    }

    private static java.util.logging.Formatter consoleFormatter() {
        return Arrays.stream(java.util.logging.Logger.getLogger("").getHandlers())
            .filter(handler -> handler instanceof StandardOutConsoleHandler)
            .findFirst()
            .orElseThrow()
            .getFormatter();
    }
}
