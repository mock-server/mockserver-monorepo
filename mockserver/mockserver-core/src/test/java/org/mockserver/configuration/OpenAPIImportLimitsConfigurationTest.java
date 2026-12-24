package org.mockserver.configuration;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.serialization.model.ConfigurationDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.assertThrows;

/**
 * The three maxOpenAPIImport* totals: their defaults, every way of setting them, and the handling of a bad value.
 * Mutates system properties, so it runs in the sequential phase.
 */
public class OpenAPIImportLimitsConfigurationTest {

    private static final String VALUES = "mockserver.maxOpenAPIImportExampleValues";
    private static final String CHARACTERS = "mockserver.maxOpenAPIImportExampleCharacters";
    private static final String SERIALISED = "mockserver.maxOpenAPIImportSerializedExampleCharacters";
    private static final String[] KEYS = {VALUES, CHARACTERS, SERIALISED};

    private final AtomicReference<String> reported = new AtomicReference<>();
    private final List<String> reports = new ArrayList<>();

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
    public void shouldDefaultToTheLimitsTheImportHadBefore() {
        Configuration unset = new Configuration();

        assertThat(unset.maxOpenAPIImportExampleValues(), is(2_000_000L));
        assertThat(unset.maxOpenAPIImportExampleCharacters(), is(20_000_000L));
        assertThat(unset.maxOpenAPIImportSerializedExampleCharacters(), is(20_000_000L));
        assertThat(ConfigurationProperties.maxOpenAPIImportExampleValues(), is(2_000_000L));
        assertThat(ConfigurationProperties.maxOpenAPIImportExampleCharacters(), is(20_000_000L));
        assertThat(ConfigurationProperties.maxOpenAPIImportSerializedExampleCharacters(), is(20_000_000L));
    }

    @Test
    public void shouldReadTheSystemPropertiesTheSetterWrites() {
        ConfigurationProperties.maxOpenAPIImportExampleValues(11);
        ConfigurationProperties.maxOpenAPIImportExampleCharacters(12);
        ConfigurationProperties.maxOpenAPIImportSerializedExampleCharacters(13);

        assertThat(System.getProperty(VALUES), is("11"));
        assertThat(System.getProperty(CHARACTERS), is("12"));
        assertThat(System.getProperty(SERIALISED), is("13"));
        Configuration unset = new Configuration();
        assertThat(unset.maxOpenAPIImportExampleValues(), is(11L));
        assertThat(unset.maxOpenAPIImportExampleCharacters(), is(12L));
        assertThat(unset.maxOpenAPIImportSerializedExampleCharacters(), is(13L));
    }

    @Test
    public void shouldReadARawSystemProperty() throws Exception {
        System.setProperty(VALUES, " 3000000 ");
        clearCacheEntry(VALUES);

        assertThat(new Configuration().maxOpenAPIImportExampleValues(), is(3_000_000L));
    }

    @Test
    public void shouldPreferTheInstanceValueAndCarryItThroughTheRestApi() {
        ConfigurationProperties.maxOpenAPIImportExampleValues(11);
        Configuration configuration = new Configuration()
            .maxOpenAPIImportExampleValues(21L)
            .maxOpenAPIImportExampleCharacters(22L)
            .maxOpenAPIImportSerializedExampleCharacters(23L);

        Configuration roundTripped = new ConfigurationDTO(configuration).buildObject();
        assertThat(roundTripped.maxOpenAPIImportExampleValues(), is(21L));
        assertThat(roundTripped.maxOpenAPIImportExampleCharacters(), is(22L));
        assertThat(roundTripped.maxOpenAPIImportSerializedExampleCharacters(), is(23L));

        Configuration updated = new Configuration();
        new ConfigurationDTO().setMaxOpenAPIImportSerializedExampleCharacters(31L).applyTo(updated);
        assertThat(updated.maxOpenAPIImportSerializedExampleCharacters(), is(31L));
        assertThat(updated.maxOpenAPIImportExampleValues(), is(11L));
    }

    @Test
    public void shouldRefuseAValueBelowOneFromTheSettersAndTheRestApi() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPIImportExampleValues(0L)).getMessage(),
            is("maxOpenAPIImportExampleValues must be 1 or more, got: 0"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPIImportExampleCharacters(-1L)).getMessage(),
            is("maxOpenAPIImportExampleCharacters must be 1 or more, got: -1"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new Configuration().maxOpenAPIImportSerializedExampleCharacters(0L)).getMessage(),
            is("maxOpenAPIImportSerializedExampleCharacters must be 1 or more, got: 0"));

        Configuration target = new Configuration().maxOpenAPIImportExampleValues(5L);
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPIImportExampleValues(0L).applyTo(target)).getMessage(),
            startsWith("maxOpenAPIImportExampleValues must be 1 or more"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPIImportExampleCharacters(-5L).buildObject()).getMessage(),
            startsWith("maxOpenAPIImportExampleCharacters must be 1 or more"));
        assertThat(assertThrows(IllegalArgumentException.class, () -> new ConfigurationDTO().setMaxOpenAPIImportSerializedExampleCharacters(0L).applyTo(target)).getMessage(),
            startsWith("maxOpenAPIImportSerializedExampleCharacters must be 1 or more"));
        // a refused PUT changes nothing
        assertThat(target.maxOpenAPIImportExampleValues(), is(5L));

        // null clears the instance value, as for every other instance property
        assertThat(new Configuration().maxOpenAPIImportExampleValues(7L).maxOpenAPIImportExampleValues(null).maxOpenAPIImportExampleValues(), is(2_000_000L));
    }

    @Test
    public void shouldReadAnInvalidValueAsTheDefaultAndReportItOnce() {
        assertThat(ConfigurationProperties.positiveLong("1", 9, reported, reports::add), is(1L));
        assertThat(ConfigurationProperties.positiveLong(" 40000000 ", 9, reported, reports::add), is(40_000_000L));
        assertThat(reports, is(empty()));

        assertThat(ConfigurationProperties.positiveLong("0", 9, reported, reports::add), is(9L));
        assertThat(ConfigurationProperties.positiveLong("0", 9, reported, reports::add), is(9L));
        assertThat(ConfigurationProperties.positiveLong("-3", 9, reported, reports::add), is(9L));
        assertThat(ConfigurationProperties.positiveLong("lots", 9, reported, reports::add), is(9L));
        assertThat(ConfigurationProperties.positiveLong("1.5", 9, reported, reports::add), is(9L));
        assertThat(ConfigurationProperties.positiveLong("99999999999999999999", 9, reported, reports::add), is(9L));

        assertThat(reports, contains("0", "-3", "lots", "1.5", "99999999999999999999"));
    }

    @Test
    public void shouldFallBackToTheDefaultForAnInvalidSystemProperty() throws Exception {
        System.setProperty(VALUES, "0");
        System.setProperty(CHARACTERS, "-20");
        System.setProperty(SERIALISED, "twenty million");
        for (String key : KEYS) {
            clearCacheEntry(key);
        }

        Configuration unset = new Configuration();
        assertThat(unset.maxOpenAPIImportExampleValues(), is(2_000_000L));
        assertThat(unset.maxOpenAPIImportExampleCharacters(), is(20_000_000L));
        assertThat(unset.maxOpenAPIImportSerializedExampleCharacters(), is(20_000_000L));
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
