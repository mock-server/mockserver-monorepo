package org.mockserver.mock;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationTimes;
import org.slf4j.event.Level;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.NO_MATCH_RESPONSE;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.XmlBody.xml;

/**
 * A request body built to make a text scan backtrack or rescan costs work linear in its size on every route that shows a
 * mismatch through the mask (the did-not-match log entry, the 404 diagnostic, explain and verify), with
 * {@code redactSecretsInLog} on and off. Measured in CPU time of the threads that do the work, over sizes that double:
 * the largest size may cost at most a generous multiple of what linear growth allows, and never seconds.
 */
@RunWith(Parameterized.class)
public class MaskedMismatchLinearCostTest {

    private static final int[] SIZES = {8_192, 16_384, 32_768, 65_536};
    private static final long MAX_CPU_NANOS = SECONDS.toNanos(3);
    // linear growth over the sizes is 8x; backtracking or a rescan per occurrence is 64x or more
    private static final long MAX_GROWTH = 24;
    private static final long FLOOR_NANOS = 5_000_000;
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private final String name;
    private final IntFunction<HttpRequest> shape;
    private final boolean redactSecretsInLog;
    private HttpState httpState;
    private volatile long eventThread = -1;

    @Parameterized.Parameters(name = "{0}, redactSecretsInLog: {2}")
    public static Collection<Object[]> cases() {
        Map<String, IntFunction<HttpRequest>> shapes = new LinkedHashMap<>();
        shapes.put("xml comparison words repeated", size -> xmlRequest("Expected text value 'a' but was '" + repeat("' but was ' - comparing  at /x to  at /y z", size) + "!tail"));
        shapes.put("attribute quotes never closed", size -> xmlRequest("<login><password a=\"" + repeat("=\" ", size)));
        shapes.put("tag ends with no tag start", size -> xmlRequest("<password>" + repeat(">", size)));
        shapes.put("credential elements self-closed", size -> xmlRequest("<login>" + repeat("<password a=\"x\"/>", size) + "</login>"));
        shapes.put("credential elements never closed", size -> xmlRequest("<login>" + repeat("<password>", size)));
        shapes.put("comparison node quotes", size -> xmlRequest("Expected text value 'a' but was 'b' - comparing <password " + repeat("a='", size) + " at /login[1] to <p> at /login[1]"));
        shapes.put("form value escapes", size -> formRequest("password=" + repeat("%21", size) + "&name=alice"));
        shapes.put("form encoded names", size -> formRequest(repeat("pass%77ord=x&", size)));
        // a long credential whose decoded spelling nearly recurs along the text, which a naive substring search rescans
        shapes.put("long credential nearly recurring", size -> formRequest("password=" + repeat("a", size) + "%41&name=" + repeat("a", size)));
        List<Object[]> cases = new ArrayList<>();
        for (boolean redact : new boolean[]{false, true}) {
            for (Map.Entry<String, IntFunction<HttpRequest>> shape : shapes.entrySet()) {
                cases.add(new Object[]{shape.getKey(), shape.getValue(), redact});
            }
        }
        return cases;
    }

    public MaskedMismatchLinearCostTest(String name, IntFunction<HttpRequest> shape, boolean redactSecretsInLog) {
        this.name = name;
        this.shape = shape;
        this.redactSecretsInLog = redactSecretsInLog;
    }

    private static HttpRequest xmlRequest(String body) {
        return request("/login").withMethod("POST").withHeader("Content-Type", "application/xml").withBody(body);
    }

    private static HttpRequest formRequest(String body) {
        return request("/login").withMethod("POST").withHeader("Content-Type", "application/x-www-form-urlencoded").withBody(body);
    }

    // text at least size characters long, made of whole copies of unit
    private static String repeat(String unit, int size) {
        return unit.repeat(Math.max(1, size / unit.length()));
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    @Test(timeout = 300_000)
    public void shouldCostWorkLinearInTheBodyOnEveryRoute() throws Exception {
        Configuration configuration = configuration().logLevel(Level.INFO).redactSecretsInLog(redactSecretsInLog).fixtureBodyRedactFields("password");
        MockServerLogger logger = new MockServerLogger(configuration, MaskedMismatchLinearCostTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        HttpRequest expected = request("/login").withMethod("POST").withBody(xml("<login><password>expected-pw-42</password><name>bob</name></login>"));
        httpState.add(new Expectation(expected).withId("login").thenRespond(response()));
        httpState.verify(new Verification().withRequest(request("/warm-up")).withTimes(VerificationTimes.atLeast(0)), result -> eventThread = Thread.currentThread().getId());

        Map<String, Route> routes = new LinkedHashMap<>();
        routes.put("did-not-match log entry", received -> httpState.firstMatchingExpectation(received));
        routes.put("404 diagnostic", received -> {
            RequestMatchers.ClosestMatchHint closest = httpState.findClosestMatchHint(received, true);
            if (closest != null) {
                httpState.getRequestMatchers().masked(received, closest);
            }
        });
        routes.put("explain", received -> {
            String correlationId = "cost-" + System.nanoTime();
            HttpRequest arrived = (HttpRequest) received.clone().withLogCorrelationId(correlationId);
            httpState.log(new LogEntry().setType(NO_MATCH_RESPONSE).setLogLevel(Level.INFO).setCorrelationId(correlationId)
                .setHttpRequest(arrived).setHttpResponse(response().withStatusCode(404))
                .setMessageFormat("no expectation for:{}returning response:{}").setArguments(arrived, response().withStatusCode(404)));
            httpState.explain(request("/mockserver/explain").withMethod("PUT").withQueryStringParameter("correlationId", correlationId));
        });
        routes.put("verify", received -> {
            httpState.log(new LogEntry().setType(NO_MATCH_RESPONSE).setLogLevel(Level.INFO).setHttpRequest(received)
                .setHttpResponse(response().withStatusCode(404)).setMessageFormat("no expectation for:{}").setArguments(received));
            CompletableFuture<String> result = new CompletableFuture<>();
            httpState.verify(new Verification().withRequest(expected).withTimes(VerificationTimes.exactly(0)), result::complete);
            result.get(120, SECONDS);
            httpState.clear(request("/login"));
            httpState.add(new Expectation(expected).withId("login").thenRespond(response()));
        });

        for (Map.Entry<String, Route> route : routes.entrySet()) {
            cpuNanos(route.getValue(), shape.apply(SIZES[0]));
            long smallest = 0;
            for (int size : SIZES) {
                long cost = cpuNanos(route.getValue(), shape.apply(size));
                String described = name + ", " + route.getKey() + ", " + size + " characters, CPU ms";
                assertThat(described, cost, lessThan(MAX_CPU_NANOS));
                if (size == SIZES[0]) {
                    smallest = Math.max(cost, FLOOR_NANOS);
                } else if (size == SIZES[SIZES.length - 1]) {
                    assertThat(described + " against " + smallest + " at " + SIZES[0], cost, lessThanOrEqualTo(MAX_GROWTH * smallest));
                }
            }
        }
    }

    private interface Route {
        void run(HttpRequest received) throws Exception;
    }

    // the least CPU time of three runs, on this thread and the event log's, which explain and verify also work on
    private long cpuNanos(Route route, HttpRequest received) throws Exception {
        long least = Long.MAX_VALUE;
        for (int run = 0; run < 3; run++) {
            long before = cpuOfWorkingThreads();
            route.run(received);
            least = Math.min(least, cpuOfWorkingThreads() - before);
        }
        return least;
    }

    private long cpuOfWorkingThreads() {
        long event = eventThread < 0 ? 0 : Math.max(0, THREADS.getThreadCpuTime(eventThread));
        return THREADS.getCurrentThreadCpuTime() + event;
    }
}
