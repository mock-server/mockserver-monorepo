package org.mockserver.springtest;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.logging.MockServerLogger;
import org.slf4j.event.Level;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Every {@link Configuration} setter must either take effect when given as a {@code mockserver.*} property of
 * {@code @MockServerTest} / {@code @MockServerInstance}, or be listed as one that cannot.
 */
public class MockServerPropertyCustomizerPassThroughTest {

    // a value the generic rules below cannot produce, because the setter validates its format
    private static final Map<String, String> SAMPLE_OVERRIDES = new HashMap<>();

    static {
        SAMPLE_OVERRIDES.put("logLevel", "WARN");
        SAMPLE_OVERRIDES.put("forwardHttpProxy", "proxy.example.com:3128");
        SAMPLE_OVERRIDES.put("forwardHttpsProxy", "proxy.example.com:3129");
        SAMPLE_OVERRIDES.put("forwardSocksProxy", "proxy.example.com:1085");
        SAMPLE_OVERRIDES.put("controlPlaneScopeMapping", "mockserver.admin=admin");
        SAMPLE_OVERRIDES.put("controlPlaneNamespaceMapping", "scope:team-a=payments,refunds;dn:CN=ci,O=Acme=ci");
        SAMPLE_OVERRIDES.put("binaryMessageLengthPrefixBytes", "2");
        SAMPLE_OVERRIDES.put("forwardProxyAllowedHosts", "*.example.com");
        SAMPLE_OVERRIDES.put("forwardProxyDeniedHosts", "*.example.org");
        SAMPLE_OVERRIDES.put("proxyProtocolTrustedSources", "10.0.0.0/8");
    }

    @Test
    public void shouldApplyEveryConfigurationSetterOrListItAsUnsupported() throws Exception {
        Configuration defaults = configuration();
        // the path properties check that the file exists, and any other string property accepts a path
        File tempFile = Files.createTempFile("pass-through", ".txt").toFile();
        tempFile.deleteOnExit();
        String existingFile = tempFile.getAbsolutePath();
        List<String> notApplied = new ArrayList<>();
        for (String name : setterNames()) {
            if (MockServerPropertyCustomizer.UNSUPPORTED_PROPERTIES.contains(name) || MockServerPropertyCustomizer.NOT_PROPERTIES.contains(name)) {
                continue;
            }
            Method getter = Configuration.class.getMethod(name);
            Object defaultValue = getter.invoke(defaults);
            String sample = SAMPLE_OVERRIDES.containsKey(name) ? SAMPLE_OVERRIDES.get(name) : sampleDifferentFrom(getter.getReturnType(), defaultValue, existingFile);
            try {
                Configuration applied = MockServerPropertyCustomizer.buildConfiguration(Collections.singletonList("mockserver." + name + "=" + sample));
                if (Objects.equals(defaultValue, getter.invoke(applied))) {
                    notApplied.add("mockserver." + name + "=" + sample);
                }
            } catch (RuntimeException e) {
                notApplied.add("mockserver." + name + "=" + sample + " threw " + e);
            }
        }
        assertThat("each of these must be applied, or added to UNSUPPORTED_PROPERTIES / NOT_PROPERTIES and to the @MockServerTest docs", notApplied, is(empty()));
    }

    @Test
    public void shouldListOnlyRealSettersAsUnsupported() {
        Set<String> setters = setterNames();
        for (String name : MockServerPropertyCustomizer.NOT_PROPERTIES) {
            assertThat(name, setters.contains(name), is(true));
        }
        assertThat(setters, hasItems("logLevelOverrides", "controlPlaneJWTAuthenticationMatchingClaims", "proxyPassMappings"));
    }

    @Test
    public void shouldEnforceAMaximumRequestBodySizeGivenAsAProperty() throws Exception {
        ClientAndServer server = ClientAndServer.startClientAndServer(
            MockServerPropertyCustomizer.buildConfiguration(Collections.singletonList("mockserver.maxRequestBodySize=10")), 0);
        try {
            URI upload = URI.create("http://localhost:" + server.getPort() + "/upload");

            assertThat(send(HttpRequest.newBuilder(upload).POST(HttpRequest.BodyPublishers.ofString("x".repeat(1000)))).statusCode(), is(413));
            // a body within the limit reaches matching, and nothing matches it
            assertThat(send(HttpRequest.newBuilder(upload).POST(HttpRequest.BodyPublishers.ofString("x"))).statusCode(), is(404));
        } finally {
            server.stop();
        }
    }

    @Test
    public void shouldRequireDataPlaneAuthenticationGivenAsProperties() throws Exception {
        ClientAndServer server = ClientAndServer.startClientAndServer(
            MockServerPropertyCustomizer.buildConfiguration(Arrays.asList(
                "mockserver.dataPlaneAuthenticationRequired=true",
                "mockserver.dataPlaneBearerAuthenticationToken=pass-through-token"
            )), 0);
        try {
            server.when(request().withPath("/gated")).respond(response().withBody("let through"));
            URI gated = URI.create("http://localhost:" + server.getPort() + "/gated");

            assertThat(send(HttpRequest.newBuilder(gated)).statusCode(), is(401));
            HttpResponse<String> authenticated = send(HttpRequest.newBuilder(gated).header("Authorization", "Bearer pass-through-token"));
            assertThat(authenticated.statusCode(), is(200));
            assertThat(authenticated.body(), is("let through"));
        } finally {
            server.stop();
        }
    }

    @Test
    public void shouldNameTheIgnoredKeysButNotTheirValuesWhenALaterClassAsksForOtherProperties() {
        List<String> logged = captureWarnings(() -> MockServerPropertyCustomizer.warnIfPropertiesIgnored(
            Collections.singletonList("mockserver.maxExpectations=100"),
            Arrays.asList("mockserver.maxExpectations=100", "mockserver.dataPlaneBearerAuthenticationToken=secret-value")
        ));

        assertThat(logged, hasSize(1));
        assertThat(logged.get(0), containsString("ignored: mockserver.dataPlaneBearerAuthenticationToken;"));
        assertThat(logged.get(0), not(containsString("secret-value")));
        assertThat(logged.get(0), not(containsString("maxExpectations")));
    }

    @Test
    public void shouldNotWarnWhenALaterClassAsksForTheSameOrNoProperties() {
        List<String> logged = captureWarnings(() -> {
            MockServerPropertyCustomizer.warnIfPropertiesIgnored(Collections.singletonList("mockserver.maxExpectations=100"), Collections.singletonList("mockserver.maxExpectations=100"));
            MockServerPropertyCustomizer.warnIfPropertiesIgnored(Collections.singletonList("mockserver.maxExpectations=100"), Collections.emptyList());
        });

        assertThat(logged, is(empty()));
    }

    @Test
    public void shouldWarnThatAnUnknownOrJvmWidePropertyIsIgnored() {
        List<String> logged = captureWarnings(() -> MockServerPropertyCustomizer.buildConfiguration(Collections.singletonList("mockserver.noSuchSetting=1")));

        assertThat(logged, hasSize(1));
        assertThat(logged.get(0), containsString("mockserver.noSuchSetting is ignored"));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
            .send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<String> captureWarnings(Runnable runnable) {
        List<String> logged = new CopyOnWriteArrayList<>();
        // warnings are logged only at WARN or finer, and the test JVM may run at ERROR
        Level originalLogLevel = ConfigurationProperties.logLevel();
        ConfigurationProperties.logLevel("INFO");
        MockServerLogger.setGlobalLogEventListener(entry -> {
            if (entry.getLogLevel() == Level.WARN) {
                logged.add(entry.getMessage());
            }
        });
        try {
            runnable.run();
        } finally {
            MockServerLogger.setGlobalLogEventListener(null);
            ConfigurationProperties.logLevel(originalLogLevel != null ? originalLogLevel.name() : "OFF");
        }
        return logged;
    }

    private static Set<String> setterNames() {
        Set<String> names = new TreeSet<>();
        for (Method method : Configuration.class.getMethods()) {
            if (method.getDeclaringClass() == Configuration.class
                && !Modifier.isStatic(method.getModifiers())
                && method.getReturnType() == Configuration.class
                && method.getParameterCount() == 1) {
                names.add(method.getName());
            }
        }
        return names;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String sampleDifferentFrom(Class<?> type, Object defaultValue, String existingFile) {
        if (type == Boolean.class || type == boolean.class) {
            return String.valueOf(!Boolean.TRUE.equals(defaultValue));
        } else if (type == Integer.class || type == int.class) {
            return String.valueOf(defaultValue == null ? 7 : ((Integer) defaultValue) + 1);
        } else if (type == Long.class || type == long.class) {
            return String.valueOf(defaultValue == null ? 7L : ((Long) defaultValue) + 1);
        } else if (type == Double.class || type == double.class) {
            double current = defaultValue == null ? 0.0 : (Double) defaultValue;
            return String.valueOf(current >= 0.5 ? current - 0.25 : current + 0.25);
        } else if (type.isEnum()) {
            for (Object constant : type.getEnumConstants()) {
                if (!constant.equals(defaultValue)) {
                    return ((Enum) constant).name();
                }
            }
        } else if (type == java.nio.ByteOrder.class) {
            return java.nio.ByteOrder.LITTLE_ENDIAN.equals(defaultValue) ? "BIG_ENDIAN" : "LITTLE_ENDIAN";
        } else if (Collection.class.isAssignableFrom(type) || type.isArray()) {
            return "guard-sample-one,guard-sample-two";
        } else if (type == String.class) {
            return existingFile;
        }
        throw new AssertionError("no sample value for a property of type " + type.getName() + "; add one to SAMPLE_OVERRIDES");
    }
}
