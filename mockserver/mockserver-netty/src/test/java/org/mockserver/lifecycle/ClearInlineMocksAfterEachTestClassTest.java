package org.mockserver.lifecycle;

import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runner.Result;
import org.mockito.exceptions.misusing.DisabledMockException;

import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Drives the listener with the event sequences surefire's JUnit Platform provider sends for one test class run as its
 * own test plan. Under 3.7.0 {@code testStarted} and {@code testFinished} describe each test method; under 3.6.1 they
 * describe the class. Both versions end the plan with {@code testSuiteFinished}.
 */
public class ClearInlineMocksAfterEachTestClassTest {

    private static final String TEST_CLASS = "org.mockserver.SomeTest";

    @Test
    public void aClassLevelMockSurvivesEveryTestMethodAndIsReleasedOnceTheClassHasFinished() throws Exception {
        // surefire 3.7.0 onwards: testStarted and testFinished once per test method
        ClearInlineMocksAfterEachTestClass listener = new ClearInlineMocksAfterEachTestClass();
        listener.testRunStarted(Description.createSuiteDescription(TEST_CLASS));
        listener.testSuiteStarted(Description.createSuiteDescription(TEST_CLASS));

        // created as a @BeforeClass or static field would be, before the first method
        Recorder classLevel = selfRecordingStubbedMock();
        WeakReference<Object> created = new WeakReference<>(classLevel);

        for (String method : new String[]{"first", "second", "third"}) {
            Description testMethod = Description.createTestDescription(TEST_CLASS, method);
            listener.testStarted(testMethod);
            assertThat("the class level mock is still stubbed when test method " + method + " starts", classLevel.size(), is(7));
            listener.testFinished(testMethod);
        }
        assertThat("the class level mock is still stubbed after the last test method", classLevel.size(), is(7));

        listener.testSuiteFinished(Description.createSuiteDescription(TEST_CLASS));
        assertCleared(classLevel);
        listener.testRunFinished(new Result());

        classLevel = null;
        assertCollected(created);
    }

    @Test
    public void aClassLevelMockSurvivesTheClassEventsAndIsReleasedOnceTheClassHasFinished() throws Exception {
        // surefire 3.6.1: testStarted and testFinished describe the class, not its methods
        ClearInlineMocksAfterEachTestClass listener = new ClearInlineMocksAfterEachTestClass();
        Description testClass = Description.createTestDescription(TEST_CLASS, "SomeTest");
        listener.testRunStarted(Description.createSuiteDescription(TEST_CLASS));
        listener.testSuiteStarted(Description.createSuiteDescription(TEST_CLASS));
        listener.testRunStarted(null);
        listener.testStarted(testClass);

        Recorder classLevel = selfRecordingStubbedMock();
        WeakReference<Object> created = new WeakReference<>(classLevel);

        listener.testRunFinished(new Result());
        listener.testFinished(testClass);
        listener.testRunFinished(new Result());
        assertThat("the class level mock is still stubbed until its class's suite has finished", classLevel.size(), is(7));

        listener.testSuiteFinished(Description.createSuiteDescription(TEST_CLASS));
        assertCleared(classLevel);

        classLevel = null;
        assertCollected(created);
    }

    @Test
    public void eachClassInAReusedForkKeepsItsOwnMocksUntilItFinishes() throws Exception {
        ClearInlineMocksAfterEachTestClass listener = new ClearInlineMocksAfterEachTestClass();
        Recorder firstClassMock = runClass(listener, "org.mockserver.FirstTest");
        assertCleared(firstClassMock);
        Recorder secondClassMock = runClass(listener, "org.mockserver.SecondTest");
        assertCleared(secondClassMock);
    }

    private static Recorder runClass(ClearInlineMocksAfterEachTestClass listener, String className) throws Exception {
        listener.testSuiteStarted(Description.createSuiteDescription(className));
        Recorder classLevel = selfRecordingStubbedMock();
        for (String method : new String[]{"first", "second"}) {
            Description testMethod = Description.createTestDescription(className, method);
            listener.testStarted(testMethod);
            listener.testFinished(testMethod);
            assertThat("the mock of " + className + " is still stubbed after test method " + method, classLevel.size(), is(7));
        }
        listener.testSuiteFinished(Description.createSuiteDescription(className));
        return classLevel;
    }

    private static Recorder selfRecordingStubbedMock() {
        Recorder recorder = mock(Recorder.class);
        when(recorder.size()).thenReturn(7);
        recorder.record(recorder);
        return recorder;
    }

    // a class, not an interface, so it is an inline mock, which Mockito disables when it clears inline mocks
    static class Recorder {
        int size() {
            return 0;
        }

        void record(Object recorded) {
        }
    }

    private static void assertCleared(Recorder recorder) {
        assertThrows("the mock is still enabled after its class finished", DisabledMockException.class, recorder::size);
    }

    private static void assertCollected(WeakReference<?> reference) throws InterruptedException {
        // Mockito keeps the latest invocation on this thread until another mock is used on it
        mock(Runnable.class).run();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (reference.get() != null && System.nanoTime() < deadline) {
            System.gc();
            Thread.sleep(100);
        }
        assertThat("a mock whose recorded invocation refers to it is still reachable after its class finished", reference.get(), is(nullValue()));
    }
}
