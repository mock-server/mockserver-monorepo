package org.mockserver.configuration;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import org.junit.Test;
import org.mockserver.authentication.authorization.ControlPlaneRole;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Delay;
import org.mockserver.model.ProxyPassMapping;
import org.mockserver.serialization.ConfigurationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.model.ConfigurationDTO;
import org.mockserver.serialization.model.DelayDTO;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.ProxyPassMapping.proxyPass;

/**
 * The JSON that {@code GET /mockserver/configuration} returns can be saved and used again, both as a
 * JSON property file and as the body of {@code PUT /mockserver/configuration}.
 */
// @ParallelStateGuardSuppress: builds instance Configurations only; every property file is read in a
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
    // a dn: match holds "," and "=", which the property form also uses to separate the match from its namespaces
    private static final Map<String, Set<String>> NAMESPACE_MAPPING = namespaceMapping();
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final Pattern CONFIGURATION_LINE = Pattern.compile("^configuration=(.*)$", Pattern.MULTILINE);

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
    public void shouldReloadEveryFieldOfGetOutputAsJsonPropertyFile() throws Exception {
        JsonNode defaults = reloadedConfiguration(runProbe("{}", Map.of()));
        ConfigurationDTO filled = new ConfigurationDTO();
        List<BeanPropertyDefinition> properties = serializedProperties();
        for (BeanPropertyDefinition property : properties) {
            Object value = differentValue(property, defaults.get(property.getName()));
            property.getSetter().getAnnotated().invoke(filled, value);
        }
        assertThat(properties.size(), greaterThan(250));
        String getOutput = OBJECT_MAPPER.writeValueAsString(filled);
        JsonNode saved = OBJECT_MAPPER.readTree(getOutput);

        String output = runProbe(getOutput, Map.of());
        JsonNode reloaded = reloadedConfiguration(output);

        List<String> notReloaded = new ArrayList<>();
        for (BeanPropertyDefinition property : properties) {
            String name = property.getName();
            boolean unordered = property.getPrimaryType().isTypeOrSubTypeOf(Set.class);
            JsonNode before = saved.get(name);
            JsonNode after = reloaded.get(name);
            if (before == null) {
                notReloaded.add(name + " is missing from the GET output");
            } else if (before.isTextual() && before.asText().contains(ConfigurationProperties.REDACTED_VALUE)) {
                // a masked credential is not reloaded, so it comes back unset rather than as the mask
                if (after != null) {
                    notReloaded.add(name + " reloaded as " + after + " from the mask " + before);
                }
            } else if (!sameValue(before, after, unordered)) {
                notReloaded.add(name + " saved as " + before + " but reloaded as " + after);
            } else if (sameValue(before, defaults.get(name), unordered)) {
                notReloaded.add(name + " was saved at its default " + before + ", so its reload proves nothing");
            }
        }
        assertThat("each GET /mockserver/configuration field must load back from a JSON property file to the value it was saved with: "
            + notReloaded, notReloaded, is(empty()));
        assertThat(output, containsString("unrecognised=[]\n"));
    }

    @Test
    public void shouldReloadControlPlaneNamespaceMappingFromGetOutputAsJsonPropertyFile() throws Exception {
        String getOutput = serializer.serialize(configuration().logLevel("INFO").controlPlaneNamespaceMapping(NAMESPACE_MAPPING));

        JsonNode reloaded = reloadedConfiguration(runProbe(getOutput, Map.of()));

        assertThat(reloaded.get("controlPlaneNamespaceMapping"), is(OBJECT_MAPPER.readTree(getOutput).get("controlPlaneNamespaceMapping")));
        Map<String, Set<String>> mapping = OBJECT_MAPPER.convertValue(reloaded.get("controlPlaneNamespaceMapping"),
            OBJECT_MAPPER.getTypeFactory().constructMapType(LinkedHashMap.class, OBJECT_MAPPER.constructType(String.class),
                OBJECT_MAPPER.getTypeFactory().constructCollectionType(LinkedHashSet.class, String.class)));
        assertThat(mapping, is(NAMESPACE_MAPPING));
    }

    @Test
    public void shouldIgnoreMaskedCredentialsInPropertyFileSoEnvironmentSuppliesThem() throws Exception {
        String getOutput = serializer.serialize(configuration()
            .logLevel("INFO")
            .llmApiKey("sk-held-llm-key")
            .prometheusRemoteWriteBearerToken("held-bearer-token")
            .prometheusRemoteWriteBasicAuthPassword("held-basic-password")
            .prometheusRemoteWriteHeaders("Api-Key=held-header-key,X-Scope-OrgID=tenant-a")
            .llmBackendsConfig("{\"backends\":[{\"name\":\"primary\",\"provider\":\"openai\",\"apiKey\":\"sk-held-backend-key\"}]}")
            .maxExpectations(4321));
        assertThat(getOutput, not(containsString("held")));
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MOCKSERVER_LLM_API_KEY", "env-llm-key");
        environment.put("MOCKSERVER_PROMETHEUS_REMOTE_WRITE_BEARER_TOKEN", "env-bearer-token");
        environment.put("MOCKSERVER_PROMETHEUS_REMOTE_WRITE_HEADERS", "Api-Key=env-header-key");
        environment.put("MOCKSERVER_LLM_BACKENDS_CONFIG", "/env/backends.json");

        String output = runProbe(getOutput, environment);

        assertThat(output, containsString("llmApiKey=env-llm-key\n"));
        assertThat(output, containsString("prometheusRemoteWriteBearerToken=env-bearer-token\n"));
        assertThat(output, containsString("prometheusRemoteWriteBasicAuthPassword=\n"));
        assertThat(output, containsString("prometheusRemoteWriteHeaders=Api-Key=env-header-key\n"));
        assertThat(output, containsString("llmBackendsConfig=/env/backends.json\n"));
        assertThat(output, containsString("maxExpectations=4321\n"));
        for (String property : List.of("llmApiKey", "prometheusRemoteWriteBearerToken", "prometheusRemoteWriteBasicAuthPassword", "prometheusRemoteWriteHeaders", "llmBackendsConfig")) {
            assertThat(property, occurrences(output, "ignoring mockserver." + property + " in property file"), is(1));
        }
        // the warning names the property, never what the file held around the mask
        assertThat(output, not(containsString("X-Scope-OrgID")));
        assertThat(output, not(containsString("primary")));
    }

    @Test
    public void shouldIgnoreMaskedCredentialsInPropertiesFileSoEnvironmentSuppliesThem() throws Exception {
        String mask = ConfigurationProperties.REDACTED_VALUE;
        String propertiesFile = "mockserver.llmApiKey=" + mask + "\n"
            + "mockserver.prometheusRemoteWriteBearerToken=" + mask + "\n"
            + "mockserver.prometheusRemoteWriteHeaders=Api-Key=" + mask + ",X-Scope-OrgID=tenant-a\n"
            + "mockserver.maxExpectations=4321\n";
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("MOCKSERVER_LLM_API_KEY", "env-llm-key");
        environment.put("MOCKSERVER_PROMETHEUS_REMOTE_WRITE_HEADERS", "Api-Key=env-header-key");

        String output = runProbe(propertiesFile, ".properties", environment);

        assertThat(output, containsString("llmApiKey=env-llm-key\n"));
        assertThat(output, containsString("prometheusRemoteWriteBearerToken=\n"));
        assertThat(output, containsString("prometheusRemoteWriteHeaders=Api-Key=env-header-key\n"));
        assertThat(output, containsString("maxExpectations=4321\n"));
        for (String property : List.of("llmApiKey", "prometheusRemoteWriteBearerToken", "prometheusRemoteWriteHeaders")) {
            assertThat(property, occurrences(output, "ignoring mockserver." + property + " in property file"), is(1));
        }
        assertThat(output, not(containsString("X-Scope-OrgID")));
    }

    @Test
    public void shouldReadConnectionDelayFromEnvironmentVariable() throws Exception {
        DelayDTO delay = new DelayDTO(Delay.uniform(TimeUnit.MILLISECONDS, 5, 25));

        JsonNode reloaded = reloadedConfiguration(runProbe("{}", Map.of("MOCKSERVER_CONNECTION_DELAY", OBJECT_MAPPER.writeValueAsString(delay))));

        assertThat(OBJECT_MAPPER.treeToValue(reloaded.get("connectionDelay"), DelayDTO.class), is(delay));
    }

    @Test
    public void shouldReloadGetOutputThroughPut() throws Exception {
        String getOutput = getOutput();

        // as HttpRequestHandler reads a PUT /mockserver/configuration body
        ConfigurationDTO putBody = OBJECT_MAPPER.readValue(getOutput, ConfigurationDTO.class);
        Configuration reloaded = configuration();
        putBody.applyTo(reloaded);

        assertThat(reloaded.logLevelOverrides(), is(LOG_LEVEL_OVERRIDES));
        assertThat(reloaded.proxyPassMappings(), is(PROXY_PASS_MAPPINGS));
        JsonNode before = OBJECT_MAPPER.readTree(getOutput);
        JsonNode after = OBJECT_MAPPER.readTree(serializer.serialize(reloaded));
        assertThat(after.get("logLevelOverrides"), is(before.get("logLevelOverrides")));
        assertThat(after.get("proxyPassMappings"), is(before.get("proxyPassMappings")));
    }

    private static Map<String, Set<String>> namespaceMapping() {
        Map<String, Set<String>> mapping = new LinkedHashMap<>();
        mapping.put("scope:team-a", new LinkedHashSet<>(List.of("payments", "refunds")));
        mapping.put("dn:CN=ci-bot,OU=QA,O=Acme", new LinkedHashSet<>(List.of("search")));
        mapping.put("scope:platform-admins", new LinkedHashSet<>(List.of(ConfigurationProperties.ANY_NAMESPACE)));
        return mapping;
    }

    // every field GET /mockserver/configuration writes that a PUT body can also set
    private static List<BeanPropertyDefinition> serializedProperties() {
        JavaType type = OBJECT_MAPPER.constructType(ConfigurationDTO.class);
        BeanDescription description = OBJECT_MAPPER.getSerializationConfig().introspect(type);
        List<BeanPropertyDefinition> properties = new ArrayList<>();
        for (BeanPropertyDefinition property : description.findProperties()) {
            if (property.hasGetter()) {
                assertThat(property.getName() + " is written by GET but has no setter", property.hasSetter(), is(true));
                properties.add(property);
            }
        }
        return properties;
    }

    /**
     * A value for one field that differs from its default and that its property accepts. A field whose
     * property checks its value more than its type does is listed by name.
     */
    private static Object differentValue(BeanPropertyDefinition property, JsonNode defaultValue) {
        String name = property.getName();
        switch (name) {
            case "logLevel":
                return "WARN";
            case "logLevelOverrides":
                return LOG_LEVEL_OVERRIDES;
            case "proxyPassMappings":
                return PROXY_PASS_MAPPINGS;
            case "controlPlaneScopeMapping":
                return new LinkedHashMap<>(Map.of("platform-admins", ControlPlaneRole.ADMIN, "viewers", ControlPlaneRole.READ));
            case "controlPlaneNamespaceMapping":
                return NAMESPACE_MAPPING;
            case "connectionDelay":
                return new DelayDTO(Delay.uniform(TimeUnit.MILLISECONDS, 5, 25));
            case "prometheusRemoteWriteHeaders":
                return "X-Scope-OrgID=tenant-a,X-Team=platform";
            case "forwardProxyTLSX509CertificatesTrustManagerType":
                return "CUSTOM";
            case "binaryMessageFraming":
                return "POSTGRESQL";
            case "binaryMessageLengthPrefixByteOrder":
                return "LITTLE_ENDIAN";
            case "binaryMessageLengthPrefixBytes":
                return 2;
            case "ringBufferSize":
                // read back rounded up to a power of two
                return defaultValue.asInt() * 2;
            case "forwardHttpProxy":
            case "forwardHttpsProxy":
            case "forwardSocksProxy":
                return "proxy.example:3128";
            case "proxyProtocolTrustedSources":
                return "10.20.30.0/24";
            case "driftAlertSeverityThreshold":
                return "WARNING";
            default:
                break;
        }
        Class<?> type = property.getPrimaryType().getRawClass();
        if (type == Boolean.class) {
            return defaultValue == null || !defaultValue.asBoolean();
        }
        if (type == Integer.class) {
            return defaultValue == null ? 7 : defaultValue.asInt() + 1;
        }
        if (type == Long.class) {
            return defaultValue == null ? 7L : defaultValue.asLong() + 1;
        }
        if (type == Double.class) {
            return defaultValue == null || defaultValue.asDouble() <= 0 ? 0.5 : defaultValue.asDouble() / 2;
        }
        if (type == String.class) {
            return "distinctive-" + name;
        }
        if (Set.class.isAssignableFrom(type)) {
            return new LinkedHashSet<>(List.of(name + "-a", name + "-b"));
        }
        if (List.class.isAssignableFrom(type)) {
            return List.of(name + "-a", name + "-b");
        }
        if (Map.class.isAssignableFrom(type)) {
            return new LinkedHashMap<>(Map.of(name + "-a", "first", name + "-b", "second"));
        }
        throw new AssertionError("no value for GET /mockserver/configuration field " + name + " of type " + property.getPrimaryType()
            + ": add one to differentValue so the field is checked");
    }

    // a Set field may reload in another order, so its items are compared as a set; any other value in order
    private static boolean sameValue(JsonNode a, JsonNode b, boolean unordered) {
        if (a == null || b == null) {
            return a == b;
        }
        if (unordered && a.isArray() && b.isArray() && a.size() == b.size()) {
            Set<JsonNode> first = new HashSet<>();
            a.forEach(first::add);
            Set<JsonNode> second = new HashSet<>();
            b.forEach(second::add);
            return first.equals(second);
        }
        return a.equals(b);
    }

    private static int occurrences(String text, String substring) {
        int count = 0;
        for (int index = text.indexOf(substring); index >= 0; index = text.indexOf(substring, index + 1)) {
            count++;
        }
        return count;
    }

    private static JsonNode reloadedConfiguration(String output) throws Exception {
        Matcher matcher = CONFIGURATION_LINE.matcher(output);
        assertThat(output, matcher.find(), is(true));
        return OBJECT_MAPPER.readTree(matcher.group(1));
    }

    private static String runProbe(String propertyFileContent, Map<String, String> environment) throws Exception {
        return runProbe(propertyFileContent, ".json", environment);
    }

    private static String runProbe(String propertyFileContent, String propertyFileSuffix, Map<String, String> environment) throws Exception {
        Path propertyFile = Files.createTempFile("mockserver-configuration-get-output", propertyFileSuffix);
        try {
            Files.write(propertyFile, propertyFileContent.getBytes(StandardCharsets.UTF_8));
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
                assertThat(output, process.exitValue(), is(0));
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
        public static void main(String[] args) throws Exception {
            ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            String configuration = objectMapper.writeValueAsString(objectMapper.readTree(
                new ConfigurationSerializer(new MockServerLogger()).serialize(configuration())));
            Map<String, String> values = new TreeMap<>(Map.of(
                "llmApiKey", ConfigurationProperties.llmApiKey(),
                "prometheusRemoteWriteBearerToken", ConfigurationProperties.prometheusRemoteWriteBearerToken(),
                "prometheusRemoteWriteBasicAuthPassword", ConfigurationProperties.prometheusRemoteWriteBasicAuthPassword(),
                "prometheusRemoteWriteHeaders", ConfigurationProperties.prometheusRemoteWriteHeaders(),
                "llmBackendsConfig", ConfigurationProperties.llmBackendsConfig(),
                "maxExpectations", String.valueOf(ConfigurationProperties.maxExpectations())
            ));
            StringBuilder output = new StringBuilder("configuration=" + configuration + "\n");
            values.forEach((name, value) -> output.append(name).append('=').append(value).append('\n'));
            output.append("unrecognised=").append(ConfigurationProperties.unrecognisedConfiguration().stream()
                .map(ConfigurationProperties.UnrecognisedProperty::getName)
                .collect(Collectors.toList())).append('\n');
            System.out.write(output.toString().getBytes(StandardCharsets.UTF_8));
            System.out.flush();
        }
    }
}
