package org.mockserver.configuration;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

/**
 * Loads a JSON property file through the real {@code ConfigurationProperties.<clinit>} in a fresh JVM,
 * since the class is already initialised in the test JVM and the file is chosen by a system property.
 *
 * <p>An array item holding its property's separator must neither drop that property (which would fall
 * back to the default and, for an allow-list, fail open) nor log while {@code PROPERTIES} is still null
 * (which would cache the logging properties, including {@code redactSecretsInLog}, from their defaults).
 */
public class JsonPropertyFileInitializationTest {

    private static final String PROPERTY_FILE = "{\n" +
        "  \"logLevel\": \"WARN\",\n" +
        "  \"redactSecretsInLog\": true,\n" +
        "  \"sslSubjectAlternativeNameDomains\": [\"a.com\", \"b,c.com\"],\n" +
        "  \"forwardProxyAllowedHosts\": [\"api.internal, other.internal\"]\n" +
        "}";

    @Test
    public void shouldApplyEveryPropertyWhenAnArrayItemContainsItsSeparator() throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-json-property-file", ".json");
        try {
            Files.write(propertyFile, PROPERTY_FILE.getBytes(StandardCharsets.UTF_8));

            List<String> command = new ArrayList<>();
            command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
            command.add("-Dmockserver.propertyFile=" + propertyFile);
            command.addAll(List.of("-cp", System.getProperty("java.class.path"), Probe.class.getName()));
            ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
            processBuilder.environment().keySet().removeIf(name -> name.startsWith("MOCKSERVER_") || name.equals("JAVA_TOOL_OPTIONS"));
            Process process = processBuilder.start();
            String output;
            try {
                assertThat(process.waitFor(60, TimeUnit.SECONDS), is(true));
                output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }

            assertThat(output, process.exitValue(), is(0));
            assertThat(output, containsString("logLevel=WARN\n"));
            assertThat(output, containsString("redactSecretsInLog=true\n"));
            // the same text a .properties file would hold, split by the property's own parser
            assertThat(output, containsString("sslSubjectAlternativeNameDomains=[a.com, b, c.com]\n"));
            assertThat(output, containsString("forwardProxyAllowedHosts=api.internal, other.internal\n"));
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    public static final class Probe {
        public static void main(String[] args) throws IOException {
            StringBuilder output = new StringBuilder()
                .append("logLevel=").append(ConfigurationProperties.logLevel()).append('\n')
                .append("redactSecretsInLog=").append(ConfigurationProperties.redactSecretsInLog()).append('\n')
                .append("sslSubjectAlternativeNameDomains=").append(new TreeSet<>(ConfigurationProperties.sslSubjectAlternativeNameDomains())).append('\n')
                .append("forwardProxyAllowedHosts=").append(ConfigurationProperties.forwardProxyAllowedHosts()).append('\n');
            System.out.write(output.toString().getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }
    }
}
