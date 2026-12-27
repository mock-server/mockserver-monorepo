package org.mockserver.configuration;

import org.junit.Test;
import org.slf4j.event.Level;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * A per-instance log level accepts the same names as the {@code mockserver.logLevel} property.
 */
public class ConfigurationLogLevelTest {

    @Test
    public void shouldAcceptALevelNameInAnyCase() {
        assertThat(configuration().logLevel("debug").logLevel(), is(Level.DEBUG));
        assertThat(configuration().logLevel(" Warn ").logLevel(), is(Level.WARN));
    }

    @Test
    public void shouldAcceptJavaLoggerLevelNames() {
        assertThat(configuration().logLevel("FINEST").logLevel(), is(Level.TRACE));
        assertThat(configuration().logLevel("FINE").logLevel(), is(Level.DEBUG));
        assertThat(configuration().logLevel("WARNING").logLevel(), is(Level.WARN));
        assertThat(configuration().logLevel("SEVERE").logLevel(), is(Level.ERROR));
    }

    @Test
    public void shouldTreatOffAsTheMockServerLogLevelPropertyDoes() {
        assertThat(configuration().logLevel("OFF").logLevel(), is(Level.ERROR));
    }

    @Test
    public void shouldNameTheLegalLevelsWhenTheLevelIsUnknown() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> configuration().logLevel("VERBOSE"));

        assertThat(failure.getMessage(), is("log level \"VERBOSE\" is not legal for mockserver.logLevel, it must be one of SLF4J levels: \"TRACE\", \"DEBUG\", \"INFO\", \"WARN\", \"ERROR\", \"OFF\", or the Java Logger levels: \"FINEST\", \"FINE\", \"INFO\", \"WARNING\", \"SEVERE\", \"OFF\""));
    }
}
