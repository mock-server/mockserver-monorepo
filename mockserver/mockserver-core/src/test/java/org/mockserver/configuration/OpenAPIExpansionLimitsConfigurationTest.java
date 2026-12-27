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
 * maxOpenAPISchemaGrowth, maxOpenAPIReferenceGrowth and minOpenAPIGrowthCharacters: their defaults, every way of
 * setting them, and the handling of a bad value. Mutates system properties, so it runs in the sequential phase.
 */
public class OpenAPIExpansionLimitsConfigurationTest {

    private static final String SCHEMA_GROWTH = "mockserver.maxOpenAPISchemaGrowth";
    private static final String REFERENCE_GROWTH = "mockserver.maxOpenAPIReferenceGrowth";
    private static final String MINIMUM = "mockserver.minOpenAPIGrowthCharacters";
    private static final String[] KEYS = {SCHEMA_GROWTH, REFERENCE_GROWTH, MINIMUM};

    @Before
    @After
    public void resetProperties() throws Exception {
        for (String key : KEYS) {
            System.clearProperty(key);
            clearCacheEntry(key);
            clearProgrammaticallySetKey(key);
        }
    }

    @Test
    public void shouldDefault() {
        Configuration unset = new Configuration();

        assertThat(unset.maxOpenAPISchemaGrowth(), is(64L));
        assertThat(unset.maxOpenAPIReferenceGrowth(), is(64L));
        assertThat(unset.minOpenAPIGrowthCharacters(), is(2_000_000L));
        assertThat(ConfigurationProperties.maxOpenAPISchemaGrowth(), is(64L));
        assertThat(ConfigurationProperties.maxOpenAPIReferenceGrowth(), is(64L));
        assertThat(ConfigurationProperties.minOpenAPIGrowthCharacters(), is(2_000_000L));
    }

    @Test
    public void shouldReadTheSystemPropertiesTheSetterWrites() {
        ConfigurationProperties.maxOpenAPISchemaGrowth(11);
        ConfigurationProperties.maxOpenAPIReferenceGrowth(12);
        ConfigurationProperties.minOpenAPIGrowthCharacters(13);

        assertThat(System.getProperty(SCHEMA_GROWTH), is("11"));
        assertThat(System.getProperty(REFERENCE_GROWTH), is("12"));
        assertThat(System.getProperty(MINIMUM), is("13"));
        Configuration unset = new Configuration();
        assertThat(unset.maxOpenAPISchemaGrowth(), is(11L));
        assertThat(unset.maxOpenAPIReferenceGrowth(), is(12L));
        assertThat(unset.minOpenAPIGrowthCharacters(), is(13L));
    }

    @Test
    public void shouldPreferTheInstanceValueAndCarryItThroughTheRestApi() {
        ConfigurationProperties.maxOpenAPISchemaGrowth(11);
        Configuration configuration = new Configuration()
            .maxOpenAPISchemaGrowth(21L)
            .maxOpenAPIReferenceGrowth(22L)
            .minOpenAPIGrowthCharacters(23L);

        Configuration roundTripped = new ConfigurationDTO(configuration).buildObject();
        assertThat(roundTripped.maxOpenAPISchemaGrowth(), is(21L));
        assertThat(roundTripped.maxOpenAPIReferenceGrowth(), is(22L));
        assertThat(roundTripped.minOpenAPIGrowthCharacters(), is(23L));

        Configuration updated = new Configuration();
        new ConfigurationDTO().setMinOpenAPIGrowthCharacters(31L).applyTo(updated);
        assertThat(updated.minOpenAPIGrowthCharacters(), is(31L));
        assertThat(updated.maxOpenAPISchemaGrowth(), is(11L));
    }

    @Test
    public void shouldRefuseAValueBelowOneFromTheSettersAndTheRestApi() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPISchemaGrowth(0L)).getMessage(),
            is("maxOpenAPISchemaGrowth must be 1 or more, got: 0"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPIReferenceGrowth(-1L)).getMessage(),
            is("maxOpenAPIReferenceGrowth must be 1 or more, got: -1"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().minOpenAPIGrowthCharacters(0L)).getMessage(),
            is("minOpenAPIGrowthCharacters must be 1 or more, got: 0"));

        Configuration target = new Configuration().maxOpenAPISchemaGrowth(5L);
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPISchemaGrowth(0L).applyTo(target)).getMessage(),
            startsWith("maxOpenAPISchemaGrowth must be 1 or more"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPIReferenceGrowth(-5L).buildObject()).getMessage(),
            startsWith("maxOpenAPIReferenceGrowth must be 1 or more"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMinOpenAPIGrowthCharacters(0L).applyTo(target)).getMessage(),
            startsWith("minOpenAPIGrowthCharacters must be 1 or more"));
        assertThat(target.maxOpenAPISchemaGrowth(), is(5L));
    }

    @Test
    public void shouldFallBackToTheDefaultForAnInvalidSystemProperty() throws Exception {
        System.setProperty(SCHEMA_GROWTH, "0");
        System.setProperty(REFERENCE_GROWTH, "-20");
        System.setProperty(MINIMUM, "two million");
        for (String key : KEYS) {
            clearCacheEntry(key);
        }

        Configuration unset = new Configuration();
        assertThat(unset.maxOpenAPISchemaGrowth(), is(64L));
        assertThat(unset.maxOpenAPIReferenceGrowth(), is(64L));
        assertThat(unset.minOpenAPIGrowthCharacters(), is(2_000_000L));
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
