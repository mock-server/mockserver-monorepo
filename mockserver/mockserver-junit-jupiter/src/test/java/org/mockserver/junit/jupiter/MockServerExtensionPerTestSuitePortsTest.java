package org.mockserver.junit.jupiter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.PortFactory;
import org.slf4j.event.Level;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.core.Is.is;

/**
 * One per-test-suite server serves every {@code perTestSuite = true} class in the JVM, on the ports of the class that
 * started it; a later class that asks for other ports is told so rather than silently given the first server.
 */
class MockServerExtensionPerTestSuitePortsTest {

    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private Level originalLogLevel;
    private ClientAndServer shared;

    @BeforeEach
    void startSharedServerAndCaptureWarnings() {
        shared = new ExtendedMockServerPerTestSuite().instantiateClient(Collections.emptyList());
        // warnings are logged only at WARN or finer, and the test JVM may run at ERROR
        originalLogLevel = ConfigurationProperties.logLevel();
        ConfigurationProperties.logLevel("INFO");
        MockServerLogger.setGlobalLogEventListener(entry -> {
            if (entry.getLogLevel() == Level.WARN) {
                warnings.add(entry.getMessage());
            }
        });
    }

    @AfterEach
    void stopCapturingWarnings() {
        MockServerLogger.setGlobalLogEventListener(null);
        ConfigurationProperties.logLevel(originalLogLevel != null ? originalLogLevel.name() : "OFF");
    }

    @Test
    void warnsThatALaterClassesPortIsNotUsed() {
        int otherPort = PortFactory.findFreePort();

        ClientAndServer later = new ExtendedMockServerPerTestSuite().instantiateClient(Collections.singletonList(otherPort));

        assertThat(later, is(sameInstance(shared)));
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0), containsString("the per-test-suite MockServer is already running on port(s)"));
        assertThat(warnings.get(0), containsString(String.valueOf(shared.getPort())));
        assertThat(warnings.get(0), containsString(String.valueOf(otherPort)));
        assertThat(warnings.get(0), containsString("requested by @MockServerSettings(perTestSuite = true) on"));
        assertThat(warnings.get(0), containsString("are not used"));
    }

    @Test
    void doesNotWarnWhenTheClassAsksForThePortTheServerUses() {
        new ExtendedMockServerPerTestSuite().instantiateClient(Collections.singletonList(shared.getPort()));

        assertThat(warnings, is(empty()));
    }

    @Test
    void doesNotWarnWhenTheClassLeavesThePortToMockServer() {
        new ExtendedMockServerPerTestSuite().instantiateClient(Collections.emptyList());

        assertThat(warnings, is(empty()));
    }
}
