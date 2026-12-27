package org.mockserver.configuration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.ProxyPassMapping;
import org.mockserver.serialization.ConfigurationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.ConfigurationDTO;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.ProxyPassMapping.proxyPass;

/**
 * The JSON that {@code GET /mockserver/configuration} returns can be saved and used again, both as a
 * JSON property file and as the body of {@code PUT /mockserver/configuration}, without losing
 * {@code logLevelOverrides} or {@code proxyPassMappings}.
 */
// @ParallelStateGuardSuppress: builds instance Configurations only; the property file is read in a
// forked JVM, so no system property or ConfigurationProperties value of this JVM is touched.
public class ConfigurationGetOutputReloadTest {

    private static final Map<String, String> LOG_LEVEL_OVERRIDES = new LinkedHashMap<>(Map.of(
        "MATCHING", "DEBUG",
        "EXPECTATION_NOT_MATCHED", "TRACE"
    ));
    private static final List<ProxyPassMapping> PROXY_PASS_MAPPINGS = List.of(
        proxyPass("/api/", "https://backend:8443/services/").withPreserveHost(true),
        proxyPass("/legacy/", "http://legacy.internal/")
    );

    private final ConfigurationSerializer serializer = new ConfigurationSerializer(new MockServerLogger());

    // INFO, as CI runs, so the file holds a level that logs while the file is read; the test JVM's own
    // level (ERROR by default) would hide that path.
    private String getOutput() {
        return serializer.serialize(configuration()
            .logLevel("INFO")
            .logLevelOverrides(LOG_LEVEL_OVERRIDES)
            .proxyPassMappings(PROXY_PASS_MAPPINGS));
    }

    @Test
    public void shouldReloadGetOutputAsJsonPropertyFile() throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-configuration-get-output", ".json");
        try {
            Files.write(propertyFile, getOutput().getBytes(StandardCharsets.UTF_8));

            String output = runProbe(propertyFile);

            assertThat(output, containsString("logLevelOverrides=" + new TreeMap<>(LOG_LEVEL_OVERRIDES) + "\n"));
            assertThat(output, containsString("proxyPass=" + describe(PROXY_PASS_MAPPINGS) + "\n"));
            assertThat(output, containsString("unrecognised=[]\n"));
        } finally {
            Files.deleteIfExists(propertyFile);
        }
    }

    @Test
    public void shouldReloadGetOutputThroughPut() throws Exception {
        String getOutput = getOutput();

        // as HttpRequestHandler reads a PUT /mockserver/configuration body
        ConfigurationDTO putBody = ObjectMapperFactory.createObjectMapper().readValue(getOutput, ConfigurationDTO.class);
        Configuration reloaded = configuration();
        putBody.applyTo(reloaded);

        assertThat(reloaded.logLevelOverrides(), is(LOG_LEVEL_OVERRIDES));
        assertThat(reloaded.proxyPassMappings(), is(PROXY_PASS_MAPPINGS));
        ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        JsonNode before = objectMapper.readTree(getOutput);
        JsonNode after = objectMapper.readTree(serializer.serialize(reloaded));
        assertThat(after.get("logLevelOverrides"), is(before.get("logLevelOverrides")));
        assertThat(after.get("proxyPassMappings"), is(before.get("proxyPassMappings")));
    }

    private static String describe(List<ProxyPassMapping> mappings) {
        return mappings.stream()
            .map(mapping -> mapping.getPathPrefix() + "->" + mapping.getTargetUri() + (mapping.isPreserveHost() ? " preserveHost" : ""))
            .collect(Collectors.toList())
            .toString();
    }

    private static String runProbe(Path propertyFile) throws Exception {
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
        public static void main(String[] args) throws Exception {
            String output = "logLevelOverrides=" + new TreeMap<>(ConfigurationProperties.logLevelOverrides()) + "\n" +
                "proxyPass=" + describe(ConfigurationProperties.proxyPass()) + "\n" +
                "unrecognised=" + ConfigurationProperties.unrecognisedConfiguration().stream()
                .map(ConfigurationProperties.UnrecognisedProperty::getName)
                .collect(Collectors.toList()) + "\n";
            System.out.write(output.getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }
    }
}
