package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.authorization.ControlPlaneNamespaceBinding;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.mock.action.http.TemplatedFileBodyRefusalAccess;
import org.mockserver.model.StringBody;
import org.mockserver.templates.engine.TemplateRenderScope;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeImmutableCollectionsAreNotInstrumented;

/**
 * With {@code controlPlaneNamespaceMapping} set as a property, in either format, the checks every mocked response and
 * template render make allocate nothing once the value has been parsed: asking whether a mapping is set, entering
 * and leaving a template's render scope, an engine's shared-state check, and the check of a rendered body for a FILE
 * body. Sets the JVM-wide property, so it runs in the sequential phase.
 */
public class NamespaceIsolationConfiguredCostTest {

    private static final String PROPERTY = "mockserver.controlPlaneNamespaceMapping";
    private static final int OPERATIONS = 200_000;
    // the least of several measurements: background work can only add bytes, never remove the code's own
    private static final int ATTEMPTS = 3;
    private static volatile Object sink;

    private interface Operation {
        void run();
    }

    @After
    public void clearMappingAfterEachTest() throws Exception {
        clearMapping();
    }

    private static void clearMapping() throws Exception {
        System.clearProperty(PROPERTY);
        Map<?, ?> cache = (Map<?, ?>) propertyCacheField("propertyCache");
        if (cache != null) {
            cache.remove(PROPERTY);
        }
        Set<?> keys = (Set<?>) propertyCacheField("programmaticallySetKeys");
        if (keys != null) {
            keys.remove(PROPERTY);
        }
    }

    private static Object propertyCacheField(String name) throws Exception {
        java.lang.reflect.Field field = ConfigurationProperties.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setRawProperty(String value) throws Exception {
        clearMapping();
        System.setProperty(PROPERTY, value);
    }

    private static long leastBytesPerOperation(Operation operation) {
        for (int i = 0; i < OPERATIONS; i++) {
            operation.run();
        }
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long before = allocatedBytes();
            for (int i = 0; i < OPERATIONS; i++) {
                operation.run();
            }
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
        }
        return least;
    }

    private static void assertChecksAllocateNothing(String format) {
        Configuration configuration = configuration();
        assertThat(ControlPlaneNamespaceBinding.configured(configuration), is(true));
        assertThat("the parsed mapping is reused", configuration.controlPlaneNamespaceMapping(), sameInstance(configuration.controlPlaneNamespaceMapping()));
        Expectation namespaced = new Expectation(request("/a")).withId("a").withNamespace("payments").thenRespond(response("a"));
        Expectation global = new Expectation(request("/g")).withId("g").thenRespond(response("g"));
        StringBody rendered = StringBody.exact("rendered");

        long configuredBytes = leastBytesPerOperation(() -> sink = ControlPlaneNamespaceBinding.configured(configuration));
        long namespacedScopeBytes = leastBytesPerOperation(() -> {
            Object scope = TemplateRenderScope.enter(configuration, namespaced);
            try {
                sink = TemplateRenderScope.sharedStateAllowed(null);
            } finally {
                TemplateRenderScope.exit(scope);
            }
        });
        long globalScopeBytes = leastBytesPerOperation(() -> {
            Object scope = TemplateRenderScope.enter(configuration, global);
            try {
                sink = TemplateRenderScope.sharedStateAllowed(null);
            } finally {
                TemplateRenderScope.exit(scope);
            }
        });
        long fileBodyCheckBytes = leastBytesPerOperation(() -> TemplatedFileBodyRefusalAccess.refuseIfFileBody(configuration, rendered));

        assumeImmutableCollectionsAreNotInstrumented();
        assertThat("bytes allocated per mapping check, " + format, configuredBytes, is(0L));
        assertThat("bytes allocated per namespaced render scope and shared-state check, " + format, namespacedScopeBytes, is(0L));
        assertThat("bytes allocated per administrator's render scope and shared-state check, " + format, globalScopeBytes, is(0L));
        assertThat("bytes allocated per rendered-body check, " + format, fileBodyCheckBytes, is(0L));
    }

    @Test
    public void theChecksAllocateNothingWithAPropertySetMapping() throws Exception {
        clearMapping();
        Map<String, Set<String>> mapping = new LinkedHashMap<>();
        mapping.put("scope:team-a", Set.of("payments"));
        mapping.put("user:search-ci", new LinkedHashSet<>(List.of("search", "search-ci")));
        mapping.put("dn:CN=ci,O=Acme", Set.of("orders"));
        mapping.put("scope:platform-admins", Set.of(ConfigurationProperties.ANY_NAMESPACE));
        ConfigurationProperties.controlPlaneNamespaceMapping(mapping);

        assertChecksAllocateNothing("four entries");
    }

    @Test
    public void theChecksAllocateNothingWithAJsonMapping() throws Exception {
        setRawProperty("{\"scope:team-a\":\"payments\",\"user:search-ci\":[\"search\",\"search-ci\"]}");

        assertChecksAllocateNothing("JSON");
    }

    @Test
    public void aChangedValueIsParsedAgainAndAMalformedOneFailsOnEveryRead() throws Exception {
        setRawProperty("scope:team-a=payments");
        assertThat(configuration().controlPlaneNamespaceMapping().get("scope:team-a"), is(Set.of("payments")));

        setRawProperty("scope:team-a=orders");
        assertThat(configuration().controlPlaneNamespaceMapping().get("scope:team-a"), is(Set.of("orders")));

        setRawProperty("team-a");
        IllegalArgumentException first = assertThrows(IllegalArgumentException.class, () -> configuration().controlPlaneNamespaceMapping());
        IllegalArgumentException second = assertThrows(IllegalArgumentException.class, () -> configuration().controlPlaneNamespaceMapping());
        assertThat(second.getMessage(), is(first.getMessage()));
        assertThat("a malformed mapping counts as set", ControlPlaneNamespaceBinding.configured(configuration()), is(true));
    }
}
