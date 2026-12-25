package org.mockserver.configuration;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.serialization.model.ConfigurationDTO;

import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;

/**
 * maxGrpcConversionMemoryFactor and maxGrpcConversionJsonFactor: their defaults, every way of setting them, and
 * the handling of a bad value. Mutates system properties, so it runs in the sequential phase.
 */
public class GrpcConversionLimitsConfigurationTest {

    private static final String MEMORY = "mockserver.maxGrpcConversionMemoryFactor";
    private static final String JSON = "mockserver.maxGrpcConversionJsonFactor";
    private static final String[] KEYS = {MEMORY, JSON};

    @Before
    @After
    public void resetProperties() throws Exception {
        for (String key : KEYS) {
            System.clearProperty(key);
            clearCacheEntry(key);
            clearProgrammaticallySetKey(key);
        }
        // so the defaults memoised by a Configuration are read again
        java.lang.reflect.Method clearProperty = ConfigurationProperties.class.getDeclaredMethod("clearProperty", String.class);
        clearProperty.setAccessible(true);
        clearProperty.invoke(null, MEMORY);
    }

    @Test
    public void shouldDefaultTo128And32() {
        assertThat(new Configuration().maxGrpcConversionMemoryFactor(), is(128L));
        assertThat(new Configuration().maxGrpcConversionJsonFactor(), is(32L));
        assertThat(ConfigurationProperties.maxGrpcConversionMemoryFactor(), is(128L));
        assertThat(ConfigurationProperties.maxGrpcConversionJsonFactor(), is(32L));
    }

    @Test
    public void shouldReadTheSystemPropertiesTheSetterWrites() {
        ConfigurationProperties.maxGrpcConversionMemoryFactor(11);
        ConfigurationProperties.maxGrpcConversionJsonFactor(12);

        assertThat(System.getProperty(MEMORY), is("11"));
        assertThat(System.getProperty(JSON), is("12"));
        assertThat(new Configuration().maxGrpcConversionMemoryFactor(), is(11L));
        assertThat(new Configuration().maxGrpcConversionJsonFactor(), is(12L));
    }

    @Test
    public void shouldReadAPropertyChangedAfterTheDefaultWasRead() {
        Configuration configuration = new Configuration();
        long floor = configuration.maxGrpcMessageSize() / 64;
        assertThat(configuration.maxGrpcConversionMemoryFactor(), is(128L));
        assertThat(org.mockserver.grpc.GrpcConversionBudget.forMessage(10, null).memoryLimit(), is(floor * 128));

        ConfigurationProperties.maxGrpcConversionMemoryFactor(7);
        ConfigurationProperties.maxGrpcConversionJsonFactor(5);

        assertThat(configuration.maxGrpcConversionMemoryFactor(), is(7L));
        assertThat(configuration.maxGrpcConversionJsonFactor(), is(5L));
        assertThat(org.mockserver.grpc.GrpcConversionBudget.forMessage(10, null).memoryLimit(), is(floor * 7));
        assertThat(org.mockserver.grpc.GrpcConversionBudget.forMessage(10, configuration).jsonLimit(), is(floor * 5));
    }

    @Test
    public void shouldPreferTheInstanceValueAndCarryItThroughTheRestApi() {
        ConfigurationProperties.maxGrpcConversionMemoryFactor(11);
        Configuration configuration = new Configuration().maxGrpcConversionMemoryFactor(21L).maxGrpcConversionJsonFactor(22L);

        Configuration roundTripped = new ConfigurationDTO(configuration).buildObject();
        assertThat(roundTripped.maxGrpcConversionMemoryFactor(), is(21L));
        assertThat(roundTripped.maxGrpcConversionJsonFactor(), is(22L));

        Configuration updated = new Configuration();
        new ConfigurationDTO().setMaxGrpcConversionJsonFactor(31L).applyTo(updated);
        assertThat(updated.maxGrpcConversionJsonFactor(), is(31L));
        assertThat(updated.maxGrpcConversionMemoryFactor(), is(11L));
    }

    @Test
    public void shouldRefuseAValueBelowOneFromTheSettersAndTheRestApi() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxGrpcConversionMemoryFactor(0L)).getMessage(),
            is("maxGrpcConversionMemoryFactor must be 1 or more, got: 0"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxGrpcConversionJsonFactor(-1L)).getMessage(),
            is("maxGrpcConversionJsonFactor must be 1 or more, got: -1"));

        Configuration target = new Configuration().maxGrpcConversionMemoryFactor(5L);
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxGrpcConversionMemoryFactor(0L).applyTo(target)).getMessage(),
            startsWith("maxGrpcConversionMemoryFactor must be 1 or more"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxGrpcConversionJsonFactor(0L).buildObject()).getMessage(),
            startsWith("maxGrpcConversionJsonFactor must be 1 or more"));
        // a refused PUT changes nothing
        assertThat(target.maxGrpcConversionMemoryFactor(), is(5L));
    }

    @Test
    public void shouldFallBackToTheDefaultForAnInvalidSystemProperty() throws Exception {
        System.setProperty(MEMORY, "0");
        System.setProperty(JSON, "lots");
        for (String key : KEYS) {
            clearCacheEntry(key);
        }

        assertThat(new Configuration().maxGrpcConversionMemoryFactor(), is(128L));
        assertThat(new Configuration().maxGrpcConversionJsonFactor(), is(32L));
    }

    @SuppressWarnings("unchecked")
    private static void clearCacheEntry(String key) throws Exception {
        java.lang.reflect.Field cacheField = ConfigurationProperties.class.getDeclaredField("propertyCache");
        cacheField.setAccessible(true);
        Object cache = cacheField.get(null);
        if (cache instanceof Map) {
            ((Map<String, String>) cache).remove(key);
        }
    }

    @SuppressWarnings("unchecked")
    private static void clearProgrammaticallySetKey(String key) throws Exception {
        java.lang.reflect.Field keysField = ConfigurationProperties.class.getDeclaredField("programmaticallySetKeys");
        keysField.setAccessible(true);
        Object keys = keysField.get(null);
        if (keys instanceof Set) {
            ((Set<String>) keys).remove(key);
        }
    }
}
