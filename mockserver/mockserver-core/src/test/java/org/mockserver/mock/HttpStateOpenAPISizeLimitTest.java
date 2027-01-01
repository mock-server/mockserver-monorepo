package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.OpenAPILoadCpuLimitTest;
import org.mockserver.openapi.OpenAPIParser;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * An OpenAPI spec over its size limits is refused with {@code 400} and adds nothing.
 */
public class HttpStateOpenAPISizeLimitTest {

    private HttpState httpState;
    private Scheduler scheduler;
    private ScheduledExecutorService schedulerExecutor;

    private static String reusedAtEveryLevel(String openapi, int levels) {
        String schemas = IntStream.rangeClosed(0, levels)
            .mapToObj(level -> "\"L" + level + "\":{\"type\":\"object\",\"properties\":" + (level < levels
                ? "{\"a\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\",\"description\":\"a\"},\"b\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\",\"description\":\"b\"}}"
                : "{\"leaf\":{\"type\":\"string\"}}") + "}")
            .collect(Collectors.joining(","));
        return "{\"openapi\":\"" + openapi + "\",\"info\":{\"title\":\"reuse\",\"version\":\"1\"},\"paths\":{\"/reuse\":{\"post\":{\"operationId\":\"reuse\"," +
            "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}}}," +
            "\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"components\":{\"schemas\":{" + schemas + "}}}";
    }

    @Before
    public void createHttpState() {
        scheduler = mock(Scheduler.class);
        schedulerExecutor = Executors.newScheduledThreadPool(2);
        when(scheduler.getExecutorService()).thenReturn(schedulerExecutor);
        httpState = new HttpState(configuration(), new MockServerLogger(HttpStateOpenAPISizeLimitTest.class), scheduler);
    }

    @After
    public void stopHttpState() {
        httpState.stop();
        schedulerExecutor.shutdownNow();
    }

    private HttpResponse handle(HttpRequest request) throws InterruptedException {
        CapturingResponseWriter responseWriter = new CapturingResponseWriter();
        assertThat(httpState.handle(request, responseWriter, false), is(true));
        assertTrue("no response written", responseWriter.written.await(30, SECONDS));
        return responseWriter.response;
    }

    @Test
    public void shouldRefuseExpectationWhoseOpenAPIMatcherWouldBeTooLarge() throws InterruptedException {
        // when
        HttpResponse response = handle(request("/mockserver/expectation").withMethod("PUT").withBody(
            "{\"httpRequest\":{\"specUrlOrPayload\":" + reusedAtEveryLevel("3.0.3", 40) + "},\"httpResponse\":{\"statusCode\":200}}"
        ));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), startsWith("Unable to load API spec, its request matchers would write out more than"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), empty());
    }

    @Test
    public void shouldRefuseOpenAPI31ImportWhoseReferencesWouldResolveTooFar() throws InterruptedException {
        // when
        HttpResponse response = handle(request("/mockserver/openapi").withMethod("PUT").withBody(
            "{\"specUrlOrPayload\":" + reusedAtEveryLevel("3.1.0", 40) + "}"
        ));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), startsWith("Unable to load API spec, resolving its $ref references would build more than"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), empty());
    }

    // the mock scheduler loads on the test thread, so the timeout fails the test if the limit stops working
    @Test(timeout = 120_000)
    public void shouldRefuseOpenAPIImportThatUsesMoreCpuTimeThanTheConfigurationAllows() throws InterruptedException {
        // given: a server that allows 1 second of CPU time, and a spec that takes minutes of it to load in full
        httpState.stop();
        httpState = new HttpState(configuration().maxOpenAPILoadCpuSeconds(1L), new MockServerLogger(HttpStateOpenAPISizeLimitTest.class), scheduler);
        String spec = OpenAPILoadCpuLimitTest.nestedOneOfsOfMissingDocuments(50, 80);

        // when
        HttpResponse response = handle(request("/mockserver/openapi").withMethod("PUT").withBody("{\"specUrlOrPayload\":" + spec + "}"));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), is("Unable to load API spec, loading it used more than maxOpenAPILoadCpuSeconds (1) seconds of CPU time; raise maxOpenAPILoadCpuSeconds, or set it to 0 for no limit, to load it"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), empty());
    }

    @Test
    public void shouldShareOneLimitBetweenTheSpecsOfOneRequest() throws InterruptedException {
        // given - each spec is within its own limit
        String specs = IntStream.range(0, 200)
            .mapToObj(index -> "{\"specUrlOrPayload\":" + reusedAtEveryLevel("3.0.3", 10).replace("\"reuse\"", "\"reuse" + index + "\"").replace("/reuse", "/reuse" + index) + "}")
            .collect(Collectors.joining(",", "[", "]"));

        // when
        HttpResponse response = handle(request("/mockserver/openapi").withMethod("PUT").withBody(specs));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), startsWith("Unable to load API spec, the request matchers of the specs in this request would write out more than 2000000 characters together"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), empty());

        // and - one of them alone loads
        HttpResponse single = handle(request("/mockserver/openapi").withMethod("PUT").withBody("{\"specUrlOrPayload\":" + reusedAtEveryLevel("3.0.3", 10) + "}"));
        assertThat(single.getStatusCode(), is(201));
    }

    @Test
    public void shouldShareOneLimitBetweenTheOpenAPIMatchersOfOneRequest() throws InterruptedException {
        // given
        String expectations = IntStream.range(0, 200)
            .mapToObj(index -> "{\"httpRequest\":{\"specUrlOrPayload\":" + reusedAtEveryLevel("3.0.3", 10).replace("\"reuse\"", "\"reuse" + index + "\"") + "},\"httpResponse\":{\"statusCode\":200}}")
            .collect(Collectors.joining(",", "[", "]"));

        // when
        HttpResponse response = handle(request("/mockserver/expectation").withMethod("PUT").withBody(expectations));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("the request matchers of the specs in this request would write out more than 2000000 characters together"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null), hasSize(3));
    }

    // as a JSON string, so the spec is loaded, and cached, under exactly this text
    private static String quoted(String spec) {
        return "\"" + spec.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static List<String> specsSharingOneLimit(String name) {
        return IntStream.range(0, 200)
            .mapToObj(index -> reusedAtEveryLevel("3.0.3", 10).replace("\"reuse\"", "\"" + name + index + "\"").replace("/reuse", "/" + name + index))
            .collect(Collectors.toList());
    }

    @Test
    public void shouldKeepNoParseOfTheSpecsOfARefusedImport() throws InterruptedException {
        // given - each spec loads, but together they are over the request's limit
        List<String> specs = specsSharingOneLimit("refusedImport");

        // when
        HttpResponse response = handle(request("/mockserver/openapi").withMethod("PUT").withBody(specs.stream().map(spec -> "{\"specUrlOrPayload\":" + quoted(spec) + "}").collect(Collectors.joining(",", "[", "]"))));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(response.getBodyAsString(), containsString("would write out more than 2000000 characters together"));
        assertThat(specs.stream().filter(OpenAPIParser::isCached).count(), is(0L));

        // and - a spec imported on its own stays cached
        assertThat(handle(request("/mockserver/openapi").withMethod("PUT").withBody("{\"specUrlOrPayload\":" + quoted(specs.get(0)) + "}")).getStatusCode(), is(201));
        assertThat(OpenAPIParser.isCached(specs.get(0)), is(true));
        OpenAPIParser.clearCache(specs.get(0));
    }

    @Test
    public void shouldKeepNoParseOfTheOpenAPIMatchersOfARefusedExpectationRequest() throws InterruptedException {
        // given
        List<String> specs = specsSharingOneLimit("refusedMatcher");

        // when
        HttpResponse response = handle(request("/mockserver/expectation").withMethod("PUT").withBody(specs.stream().map(spec -> "{\"httpRequest\":{\"specUrlOrPayload\":" + quoted(spec) + "},\"httpResponse\":{\"statusCode\":200}}").collect(Collectors.joining(",", "[", "]"))));

        // then
        assertThat(response.getStatusCode(), is(400));
        assertThat(specs.stream().filter(OpenAPIParser::isCached).count(), is(0L));
    }

    @Test
    public void shouldKeepNoParseOfARefusedImportWhileKeepingThoseOfTheImportsBeforeIt() {
        // given
        List<String> specs = specsSharingOneLimit("refusedAdd");
        int[] imported = {0};

        // when - each spec is imported on its own, as the MCP tool imports one, until the request's limit refuses one
        IllegalArgumentException refused = httpState.withControlPlaneRequestBudgets(() -> {
            for (String spec : specs) {
                try {
                    httpState.addOpenAPI(OpenAPIExpectation.openAPIExpectation(spec));
                    imported[0]++;
                } catch (IllegalArgumentException refusal) {
                    return refusal;
                }
            }
            return null;
        });

        // then
        assertThat(refused, notNullValue());
        assertThat(imported[0], greaterThan(0));
        assertThat(OpenAPIParser.isCached(specs.get(imported[0])), is(false));
        assertThat(OpenAPIParser.isCached(specs.get(imported[0] - 1)), is(true));
        specs.forEach(OpenAPIParser::clearCache);
    }

    private static class CapturingResponseWriter extends ResponseWriter {
        private final CountDownLatch written = new CountDownLatch(1);
        private volatile HttpResponse response;

        CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
            written.countDown();
        }
    }
}
