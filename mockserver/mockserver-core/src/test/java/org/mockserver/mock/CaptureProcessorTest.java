package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.CaptureRule;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.model.HttpResponseDTO;
import org.mockserver.templates.engine.ScenarioStateTemplateTestLock;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;
import org.mockserver.templates.engine.velocity.VelocityTemplateEngine;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assume.assumeThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.CaptureRule.Source.cookie;
import static org.mockserver.model.CaptureRule.Source.header;
import static org.mockserver.model.CaptureRule.Source.jsonPath;
import static org.mockserver.model.CaptureRule.Source.pathParameter;
import static org.mockserver.model.CaptureRule.Source.queryStringParameter;
import static org.mockserver.model.CaptureRule.Source.xpath;
import static org.mockserver.model.HttpRequest.request;

/**
 * WS2.2: declarative capture rules. {@link CaptureProcessor} extracts value(s)
 * from a matched request into scenario state on the live {@link ScenarioManager}
 * (wired into {@link CrossProtocolEventBus#getInstance()}), so a later request's
 * response template can read them via {@code scenario.get(name)} (WS2.1).
 *
 * @author jamesdbloom
 */
public class CaptureProcessorTest {

    private static final Configuration configuration = configuration();

    @Mock
    private MockServerLogger mockServerLogger;

    private ScenarioManager scenarioManager;
    private ScenarioManager previousScenarioManager;
    private final List<HttpState> httpStates = new ArrayList<>();

    @Before
    public void setupTestFixture() {
        // Serialise against the other scenario-state template tests: all mutate the
        // process-global CrossProtocolEventBus singleton, so they must not interleave.
        ScenarioStateTemplateTestLock.LOCK.lock();
        openMocks(this);
        when(mockServerLogger.isEnabledForInstance(any(Level.class))).thenReturn(true);
        previousScenarioManager = CrossProtocolEventBus.getInstance().getScenarioManager();
        scenarioManager = new ScenarioManager();
        CrossProtocolEventBus.getInstance().setScenarioManager(scenarioManager);
    }

    @After
    public void restoreScenarioManager() {
        try {
            httpStates.forEach(HttpState::stop);
            CrossProtocolEventBus.getInstance().setScenarioManager(previousScenarioManager);
        } finally {
            ScenarioStateTemplateTestLock.LOCK.unlock();
        }
    }

    @Test
    public void shouldCaptureJsonPathFromRequestBodyIntoScenarioState() {
        // given — a POST whose JSON body has userId=42
        HttpRequest request = request()
            .withMethod("POST")
            .withPath("/login")
            .withBody("{\"userId\": 42}");

        // when — a capture rule extracts $.userId into the "user" scenario
        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(jsonPath, "$.userId", "user")),
            request
        );

        // then
        assertThat(scenarioManager.getState("user"), is("42"));
    }

    @Test
    public void shouldDriveLaterResponseTemplateFromCapturedJsonPathValue() {
        // given — GraalVM JS template engine available
        assumeThat("GraalVM Polyglot API available", JavaScriptTemplateEngine.isPolyglotAvailable(), is(true));
        HttpRequest authRequest = request()
            .withMethod("POST")
            .withPath("/login")
            .withBody("{\"userId\": 42}");

        // when — the auth request captures userId into "user"
        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(jsonPath, "$.userId", "user")),
            authRequest
        );
        // and — a later request's response template reads scenario.get('user')
        String template = "return { 'statusCode': 200, 'body': scenario.get('user') };";
        HttpResponse response = new JavaScriptTemplateEngine(mockServerLogger, configuration)
            .executeTemplate(template, request().withPath("/resource"), HttpResponseDTO.class);

        // then — the captured value drives the later response
        assertThat(response.getBodyAsString(), is("42"));
    }

    @Test
    public void shouldCaptureHeaderValueIntoScenarioState() {
        HttpRequest request = request()
            .withPath("/resource")
            .withHeader("X-Tenant", "acme");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(header, "X-Tenant", "tenant")),
            request
        );

        assertThat(scenarioManager.getState("tenant"), is("acme"));
    }

    @Test
    public void shouldCaptureQueryStringParameterIntoScenarioState() {
        HttpRequest request = request()
            .withPath("/search")
            .withQueryStringParameter("q", "widgets");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(queryStringParameter, "q", "query")),
            request
        );

        assertThat(scenarioManager.getState("query"), is("widgets"));
    }

    @Test
    public void shouldCaptureCookieValueIntoScenarioState() {
        HttpRequest request = request()
            .withPath("/resource")
            .withCookie("session", "abc123");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(cookie, "session", "sid")),
            request
        );

        assertThat(scenarioManager.getState("sid"), is("abc123"));
    }

    @Test
    public void shouldCapturePathParameterIntoScenarioState() {
        HttpRequest request = request()
            .withPath("/users/{userId}")
            .withPathParameter("userId", "7");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(pathParameter, "userId", "user")),
            request
        );

        assertThat(scenarioManager.getState("user"), is("7"));
    }

    @Test
    public void shouldCaptureXPathFromRequestBodyIntoScenarioState() {
        HttpRequest request = request()
            .withMethod("POST")
            .withPath("/order")
            .withBody("<order><id>99</id></order>");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(xpath, "/order/id/text()", "orderId")),
            request
        );

        assertThat(scenarioManager.getState("orderId"), is("99"));
    }

    @Test
    public void shouldBoundJsonPathAndXPathCapturesByTheGivenConfiguration() {
        String longValue = "a".repeat(1 << 24) + "z";
        HttpRequest json = request().withMethod("POST").withPath("/items").withBody("{\"items\": [{\"name\": \"" + longValue + "\"}]}");
        HttpRequest xml = request().withMethod("POST").withPath("/order").withBody("<order><id>" + longValue + "</id></order>");
        CaptureRule jsonRule = CaptureRule.capture(jsonPath, "$.items[?(@.name =~ /a*z/)].name", "item");
        CaptureRule xmlRule = CaptureRule.capture(xpath, "/order/id[contains(., 'az')]/text()", "orderId");

        scenarioManager.setState("item", "none");
        scenarioManager.setState("orderId", "none");
        CaptureProcessor.process(Collections.singletonList(jsonRule), json, configuration().regexMatchingTimeoutMillis(1L));
        CaptureProcessor.process(Collections.singletonList(xmlRule), xml, configuration().xpathMatchingTimeoutMillis(1L));
        assertThat("a capture that passes the configured timeout is skipped", scenarioManager.getState("item"), is("none"));
        assertThat("a capture that passes the configured timeout is skipped", scenarioManager.getState("orderId"), is("none"));

        CaptureProcessor.process(Collections.singletonList(jsonRule), json, configuration().regexMatchingTimeoutMillis(0L));
        CaptureProcessor.process(Collections.singletonList(xmlRule), xml, configuration().xpathMatchingTimeoutMillis(0L));
        assertThat("control: with no timeout the value is captured", scenarioManager.getState("item").contains(longValue), is(true));
        assertThat("control: with no timeout the value is captured", scenarioManager.getState("orderId"), is(longValue));
    }

    @Test
    public void shouldApplyMultipleCaptureRulesFromOneRequest() {
        HttpRequest request = request()
            .withMethod("POST")
            .withPath("/login")
            .withHeader("X-Tenant", "acme")
            .withBody("{\"userId\": 42}");

        CaptureProcessor.process(
            Arrays.asList(
                CaptureRule.capture(jsonPath, "$.userId", "user"),
                CaptureRule.capture(header, "X-Tenant", "tenant")
            ),
            request
        );

        assertThat(scenarioManager.getState("user"), is("42"));
        assertThat(scenarioManager.getState("tenant"), is("acme"));
    }

    @Test
    public void shouldNotSetStateWhenCapturedValueIsAbsent() {
        HttpRequest request = request()
            .withPath("/resource");

        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(header, "X-Missing", "missing")),
            request
        );

        // unset scenario reads back the implicit STARTED default, never the missing capture
        assertThat(scenarioManager.getState("missing"), is(ScenarioManager.STARTED));
    }

    @Test
    public void shouldBeNoOpForNullOrEmptyCaptureRules() {
        HttpRequest request = request().withPath("/resource").withHeader("X-Tenant", "acme");

        CaptureProcessor.process(null, request);
        CaptureProcessor.process(Collections.emptyList(), request);

        // nothing captured — getState for an arbitrary name is the unset default
        assertThat(scenarioManager.getState("tenant"), is(ScenarioManager.STARTED));
    }

    @Test
    public void shouldSwallowMalformedExpressionWithoutThrowing() {
        HttpRequest request = request()
            .withMethod("POST")
            .withPath("/login")
            .withBody("{\"userId\": 42}");

        // a malformed JSONPath must not throw and must not set state
        CaptureProcessor.process(
            Collections.singletonList(CaptureRule.capture(jsonPath, "$$$[not valid", "user")),
            request
        );

        assertThat(scenarioManager.getState("user"), is(ScenarioManager.STARTED));
        assertThat(scenarioManager.getAllStates().get("user"), is(nullValue()));
    }

    @Test
    public void shouldNotLeakCaptureFromStoppedServerIntoNextServer() {
        List<CaptureRule> captureRules = Collections.singletonList(CaptureRule.capture(header, "X-User", "user"));
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        try {
            // given - a server captures a value while it is running
            HttpState first = newHttpState(executor);
            try {
                ScenarioManager firstScenarioManager = first.getRequestMatchers().getScenarioManager();
                CaptureProcessor.process(captureRules, request().withPath("/login").withHeader("X-User", "alice"));
                assertThat(firstScenarioManager.getState("user"), is("alice"));
            } finally {
                first.stop();
            }

            // when - the next server starts in the same JVM
            HttpState second = newHttpState(executor);
            try {
                // then - neither its scenario state nor its templates see the stopped server's capture
                assertThat(second.getRequestMatchers().getScenarioManager().getState("user"), is(ScenarioManager.STARTED));
                assertThat(renderScenarioUser(), is(ScenarioManager.STARTED));
            } finally {
                second.stop();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldCaptureIntoRunningServerStateOnceNewerServerStops() {
        List<CaptureRule> captureRules = Collections.singletonList(CaptureRule.capture(header, "X-User", "user"));
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        try {
            // given - two servers start in the same JVM, then the newer one stops
            HttpState older = newHttpState(executor);
            try {
                HttpState newer = newHttpState(executor);
                ScenarioManager newerScenarioManager = newer.getRequestMatchers().getScenarioManager();
                newer.stop();

                // when - the server still running captures a value
                CaptureProcessor.process(captureRules, request().withPath("/login").withHeader("X-User", "bob"));

                // then - it lands in that server's own scenario state, read by its templates and matchers
                ScenarioManager olderScenarioManager = older.getRequestMatchers().getScenarioManager();
                assertThat(olderScenarioManager.getState("user"), is("bob"));
                assertThat(olderScenarioManager.matchesState("user", "bob"), is(true));
                assertThat(renderScenarioUser(), is("bob"));
                // and - not in the stopped server's
                assertThat(newerScenarioManager.getState("user"), is(ScenarioManager.STARTED));
            } finally {
                older.stop();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private HttpState newHttpState(ScheduledExecutorService executor) {
        Configuration serverConfiguration = configuration().logLevel(Level.WARN);
        Scheduler scheduler = mock(Scheduler.class);
        when(scheduler.getExecutorService()).thenReturn(executor);
        HttpState httpState = new HttpState(serverConfiguration, new MockServerLogger(serverConfiguration, CaptureProcessorTest.class), scheduler);
        httpStates.add(httpState);
        return httpState;
    }

    private String renderScenarioUser() {
        String template = "{ 'statusCode': 200, 'body': \"$scenario.get('user')\" }";
        HttpResponse response = new VelocityTemplateEngine(mockServerLogger, configuration)
            .executeTemplate(template, request().withPath("/resource"), HttpResponseDTO.class);
        return response.getBodyAsString();
    }
}
