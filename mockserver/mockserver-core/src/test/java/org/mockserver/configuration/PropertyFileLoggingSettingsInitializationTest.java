package org.mockserver.configuration;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

/**
 * The logging properties in a property file read from a filesystem path apply, whatever the file's own log
 * level. Reading the file logs, and logging reads the logging properties, so a log event raised before
 * {@code PROPERTIES} is assigned used to cache their defaults for good. Runs the real
 * {@code ConfigurationProperties.<clinit>} in a fresh JVM, since the class is already initialised here.
 */
// @ParallelStateGuardSuppress: no global state of this JVM is read or written; ConfigurationProperties.<clinit>
// runs in a forked JVM.
public class PropertyFileLoggingSettingsInitializationTest {

    @Test
    public void shouldApplyLoggingSettingsFromJsonPropertyFileThatLogsAtInfo() throws Exception {
        String output = runWithPropertyFile(".json", "{\n" +
            "  \"logLevel\": \"INFO\",\n" +
            "  \"logLevelOverrides\": {\"MATCHING\": \"DEBUG\"},\n" +
            "  \"compactLogFormat\": true,\n" +
            "  \"redactSecretsInLog\": true,\n" +
            "  \"disableLogging\": true\n" +
            "}");

        assertThat(output, containsString("logLevel=INFO\n"));
        assertThat(output, containsString("logLevelOverrides={MATCHING=DEBUG}\n"));
        assertThat(output, containsString("compactLogFormat=true\n"));
        assertThat(output, containsString("redactSecretsInLog=true\n"));
        assertThat(output, containsString("disableLogging=true\n"));
    }

    @Test
    public void shouldApplyLoggingSettingsFromPropertiesFileOnFilesystemPath() throws Exception {
        String output = runWithPropertyFile(".properties", "" +
            "mockserver.logLevel=DEBUG\n" +
            "mockserver.logLevelOverrides={\"MATCHING\":\"WARN\"}\n" +
            "mockserver.compactLogFormat=true\n" +
            "mockserver.redactSecretsInLog=true\n");

        assertThat(output, containsString("logLevel=DEBUG\n"));
        // the queued property-file dump is still written once the file is loaded
        assertThat(output, containsString("Reading properties from property file ["));
        assertThat(output, containsString("logLevelOverrides={MATCHING=WARN}\n"));
        assertThat(output, containsString("compactLogFormat=true\n"));
        assertThat(output, containsString("redactSecretsInLog=true\n"));
    }

    @Test
    public void shouldWarnOnceAndStartWhenLogLevelOverridesInPropertyFileIsInvalid() throws Exception {
        String output = runWithPropertyFile(".properties", "" +
            "mockserver.logLevel=INFO\n" +
            "mockserver.logLevelOverrides=MATCHING=DEBUG\n");

        assertThat(output, containsString("logLevelOverrides={}\n"));
        assertThat(output, output.split("invalid value for logLevelOverrides", -1).length, is(2));
    }

    @Test
    public void shouldLogErrorForMalformedJsonPropertyFile() throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-logging-settings", ".json");
        try {
            Files.write(propertyFile, "[1, 2, 3]".getBytes(StandardCharsets.UTF_8));

            String output = run(propertyFile);

            assertThat(output, containsString("exception loading JSON property file [" + propertyFile + "]"));
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    @Test
    public void shouldWarnWhenExplicitlyConfiguredPropertyFileIsMissing() throws Exception {
        Path directory = Files.createTempDirectory("mockserver-logging-settings");
        try {
            Path missing = directory.resolve("missing.properties");

            String output = run(missing);

            assertThat(output, containsString("property file [" + missing + "] could not be read so none of its properties have been applied"));
        } finally {
            Files.deleteIfExists(directory);
        }
    }

    private static String runWithPropertyFile(String suffix, String content) throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-logging-settings", suffix);
        try {
            Files.write(propertyFile, content.getBytes(StandardCharsets.UTF_8));
            return run(propertyFile);
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    private static String run(Path propertyFile) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        command.add("-Dmockserver.propertyFile=" + propertyFile);
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Probe.class.getName()));
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
        processBuilder.environment().keySet().removeIf(name -> name.startsWith("MOCKSERVER_") || name.equals("JAVA_TOOL_OPTIONS"));
        Process process = processBuilder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS), is(true));
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(output, process.exitValue(), is(0));
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static final class Probe {
        public static void main(String[] args) {
            String output = "logLevel=" + ConfigurationProperties.logLevel() + "\n" +
                "logLevelOverrides=" + new TreeMap<>(ConfigurationProperties.logLevelOverrides()) + "\n" +
                "compactLogFormat=" + ConfigurationProperties.compactLogFormat() + "\n" +
                "redactSecretsInLog=" + ConfigurationProperties.redactSecretsInLog() + "\n" +
                "disableLogging=" + ConfigurationProperties.disableLogging() + "\n";
            byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
            System.out.write(bytes, 0, bytes.length);
            System.out.flush();
        }
    }
}
