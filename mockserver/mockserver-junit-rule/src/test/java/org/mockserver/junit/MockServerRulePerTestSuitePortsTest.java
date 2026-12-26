package org.mockserver.junit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;
import org.mockserver.client.MockServerClient;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.PortFactory;
import org.slf4j.event.Level;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.core.Is.is;

/**
 * One per-test-suite server serves every per-test-suite rule in the JVM, on the ports of the rule that started it;
 * a later rule that asks for other ports is told so rather than silently given the first server.
 */
public class MockServerRulePerTestSuitePortsTest {

    private ClientAndServer originalPerTestSuiteServer;
    private ClientAndServer firstServer;
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private Level originalLogLevel;
    private MockServerClient mockServerClient;

    @Before
    public void startFirstPerTestSuiteServer() {
        originalPerTestSuiteServer = MockServerRule.perTestSuiteClientAndServer;
        firstServer = ClientAndServer.startClientAndServer(0);
        MockServerRule.perTestSuiteClientAndServer = firstServer;
        // warnings are logged only at WARN or finer, and the test JVM may run at ERROR
        originalLogLevel = ConfigurationProperties.logLevel();
        ConfigurationProperties.logLevel("INFO");
        MockServerLogger.setGlobalLogEventListener(entry -> {
            if (entry.getLogLevel() == Level.WARN) {
                warnings.add(entry.getMessage());
            }
        });
    }

    @After
    public void restore() {
        MockServerLogger.setGlobalLogEventListener(null);
        ConfigurationProperties.logLevel(originalLogLevel != null ? originalLogLevel.name() : "OFF");
        MockServerRule.perTestSuiteClientAndServer = originalPerTestSuiteServer;
        firstServer.stop();
    }

    @Test
    public void shouldWarnThatALaterRulesPortIsNotUsed() throws Throwable {
        int otherPort = PortFactory.findFreePort();
        MockServerRule laterRule = new MockServerRule(this, otherPort);

        laterRule.apply(noOp(), Description.EMPTY).evaluate();

        assertThat(mockServerClient, is(sameInstance(firstServer)));
        assertThat(laterRule.getPort(), is(firstServer.getPort()));
        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0), containsString("the per-test-suite MockServer is already running on port(s)"));
        assertThat(warnings.get(0), containsString(String.valueOf(firstServer.getPort())));
        assertThat(warnings.get(0), containsString(String.valueOf(otherPort)));
        assertThat(warnings.get(0), containsString(getClass().getName()));
        assertThat(warnings.get(0), containsString("are not used"));
    }

    @Test
    public void shouldNotWarnWhenTheRuleAsksForThePortTheServerUses() throws Throwable {
        new MockServerRule(this, firstServer.getPort()).apply(noOp(), Description.EMPTY).evaluate();

        assertThat(warnings, is(empty()));
    }

    @Test
    public void shouldNotWarnWhenTheRuleLeftThePortToMockServer() throws Throwable {
        new MockServerRule(this).apply(noOp(), Description.EMPTY).evaluate();

        assertThat(mockServerClient, is(sameInstance(firstServer)));
        assertThat(warnings, is(empty()));
    }

    private static Statement noOp() {
        return new Statement() {
            @Override
            public void evaluate() {
            }
        };
    }
}
