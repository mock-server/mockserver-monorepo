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
 * maxOpenAPISchemaGrowth, maxOpenAPIReferenceGrowth, minOpenAPIGrowthCharacters, maxOpenAPILoadCpuSeconds and
 * openAPICacheHeapPercentage: their
 * defaults, every way of setting them, and the handling of a bad value. Mutates system properties, so it runs in the
 * sequential phase.
 */
public class OpenAPIExpansionLimitsConfigurationTest {

    private static final String SCHEMA_GROWTH = "mockserver.maxOpenAPISchemaGrowth";
    private static final String REFERENCE_GROWTH = "mockserver.maxOpenAPIReferenceGrowth";
    private static final String MINIMUM = "mockserver.minOpenAPIGrowthCharacters";
    private static final String CACHE_HEAP_PERCENTAGE = "mockserver.openAPICacheHeapPercentage";
    private static final String LOAD_CPU_SECONDS = "mockserver.maxOpenAPILoadCpuSeconds";
    private static final String[] KEYS = {SCHEMA_GROWTH, REFERENCE_GROWTH, MINIMUM, CACHE_HEAP_PERCENTAGE, LOAD_CPU_SECONDS};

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

    @Test
    public void shouldDefaultTheCacheHeapPercentageToAnEighthOfTheHeap() {
        assertThat(new Configuration().openAPICacheHeapPercentage(), is(12.5));
        assertThat(ConfigurationProperties.openAPICacheHeapPercentage(), is(12.5));
    }

    @Test
    public void shouldSetTheCacheHeapPercentageEveryWay() {
        ConfigurationProperties.openAPICacheHeapPercentage(20.5);
        assertThat(System.getProperty(CACHE_HEAP_PERCENTAGE), is("20.5"));
        assertThat(new Configuration().openAPICacheHeapPercentage(), is(20.5));

        Configuration configuration = new Configuration().openAPICacheHeapPercentage(30.0);
        assertThat(configuration.openAPICacheHeapPercentage(), is(30.0));
        assertThat(new ConfigurationDTO(configuration).buildObject().openAPICacheHeapPercentage(), is(30.0));
        Configuration updated = new Configuration();
        new ConfigurationDTO().setOpenAPICacheHeapPercentage(40.0).applyTo(updated);
        assertThat(updated.openAPICacheHeapPercentage(), is(40.0));
    }

    @Test
    public void shouldRefuseACacheHeapPercentageOutsideAboveZeroToOneHundred() {
        for (Double invalid : new Double[]{0.0, -1.0, 100.5, Double.NaN}) {
            assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().openAPICacheHeapPercentage(invalid)).getMessage(),
                is("openAPICacheHeapPercentage must be above 0 and at most 100, got: " + invalid));
            assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setOpenAPICacheHeapPercentage(invalid).buildObject()).getMessage(),
                startsWith("openAPICacheHeapPercentage must be above 0 and at most 100"));
        }
        assertThat(new Configuration().openAPICacheHeapPercentage(100.0).openAPICacheHeapPercentage(), is(100.0));
    }

    @Test
    public void shouldReadAnInvalidCacheHeapPercentageAsTheDefault() throws Exception {
        for (String invalid : new String[]{"0", "101", "an eighth", "NaN"}) {
            System.setProperty(CACHE_HEAP_PERCENTAGE, invalid);
            clearCacheEntry(CACHE_HEAP_PERCENTAGE);

            assertThat(invalid, new Configuration().openAPICacheHeapPercentage(), is(12.5));
        }
    }

    @Test
    public void shouldSetTheLoadCpuSecondsEveryWayWithZeroForNoLimit() {
        assertThat(new Configuration().maxOpenAPILoadCpuSeconds(), is(120L));
        assertThat(ConfigurationProperties.maxOpenAPILoadCpuSeconds(), is(120L));

        ConfigurationProperties.maxOpenAPILoadCpuSeconds(0);
        assertThat(System.getProperty(LOAD_CPU_SECONDS), is("0"));
        assertThat(new Configuration().maxOpenAPILoadCpuSeconds(), is(0L));

        Configuration configuration = new Configuration().maxOpenAPILoadCpuSeconds(30L);
        assertThat(new ConfigurationDTO(configuration).buildObject().maxOpenAPILoadCpuSeconds(), is(30L));
        Configuration updated = new Configuration();
        new ConfigurationDTO().setMaxOpenAPILoadCpuSeconds(45L).applyTo(updated);
        assertThat(updated.maxOpenAPILoadCpuSeconds(), is(45L));
    }

    @Test
    public void shouldRefuseANegativeLoadCpuSecondsAndReadAnInvalidOneAsTheDefault() throws Exception {
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPILoadCpuSeconds(-1L)).getMessage(),
            is("maxOpenAPILoadCpuSeconds must be 0 or more, got: -1"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPILoadCpuSeconds(-1L).buildObject()).getMessage(),
            startsWith("maxOpenAPILoadCpuSeconds must be 0 or more"));
        for (String invalid : new String[]{"-1", "two minutes", "1.5"}) {
            System.setProperty(LOAD_CPU_SECONDS, invalid);
            clearCacheEntry(LOAD_CPU_SECONDS);

            assertThat(invalid, new Configuration().maxOpenAPILoadCpuSeconds(), is(120L));
        }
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
