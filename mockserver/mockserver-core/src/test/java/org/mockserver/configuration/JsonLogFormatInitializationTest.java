package org.mockserver.configuration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.log.model.LogEntry.LogMessageType.RECEIVED_REQUEST;
import static org.mockserver.model.HttpRequest.request;

/**
 * {@code logFormat=json} set as a system property, an environment variable or in a property file turns every line
 * MockServer's console logger writes into one JSON object, and leaving it unset keeps the text format. Each case runs
 * the real logging bootstrap in a fresh JVM, as {@code ConfigurationProperties} is already initialised here.
 */
// @ParallelStateGuardSuppress: no global state of this JVM is read or written; each probe runs in a forked JVM.
public class JsonLogFormatInitializationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    public void shouldWriteJsonLinesWhenSetAsASystemProperty() throws Exception {
        assertEveryLineIsJson(run(List.of("-Dmockserver.logFormat=json", "-Dmockserver.redactSecretsInLog=true"), Map.of()));
    }

    @Test
    public void shouldWriteJsonLinesWhenSetAsAnEnvironmentVariable() throws Exception {
        assertEveryLineIsJson(run(List.of(), Map.of("MOCKSERVER_LOG_FORMAT", "JSON", "MOCKSERVER_REDACT_SECRETS_IN_LOG", "true")));
    }

    @Test
    public void shouldWriteJsonLinesWhenSetInAPropertyFile() throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-log-format", ".properties");
        try {
            Files.write(propertyFile, ("mockserver.logFormat=json\nmockserver.redactSecretsInLog=true\n").getBytes(StandardCharsets.UTF_8));
            List<String> lines = run(List.of("-Dmockserver.propertyFile=" + propertyFile), Map.of());
            assertEveryLineIsJson(lines);
            assertThat("the property file is reported in JSON too", lines.stream().anyMatch(line -> line.contains("Reading properties from property file")), is(true));
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    @Test
    public void shouldWriteTextLinesWhenUnset() throws Exception {
        List<String> lines = run(List.of("-Dmockserver.redactSecretsInLog=true"), Map.of());

        String requestLine = lines.stream().filter(line -> line.contains("received request:")).findFirst().orElseThrow();
        assertThat(requestLine, not(startsWith("{")));
        assertThat(requestLine, containsString(" INFO 1080 received request:"));
        assertThat("the text format spreads the request over several lines", lines.stream().anyMatch(line -> line.contains("json-probe-path")), is(true));
        assertThat(String.join("\n", lines), not(containsString("PROBE-SECRET")));
    }

    @Test
    public void shouldWarnAndWriteTextForAnUnknownFormat() throws Exception {
        List<String> lines = run(List.of("-Dmockserver.logFormat=xml"), Map.of());

        assertThat(String.join("\n", lines), containsString("unknown logFormat"));
        assertThat(lines.stream().filter(line -> line.contains("received request:")).findFirst().orElseThrow(), not(startsWith("{")));
    }

    private static void assertEveryLineIsJson(List<String> lines) throws Exception {
        assertThat(lines, not(empty()));
        JsonNode requestLine = null;
        for (String line : lines) {
            JsonNode json = OBJECT_MAPPER.readTree(line);
            assertThat(line, json.isObject(), is(true));
            assertThat(line, json.has("timestamp") && json.has("level") && json.has("message"), is(true));
            if (json.get("message").asText().contains("json-probe-path")) {
                requestLine = json;
            }
        }
        assertThat("the probe's request entry was written", requestLine, notNullValue());
        assertThat(requestLine.get("type").asText(), is("RECEIVED_REQUEST"));
        assertThat(requestLine.get("correlationId").asText(), is("probe-correlation-id"));
        assertThat(requestLine.get("port").asInt(), is(1080));
        assertThat(String.join("\n", lines), not(containsString("PROBE-SECRET")));
    }

    private static List<String> run(List<String> jvmArguments, Map<String, String> environment) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        command.addAll(jvmArguments);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Probe.class.getName()));
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.environment().keySet().removeIf(name -> name.startsWith("MOCKSERVER_") || name.equals("JAVA_TOOL_OPTIONS"));
        processBuilder.environment().putAll(environment);
        // stdout only: that is where the console handler writes, and where a JVM notice on stderr cannot reach
        processBuilder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = processBuilder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS), is(true));
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(output, process.exitValue(), is(0));
            return Arrays.stream(output.split("\\R")).filter(line -> !line.isBlank()).collect(Collectors.toList());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static final class Probe {
        public static void main(String[] args) {
            HttpRequest request = request("/json-probe-path")
                .withMethod("POST")
                .withHeader("Authorization", "Bearer PROBE-SECRET")
                .withBody("first line\nsecond \"line\"");
            new MockServerLogger(Probe.class).logEvent(
                new LogEntry()
                    .setType(RECEIVED_REQUEST)
                    .setLogLevel(org.slf4j.event.Level.INFO)
                    .setCorrelationId("probe-correlation-id")
                    .setPort(1080)
                    .setHttpRequest(request)
                    .setMessageFormat("received request:{}")
                    .setArguments(request)
            );
            System.out.flush();
        }
    }
}
