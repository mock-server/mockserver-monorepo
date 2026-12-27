package org.mockserver.configuration;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;

/**
 * An invalid log level read while a non-empty property file loads must fail with the log level error,
 * not a NullPointerException, so the user is told what to fix. Runs the real
 * {@code ConfigurationProperties.<clinit>} in a fresh JVM, since the class is already initialised here.
 */
// @ParallelStateGuardSuppress: calls only the pure invalidLogLevelMessage; ConfigurationProperties.<clinit>
// runs in a forked JVM, so no system property or ConfigurationProperties value of this JVM is touched.
public class PropertyFileInvalidLogLevelInitializationTest {

    private static final String EXPECTED_ERROR = ConfigurationProperties.invalidLogLevelMessage("FOO");

    @Test
    public void shouldReportInvalidLogLevelInPropertyFile() throws Exception {
        String output = runWithPropertyFile("{\"logLevel\": \"foo\"}", Map.of(), false);

        assertThat(output, containsString(EXPECTED_ERROR));
        assertThat(output, not(containsString("NullPointerException")));
    }

    @Test
    public void shouldReportInvalidLogLevelInEnvironmentVariableWithValidPropertyFile() throws Exception {
        String output = runWithPropertyFile("{\"maxExpectations\": 42}", Map.of("MOCKSERVER_LOG_LEVEL", "FOO"), false);

        assertThat(output, containsString(EXPECTED_ERROR));
        assertThat(output, not(containsString("NullPointerException")));
    }

    @Test
    public void shouldTreatBlankLogLevelInPropertyFileAsInfo() throws Exception {
        String output = runWithPropertyFile("{\"logLevel\": \" \", \"maxExpectations\": 42}", Map.of(), true);

        assertThat(output, containsString("logLevel=INFO\n"));
        assertThat(output, containsString("maxExpectations=42\n"));
    }

    private static String runWithPropertyFile(String content, Map<String, String> environment, boolean expectStarted) throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-invalid-log-level", ".json");
        try {
            Files.write(propertyFile, content.getBytes(StandardCharsets.UTF_8));
            List<String> command = new ArrayList<>();
            command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
            command.add("-Dmockserver.propertyFile=" + propertyFile);
            command.addAll(List.of("-cp", System.getProperty("java.class.path"), Probe.class.getName()));
            ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
            processBuilder.environment().keySet().removeIf(name -> name.startsWith("MOCKSERVER_") || name.equals("JAVA_TOOL_OPTIONS"));
            processBuilder.environment().putAll(environment);
            Process process = processBuilder.start();
            try {
                assertThat(process.waitFor(60, TimeUnit.SECONDS), is(true));
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(output, process.exitValue() == 0, is(expectStarted));
                return output;
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    public static final class Probe {
        public static void main(String[] args) {
            System.out.print("logLevel=" + ConfigurationProperties.logLevel() + "\n"
                + "maxExpectations=" + ConfigurationProperties.maxExpectations() + "\n");
        }
    }
}
