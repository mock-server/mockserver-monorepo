package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.RequestMatchers;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.validator.xmlschema.XmlSchemaValidator;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.Assert.fail;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause.API;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.XmlSchemaBody.xmlSchema;

/**
 * Serving an unmatched request, including its closest-match field count and hint header, never lists every error
 * of an XML body, because that costs a second validation on the diagnostic pool; only a diagnostic that shows the
 * whole difference text does. The diagnostic pool runs each listing on its own threads, within the timeout, and
 * stops one its caller stopped waiting for. {@link MatchingTimeoutExecutor#diagnosticSubmittedTaskCount()} and the
 * pool are process-wide, so this class runs in the sequential surefire phase (see mockserver-core/pom.xml).
 */
public class XmlSchemaDiagnosticPoolTest {

    private static final String SCHEMA = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
        + "<xs:element name=\"order\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"id\" type=\"xs:int\"/>"
        + "<xs:element name=\"qty\" type=\"xs:int\"/>"
        + "</xs:sequence></xs:complexType></xs:element></xs:schema>";
    private static final HttpRequest TWO_ERRORS = request().withMethod("POST").withPath("/order").withBody("<order><id>x</id><qty>y</qty></order>");

    // the default INFO, pinned because an earlier test in this JVM may have changed the global level
    private final Configuration configuration = configuration().logLevel(Level.INFO);
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, XmlSchemaDiagnosticPoolTest.class);

    private RequestMatchers requestMatchers() {
        RequestMatchers requestMatchers = new RequestMatchers(configuration, mockServerLogger, mock(Scheduler.class), mock(WebSocketClientRegistry.class));
        requestMatchers.add(new Expectation(request().withMethod("POST").withPath("/order").withBody(xmlSchema(SCHEMA))).thenRespond(response()), API);
        return requestMatchers;
    }

    private static String bodyDifference(RequestMatchers.ClosestMatchHint hint) {
        return hint.getDifferences().get(MatchDifference.Field.BODY).get(0);
    }

    @Test
    public void shouldNotListEveryErrorWhileServingAnUnmatchedRequest() {
        RequestMatchers requestMatchers = requestMatchers();
        assertThat("the closest-match field count runs only at INFO", mockServerLogger.isEnabledForInstance(Level.INFO), is(true));
        assertThat("the diagnostic pool is used only with a timeout", configuration.regexMatchingTimeoutMillis() > 0, is(true));
        long before = MatchingTimeoutExecutor.diagnosticSubmittedTaskCount();

        assertThat(requestMatchers.firstMatchingExpectation(TWO_ERRORS.clone()), nullValue());
        RequestMatchers.ClosestMatchHint hint = requestMatchers.findClosestMatchHint(TWO_ERRORS.clone());

        assertThat(MatchingTimeoutExecutor.diagnosticSubmittedTaskCount() - before, is(0L));
        assertThat(bodyDifference(hint), containsString("checking stops at the first error, so there may be more"));
    }

    @Test
    public void shouldListEveryErrorWhenTheWholeDifferenceIsShown() {
        RequestMatchers requestMatchers = requestMatchers();
        long before = MatchingTimeoutExecutor.diagnosticSubmittedTaskCount();

        RequestMatchers.ClosestMatchHint hint = requestMatchers.findClosestMatchHint(TWO_ERRORS.clone(), true);

        assertThat(MatchingTimeoutExecutor.diagnosticSubmittedTaskCount() - before, is(1L));
        assertThat(bodyDifference(hint), containsString("2 errors:"));
        assertThat(bodyDifference(hint), not(containsString("there may be more")));
    }

    // pool

    private static final String DIAGNOSTIC_THREAD = "mockserver-match-diagnostic-";

    @Test
    public void shouldRunADiagnosticOnItsOwnPool() throws Exception {
        assertThat(MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> Thread.currentThread().getName(), 5_000L, null), startsWith(DIAGNOSTIC_THREAD));
    }

    @Test
    public void shouldRunADiagnosticOnTheCallingThreadWhenThereIsNoTimeout() throws Exception {
        assertThat(MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> Thread.currentThread().getName(), 0L, null), is(Thread.currentThread().getName()));
    }

    @Test
    public void shouldRethrowWhatADiagnosticThrows() {
        try {
            MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> {
                throw new IllegalStateException("listing failed");
            }, 5_000L, null);
            fail("expected the diagnostic's exception");
        } catch (Exception thrown) {
            assertThat(thrown.getMessage(), is("listing failed"));
        }
    }

    private static String sleepUntilInterrupted(CountDownLatch started, CountDownLatch interrupted) {
        started.countDown();
        try {
            Thread.sleep(60_000L);
        } catch (InterruptedException e) {
            interrupted.countDown();
        }
        return "late";
    }

    @Test
    public void shouldInterruptADiagnosticThatPassesItsTimeoutAndStayUsable() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);

        String result = MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> sleepUntilInterrupted(started, interrupted), 100L, "fallback");

        assertThat(result, is("fallback"));
        assertThat("the diagnostic ran", started.await(5, TimeUnit.SECONDS), is(true));
        assertThat("the diagnostic was told to stop", interrupted.await(5, TimeUnit.SECONDS), is(true));
        assertThat(MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> "next", 5_000L, null), is("next"));
    }

    @Test
    public void shouldStopADiagnosticWhenItsCallerIsInterrupted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            try {
                result.set(MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> sleepUntilInterrupted(started, interrupted), 60_000L, "fallback"));
            } catch (Exception e) {
                result.set(e.toString());
            }
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        assertThat(started.await(5, TimeUnit.SECONDS), is(true));

        caller.interrupt();
        caller.join(5_000L);

        assertThat(result.get(), is("fallback"));
        assertThat("the caller's interrupt is kept", stillInterrupted.get(), is(true));
        assertThat("the diagnostic was told to stop", interrupted.await(5, TimeUnit.SECONDS), is(true));
    }

    @Test
    public void shouldGiveTheFallbackWithoutRunningWhenEveryDiagnosticThreadStaysBusy() throws Exception {
        CountDownLatch busy = new CountDownLatch(MatchingTimeoutExecutor.DIAGNOSTIC_POOL_SIZE);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(MatchingTimeoutExecutor.DIAGNOSTIC_POOL_SIZE);
        try {
            List<Future<String>> holders = new ArrayList<>();
            for (int i = 0; i < MatchingTimeoutExecutor.DIAGNOSTIC_POOL_SIZE; i++) {
                holders.add(callers.submit(() -> MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> {
                    busy.countDown();
                    release.await();
                    return "held";
                }, 30_000L, "fallback")));
            }
            assertThat(busy.await(10, TimeUnit.SECONDS), is(true));
            AtomicBoolean ran = new AtomicBoolean();

            String result = MatchingTimeoutExecutor.callDiagnosticWithTimeout(() -> {
                ran.set(true);
                return "ran";
            }, 100L, "fallback");

            assertThat(result, is("fallback"));
            release.countDown();
            for (Future<String> holder : holders) {
                assertThat(holder.get(10, TimeUnit.SECONDS), is("held"));
            }
            assertThat(ran.get(), is(false));
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    // a listing the caller stopped waiting for

    private static final String FLAT = "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\"><xs:element name=\"r\"><xs:complexType><xs:sequence>"
        + "<xs:element name=\"n\" minOccurs=\"0\" maxOccurs=\"unbounded\"><xs:complexType><xs:attribute name=\"v\" type=\"xs:int\"/></xs:complexType></xs:element>"
        + "</xs:sequence></xs:complexType></xs:element></xs:schema>";

    private static boolean listing() {
        for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
            if (thread.getKey().getName().startsWith(DIAGNOSTIC_THREAD)) {
                for (StackTraceElement frame : thread.getValue()) {
                    if (frame.getClassName().equals(XmlSchemaValidator.class.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Test
    public void shouldStopListingSoonAfterTheCallerStopsWaiting() throws Exception {
        // its one error is at the start, so only reading the rest of the document takes time
        String xml = "<r><n v=\"q\"/>" + "<n v=\"1\"/>".repeat(1_500_000) + "</r>";
        XmlSchemaValidator validator = new XmlSchemaValidator(mockServerLogger, FLAT);
        validator.report(xml);
        long start = System.nanoTime();
        validator.report(xml);
        long wholeMillis = Math.max(1L, (System.nanoTime() - start) / 1_000_000);
        long timeoutMillis = Math.max(1L, wholeMillis / 10);
        XmlSchemaMatcher matcher = new XmlSchemaMatcher(new MockServerLogger(configuration().logLevel(Level.INFO).regexMatchingTimeoutMillis(timeoutMillis), XmlSchemaDiagnosticPoolTest.class), FLAT);
        MatchDifference context = new MatchDifference(true, request()).suppressMatchResultLogging().listEveryError().currentField(MatchDifference.Field.BODY);

        assertThat(matcher.matches(context, xml), is(false));
        long returned = System.nanoTime();
        while (listing() && System.nanoTime() - returned < TimeUnit.MILLISECONDS.toNanos(wholeMillis * 2)) {
            Thread.sleep(1);
        }
        long stillListingMillis = (System.nanoTime() - returned) / 1_000_000;

        assertThat(context.getDifferences(MatchDifference.Field.BODY).get(0), containsString("listing every error did not finish"));
        assertThat("listing every error took " + wholeMillis + " ms; one stopped " + timeoutMillis + " ms in kept running", stillListingMillis, lessThan(Math.max(wholeMillis / 2, 1L)));
    }
}
