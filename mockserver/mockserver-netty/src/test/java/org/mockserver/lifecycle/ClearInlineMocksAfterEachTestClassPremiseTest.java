package org.mockserver.lifecycle;

import org.junit.Test;

import static org.junit.Assert.assertThrows;

/**
 * Surefire runs each test class as its own test plan, so {@link ClearInlineMocksAfterEachTestClass} clears mocks after
 * each class, only while JUnit 4 is this module's only test framework. junit-platform-engine is not probed: the
 * provider always puts it on the classpath, so a declared or transitive dependency on it is not caught here.
 */
public class ClearInlineMocksAfterEachTestClassPremiseTest {

    @Test
    public void junitJupiterIsNotOnTheTestClasspath() {
        assertAbsent("org.junit.jupiter.api.Test", "junit-jupiter-api");
    }

    @Test
    public void testNgIsNotOnTheTestClasspath() {
        assertAbsent("org.testng.annotations.Test", "TestNG");
    }

    private static void assertAbsent(String className, String framework) {
        assertThrows(
            framework + " is on mockserver-netty's test classpath, so surefire runs the whole fork as one test plan and "
                + "ClearInlineMocksAfterEachTestClass clears inline mocks only when the fork ends, not after each class",
            ClassNotFoundException.class,
            () -> Class.forName(className, false, ClearInlineMocksAfterEachTestClassPremiseTest.class.getClassLoader())
        );
    }
}
