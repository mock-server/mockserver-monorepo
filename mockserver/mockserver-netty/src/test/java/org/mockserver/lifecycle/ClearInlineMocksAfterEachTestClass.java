package org.mockserver.lifecycle;

import org.junit.runner.Description;
import org.junit.runner.notification.RunListener;
import org.mockito.Mockito;

/**
 * Clears Mockito's inline mocks once each top-level test class has finished. A mock in a real pipeline records
 * invocations whose arguments reach the mock itself, so Mockito's map of inline mocks would keep it, and the channel
 * and server behind it, for the rest of the fork.
 * <p>
 * Registered as a surefire listener in this module's pom. Surefire runs each test class as its own test plan only while
 * JUnit 4 is the only test framework on this module's test classpath (no junit-jupiter-api, TestNG, or
 * junit-platform-engine dependency, direct, transitive or on the surefire plugin) and vintage parallel class execution
 * is off, and reports a plan's end as {@code testSuiteFinished}. With one of those present the whole fork is one plan
 * and this clears only at fork end ({@code ClearInlineMocksAfterEachTestClassPremiseTest}). Do not count {@code
 * testStarted} and {@code testFinished}: since surefire 3.7.0 they describe test methods, not classes, so a count
 * returns to zero after every method and would disable static and {@code @BeforeClass} mocks mid-class.
 */
public class ClearInlineMocksAfterEachTestClass extends RunListener {

    @Override
    public void testSuiteFinished(Description description) {
        Mockito.framework().clearInlineMocks();
    }
}
