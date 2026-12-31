package org.mockserver.templates;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.templates.engine.ScenarioStateTemplateTestLock;
import org.mockserver.templates.engine.javascript.JavaScriptTemplateEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertThrows;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * {@code PUT /mockserver/template/test}: renders a template against a sample request and reports the result,
 * the failure with its template position, or what the template did that is probably a mistake.
 */
public class TemplateDryRunTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // two nested loops over the largest range, so it never finishes on its own
    private static final String VELOCITY_LOOPS_FOREVER = "#foreach($i in [1..2147483647])#foreach($j in [1..2147483647])#end#end{ \"statusCode\": 200 }";

    static JsonNode body(HttpResponse response) throws Exception {
        return OBJECT_MAPPER.readTree(response.getBodyAsString());
    }

    static ObjectNode input(String templateType, String template) {
        ObjectNode input = OBJECT_MAPPER.createObjectNode().put("templateType", templateType).put("template", template);
        input.putObject("request").put("method", "POST").put("path", "/orders/42").put("body", "{\"name\":\"tea\"}");
        return input;
    }

    static HttpResponse dryRun(TemplateDryRun dryRun, JsonNode input) throws Exception {
        return dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(input.toString()))
            .get(30, TimeUnit.SECONDS);
    }

    @Test
    public void rendersAVelocityResponseTemplateAgainstTheSampleRequest() throws Exception {
        HttpResponse response = dryRun(new TemplateDryRun(configuration()),
            input("VELOCITY", "{ \"statusCode\": 201, \"body\": \"$request.method $request.path\" }"));

        assertThat(response.getStatusCode(), is(200));
        JsonNode report = body(response);
        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("templateType").asText(), is("VELOCITY"));
        assertThat(report.path("actionType").asText(), is("RESPONSE_TEMPLATE"));
        assertThat(report.path("renderedResponse").path("statusCode").asInt(), is(201));
        assertThat(report.path("renderedResponse").path("body").asText(), is("POST /orders/42"));
        assertThat(report.has("warnings"), is(false));
    }

    @Test
    public void rendersAMustacheForwardTemplateAsARequest() throws Exception {
        ObjectNode input = input("MUSTACHE", "{ \"method\": \"GET\", \"path\": \"/upstream{{ request.path }}\" }").put("actionType", "FORWARD_TEMPLATE");

        JsonNode report = body(dryRun(new TemplateDryRun(configuration()), input));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("actionType").asText(), is("FORWARD_TEMPLATE"));
        assertThat(report.path("renderedRequest").path("path").asText(), is("/upstream/orders/42"));
    }

    @Test
    public void rendersAJavaScriptResponseTemplate() throws Exception {
        requireGraalJs();
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("JAVASCRIPT", "return { statusCode: 200, body: JSON.parse(request.body).name };")));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("renderedResponse").path("body").asText(), is("tea"));
    }

    @Test
    public void reportsAVelocityParseErrorWithItsLineAndColumn() throws Exception {
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("VELOCITY", "{\n  \"statusCode\": 200,\n  #if {\n}")));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("error").path("line").asInt(), is(3));
        assertThat(report.path("error").path("column").asInt(), is(7));
        assertThat(report.path("error").path("message").asText(), containsString("Encountered \"{\""));
    }

    @Test
    public void reportsAVelocityReferenceThatDidNotResolve() throws Exception {
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("VELOCITY", "{\n  \"statusCode\": 200,\n  \"body\": \"$request.heders\"\n}")));

        assertThat(report.path("valid").asBoolean(), is(true));
        JsonNode warning = report.path("warnings").get(0);
        assertThat(warning.path("message").asText(), startsWith("$request.heders did not resolve"));
        assertThat(warning.path("line").asInt(), is(3));
        assertThat(warning.path("column").asInt(), is(12));
    }

    @Test
    public void reportsEachMustacheVariableThatDidNotResolveWithItsLine() throws Exception {
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("MUSTACHE", "{\n  \"statusCode\": 200,\n  \"reasonPhrase\": \"{{reqest.method}}\",\n  \"body\": \"{{request.pth}}{{request.path}}{{missing}}\"\n}")));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("renderedResponse").path("body").asText(), is("/orders/42"));
        JsonNode warnings = report.path("warnings");
        assertThat(warnings.size(), is(3));
        assertThat(warnings.get(0).path("message").asText(), is("{{reqest.method}} did not resolve against this request, so it rendered as empty text"));
        assertThat(warnings.get(0).path("line").asInt(), is(3));
        assertThat(warnings.get(0).has("column"), is(false));
        assertThat(warnings.get(1).path("message").asText(), startsWith("{{request.pth}} did not resolve"));
        assertThat(warnings.get(1).path("line").asInt(), is(4));
        assertThat(warnings.get(2).path("message").asText(), startsWith("{{missing}} did not resolve"));
        assertThat(warnings.get(2).path("line").asInt(), is(4));
    }

    @Test
    public void reportsAMustacheVariableThatDidNotResolveInAForwardTemplate() throws Exception {
        ObjectNode input = input("MUSTACHE", "{ \"method\": \"GET\", \"path\": \"/upstream{{ request.pth }}\" }").put("actionType", "FORWARD_TEMPLATE");

        JsonNode report = body(dryRun(new TemplateDryRun(configuration()), input));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("renderedRequest").path("path").asText(), is("/upstream"));
        assertThat(report.path("warnings").size(), is(1));
        assertThat(report.path("warnings").get(0).path("message").asText(), startsWith("{{request.pth}} did not resolve"));
        assertThat(report.path("warnings").get(0).path("line").asInt(), is(1));
    }

    @Test
    public void doesNotWarnAboutMustacheVariablesThatResolveToAValueOrToNothing() throws Exception {
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("MUSTACHE", "{\n  \"statusCode\": 200,\n  \"body\": \"{{request.method}} {{ request.path }}{{request.secure}}{{#absent}}{{alsoAbsent}}{{/absent}}{{^absent}} none{{/absent}} {{#jsonPath}}$.name{{/jsonPath}}{{jsonPathResult}}\"\n}")));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("renderedResponse").path("body").asText(), is("POST /orders/42 none tea"));
        assertThat(report.has("warnings"), is(false));
    }

    @Test
    public void reportsAtMostAFixedNumberOfMustacheVariablesThatDidNotResolve() throws Exception {
        StringBuilder template = new StringBuilder("{ \"statusCode\": 200, \"body\": \"");
        for (int i = 0; i < 30; i++) {
            template.append("{{missing").append(i).append("}}");
        }
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()), input("MUSTACHE", template.append("\" }").toString())));

        assertThat(report.path("valid").asBoolean(), is(true));
        assertThat(report.path("warnings").size(), is(20));
        assertThat(report.path("warnings").get(0).path("message").asText(), startsWith("{{missing0}} did not resolve"));
    }

    @Test
    public void reportsAJavaScriptErrorInTemplateCoordinatesWithAHint() throws Exception {
        requireGraalJs();
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("JAVASCRIPT", "var status = 200;\nreturn { statusCode: status, body: requestBody };")));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("error").path("line").asInt(), is(2));
        assertThat(report.path("error").path("column").asInt(), is(36));
        assertThat(report.path("error").path("hint").asText(), startsWith("requestBody is not defined"));
    }

    @Test
    public void reportsOutputThatIsNotAValidResponseWithTheValidationErrorsAndTheOutput() throws Exception {
        JsonNode report = body(dryRun(new TemplateDryRun(configuration()),
            input("VELOCITY", "{ \"statusCode\": \"two hundred\" }")));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("error").path("message").asText(), containsString("serving it would answer with a 500"));
        assertThat(report.path("error").path("validationErrors").asText(), containsString("statusCode"));
        assertThat(report.path("renderedOutput").asText(), containsString("two hundred"));
    }

    @Test
    public void saysOutputThatIsNotValidWouldAnswerWithNotFoundOrBadGatewayWhenTemplateFailureIsNotAServerError() throws Exception {
        TemplateDryRun dryRun = new TemplateDryRun(configuration().templateFailureAsServerError(false));

        JsonNode responseReport = body(dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": \"two hundred\" }")));
        JsonNode forwardReport = body(dryRun(dryRun, input("VELOCITY", "this is not a request").put("actionType", "FORWARD_TEMPLATE")));

        assertThat(responseReport.path("error").path("message").asText(), is("the template rendered output that is not a valid response, so serving it would answer with a 404"));
        assertThat(forwardReport.path("error").path("message").asText(), is("the template rendered output that is not a valid request, so serving it would answer with a 502"));
    }

    @Test
    public void reportsAForwardTemplateWhoseOutputIsNotARequest() throws Exception {
        ObjectNode input = input("VELOCITY", "this is not a request").put("actionType", "FORWARD_TEMPLATE");

        JsonNode report = body(dryRun(new TemplateDryRun(configuration()), input));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("error").path("message").asText(), containsString("serving it would answer with a 500"));
        assertThat(report.path("renderedOutput").asText(), is("this is not a request"));
    }

    @Test
    public void cutsOffAJavaScriptBusyLoopAtTheConfiguredTimeout() throws Exception {
        requireGraalJs();
        Configuration configuration = configuration().javascriptTemplateExecutionTimeout(300L);
        TemplateDryRun dryRun = new TemplateDryRun(configuration, 300L, 20_000L);
        long start = System.nanoTime();

        JsonNode report = body(dryRun(dryRun, input("JAVASCRIPT", "while (true) {}")));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), containsString("exceeded the configured timeout of 300ms"));
        assertThat(report.path("error").path("message").asText(), not(containsString("set it to 0")));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(20_000L));
        // the engine still renders after a cancellation; the timeout is read per render, so raise it
        // so this uncached follow-up render cannot itself time out
        configuration.javascriptTemplateExecutionTimeout(5_000L);
        JsonNode followUp = body(dryRun(dryRun, input("JAVASCRIPT", "return { statusCode: 204 };")));
        assertThat(followUp.toString(), followUp.path("valid").asBoolean(), is(true));
    }

    @Test
    public void cutsOffAJavaScriptBusyLoopEvenWhenTheTimeoutIsDisabled() throws Exception {
        requireGraalJs();
        TemplateDryRun dryRun = new TemplateDryRun(configuration().javascriptTemplateExecutionTimeout(-1L), 300L, 20_000L);

        JsonNode report = body(dryRun(dryRun, input("JAVASCRIPT", "while (true) {}")));

        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), containsString("javascriptTemplateExecutionTimeout is 0 or less"));
        assertThat(report.path("error").path("message").asText(), containsString("a dry run always stops a JavaScript template after 300ms"));
        assertThat(report.path("error").path("message").asText(), not(containsString("set it to 0")));
    }

    @Test
    public void answersAtTheDeadlineWhileATemplateIsStillRunning() throws Exception {
        requireGraalJs();
        // a negative grace puts the response deadline before the template's own timeout
        TemplateDryRun dryRun = new TemplateDryRun(configuration().javascriptTemplateExecutionTimeout(3_000L), 3_000L, -2_700L);
        long start = System.nanoTime();

        JsonNode report = body(dryRun(dryRun, input("JAVASCRIPT", "while (true) {}")));

        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), startsWith("the template did not finish within 300ms"));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(2_500L));
    }

    @Test
    public void stopsAVelocityLoopAtTheVelocityTimeout() throws Exception {
        TemplateDryRun dryRun = new TemplateDryRun(configuration().velocityTemplateExecutionTimeout(300L).javascriptTemplateExecutionTimeout(20_000L), 5_000L, 20_000L);
        long start = System.nanoTime();

        JsonNode report = body(dryRun(dryRun, input("VELOCITY", VELOCITY_LOOPS_FOREVER)));

        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), containsString("exceeded the configured timeout of 300ms"));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), lessThan(20_000L));
        // the thread was released: the next dry run renders
        assertThat(body(dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 204 }"))).path("valid").asBoolean(), is(true));
    }

    @Test
    public void stopsAVelocityLoopEvenWhenTheVelocityTimeoutIsDisabled() throws Exception {
        TemplateDryRun dryRun = new TemplateDryRun(configuration().velocityTemplateExecutionTimeout(0L), 300L, 2_000L);

        JsonNode report = body(dryRun(dryRun, input("VELOCITY", VELOCITY_LOOPS_FOREVER)));

        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), containsString("a dry run always stops a Velocity template after 300ms"));
        assertThat(report.path("error").path("message").asText(), not(containsString("set it to 0")));
        assertThat(body(dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 204 }"))).path("valid").asBoolean(), is(true));
    }

    @Test
    public void answersAtTheVelocityDeadlineWhileAVelocityTemplateIsStillRunning() throws Exception {
        // a negative grace puts the response deadline before the template's own timeout
        TemplateDryRun dryRun = new TemplateDryRun(configuration().velocityTemplateExecutionTimeout(3_000L).javascriptTemplateExecutionTimeout(20_000L), 3_000L, -2_700L);

        JsonNode report = body(dryRun(dryRun, input("VELOCITY", VELOCITY_LOOPS_FOREVER)));

        assertThat(report.path("timedOut").asBoolean(), is(true));
        assertThat(report.path("error").path("message").asText(), startsWith("the template did not finish within 300ms"));
        assertThat(report.path("error").path("message").asText(), containsString("long Java call"));
        assertThat(report.path("error").path("message").asText(), not(containsString("cannot be cancelled")));
    }

    @Test
    public void capsAnEngineMessageSoTheReportStaysSmall() throws Exception {
        requireGraalJs();
        HttpResponse response = dryRun(new TemplateDryRun(configuration()),
            input("JAVASCRIPT", "throw new Error('x'.repeat(3000000));"));

        JsonNode report = body(response);
        assertThat(report.path("valid").asBoolean(), is(false));
        assertThat(report.path("error").path("message").asText().length(), is(TemplateDryRun.MAX_REPORTED_MESSAGE_CHARS));
        assertThat(report.path("error").path("messageTruncated").asBoolean(), is(true));
        assertThat(response.getBodyAsString().length(), lessThan(4 * TemplateDryRun.MAX_REPORTED_MESSAGE_CHARS));
    }

    @Test
    public void capsWarningsCopiedFromTheTemplate() throws Exception {
        ScenarioStateTemplateTestLock.LOCK.lock();
        try {
            StringBuilder template = new StringBuilder();
            for (int i = 0; i < 60; i++) {
                template.append("$scenario.set('s").append(i).append("', '").append("y".repeat(100_000)).append("')");
            }
            template.append("{ \"statusCode\": 200 }");

            HttpResponse response = dryRun(new TemplateDryRun(configuration()), input("VELOCITY", template.toString()));

            JsonNode warnings = body(response).path("warnings");
            assertThat(warnings.size(), is(TemplateDryRun.MAX_WARNINGS));
            assertThat(warnings.get(0).path("message").asText().length(), is(TemplateDryRun.MAX_REPORTED_WARNING_CHARS));
            assertThat(warnings.get(0).path("messageTruncated").asBoolean(), is(true));
            assertThat(response.getBodyAsString().length(), lessThan(2 * TemplateDryRun.MAX_WARNINGS * TemplateDryRun.MAX_REPORTED_WARNING_CHARS));
        } finally {
            ScenarioStateTemplateTestLock.LOCK.unlock();
        }
    }

    @Test
    public void keepsTheServingSandbox() throws Exception {
        requireGraalJs();
        TemplateDryRun dryRun = new TemplateDryRun(configuration());

        JsonNode javaScript = body(dryRun(dryRun, input("JAVASCRIPT",
            "var runtime = Java.type('java.lang.Runtime'); return { statusCode: 200, body: '' + runtime.getRuntime() };")));
        assertThat(javaScript.path("valid").asBoolean(), is(false));
        assertThat(javaScript.path("error").path("message").asText(), containsString("java.lang.Runtime"));

        JsonNode velocity = body(dryRun(dryRun, input("VELOCITY",
            "{ \"statusCode\": 200, \"body\": \"$request.getClass().forName('java.lang.Runtime')\" }")));
        assertThat(velocity.path("valid").asBoolean(), is(true));
        assertThat(velocity.path("renderedResponse").path("body").asText(), is("$request.getClass().forName('java.lang.Runtime')"));
    }

    @Test
    public void refusesADryRunWhileTheMaximumAreRunning() throws Exception {
        requireGraalJs();
        TemplateDryRun dryRun = new TemplateDryRun(configuration().javascriptTemplateExecutionTimeout(2_000L));
        ObjectNode busyLoop = input("JAVASCRIPT", "while (true) {}");
        CompletableFuture<?>[] running = new CompletableFuture<?>[TemplateDryRun.MAX_CONCURRENT_DRY_RUNS];
        for (int i = 0; i < running.length; i++) {
            running[i] = dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(busyLoop.toString()));
        }

        HttpResponse refused = dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 200 }"));

        assertThat(refused.getStatusCode(), is(429));
        assertThat(body(refused).path("error").asText(), containsString("already running"));
        assertThat(body(refused).path("error").asText(), containsString("a Velocity template inside one long Java call keeps it until that call returns"));
        CompletableFuture.allOf(running).get(30, TimeUnit.SECONDS);
        assertThat(dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 200 }")).getStatusCode(), is(200));
    }

    @Test
    public void acceptsADryRunSentAsSoonAsTheRunningOnesHaveAnswered() throws Exception {
        requireGraalJs();
        TemplateDryRun dryRun = new TemplateDryRun(configuration().javascriptTemplateExecutionTimeout(1_000L));
        ObjectNode busyLoop = input("JAVASCRIPT", "while (true) {}");
        CompletableFuture<CompletableFuture<HttpResponse>> sentOnAnswer = new CompletableFuture<>();
        // each answer's callback runs on its dry run's thread and waits for the other's, so the next dry
        // run is sent while every dry run thread is still delivering its answer, as a server's writer does
        CyclicBarrier bothAnswered = new CyclicBarrier(TemplateDryRun.MAX_CONCURRENT_DRY_RUNS,
            () -> sentOnAnswer.complete(dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(input("VELOCITY", "{ \"statusCode\": 200 }").toString()))));
        List<String> answeringThreads = new CopyOnWriteArrayList<>();
        CompletableFuture<?>[] running = new CompletableFuture<?>[TemplateDryRun.MAX_CONCURRENT_DRY_RUNS];
        for (int i = 0; i < running.length; i++) {
            running[i] = dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(busyLoop.toString()))
                .thenRun(() -> {
                    answeringThreads.add(Thread.currentThread().getName());
                    try {
                        bothAnswered.await(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
        }

        HttpResponse next = sentOnAnswer.get(30, TimeUnit.SECONDS).get(30, TimeUnit.SECONDS);

        assertThat(answeringThreads, everyItem(is("MockServer-TemplateDryRun")));
        assertThat(next.getStatusCode(), is(200));
        CompletableFuture.allOf(running).get(30, TimeUnit.SECONDS);
    }

    @Test
    public void keepsTheSlotOfADryRunThatIsStillRunningAfterItsAnswer() throws Exception {
        requireGraalJs();
        // a negative grace answers at 300ms, while the JavaScript engine runs the loop on to 3s
        TemplateDryRun dryRun = new TemplateDryRun(configuration().javascriptTemplateExecutionTimeout(3_000L), 3_000L, -2_700L);
        ObjectNode busyLoop = input("JAVASCRIPT", "while (true) {}");
        CompletableFuture<?>[] running = new CompletableFuture<?>[TemplateDryRun.MAX_CONCURRENT_DRY_RUNS];
        for (int i = 0; i < running.length; i++) {
            running[i] = dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(busyLoop.toString()));
        }
        for (CompletableFuture<?> answer : running) {
            assertThat(body((HttpResponse) answer.get(30, TimeUnit.SECONDS)).path("timedOut").asBoolean(), is(true));
        }

        HttpResponse refused = dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 200 }"));

        assertThat(refused.getStatusCode(), is(429));
        assertThat(body(refused).path("error").asText(), containsString("already running"));
    }

    @Test
    public void answersAtOnceAndFreesTheSlotWhenNoThreadCanBeCreated() throws Exception {
        AtomicInteger threadsThatFailToStart = new AtomicInteger(TemplateDryRun.MAX_CONCURRENT_DRY_RUNS);
        TemplateDryRun dryRun = new TemplateDryRun(configuration(), TemplateDryRun.TIMEOUT_WHEN_DISABLED_MILLIS, TemplateDryRun.RESPONSE_GRACE_MILLIS,
            TemplateDryRun.newExecutor(runnable -> {
                Thread thread = new Thread(runnable, "MockServer-TemplateDryRun") {
                    @Override
                    public synchronized void start() {
                        if (threadsThatFailToStart.getAndDecrement() > 0) {
                            throw new OutOfMemoryError("unable to create native thread: possibly out of memory or process/resource limits reached");
                        }
                        super.start();
                    }
                };
                thread.setDaemon(true);
                return thread;
            }));

        for (int i = 0; i < TemplateDryRun.MAX_CONCURRENT_DRY_RUNS; i++) {
            CompletableFuture<HttpResponse> notStarted = dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 200 }")));
            assertThat(notStarted.isDone(), is(true));
            assertThat(notStarted.get().getStatusCode(), is(503));
            assertThat(body(notStarted.get()).path("error").asText(), is("the template dry run could not start: unable to create native thread: possibly out of memory or process/resource limits reached"));
        }

        assertThat(dryRun(dryRun, input("VELOCITY", "{ \"statusCode\": 200 }")).getStatusCode(), is(200));
    }

    @Test
    public void neverRendersOrFreesTheSlotAgainForATaskQueuedBeforeExecuteFailed() throws Exception {
        StubExecutor executor = new StubExecutor();
        TemplateDryRun dryRun = new TemplateDryRun(configuration(), TemplateDryRun.TIMEOUT_WHEN_DISABLED_MILLIS, TemplateDryRun.RESPONSE_GRACE_MILLIS, executor);
        executor.throwAfterAccepting = new OutOfMemoryError("unable to create native thread");

        CompletableFuture<HttpResponse> notStarted = dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 200 }")));
        assertThat(notStarted.isDone(), is(true));
        assertThat(notStarted.get().getStatusCode(), is(503));
        executor.held.remove(0).run();

        assertThat(notStarted.get().getStatusCode(), is(503));
        assertEverySlotIsFreeExactlyOnce(dryRun, executor);
    }

    @Test
    public void answersFromTheTaskAndFreesTheSlotOnceWhenExecuteFailsAfterTheTaskStarted() throws Exception {
        StubExecutor executor = new StubExecutor();
        TemplateDryRun dryRun = new TemplateDryRun(configuration(), TemplateDryRun.TIMEOUT_WHEN_DISABLED_MILLIS, TemplateDryRun.RESPONSE_GRACE_MILLIS, executor);
        executor.runInline = true;
        executor.throwAfterAccepting = new OutOfMemoryError("unable to create native thread");

        CompletableFuture<HttpResponse> answered = dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 201 }")));

        assertThat(answered.isDone(), is(true));
        assertThat(body(answered.get()).path("renderedResponse").path("statusCode").asInt(), is(201));
        assertEverySlotIsFreeExactlyOnce(dryRun, executor);
    }

    @Test
    public void freesTheSlotAndRethrowsAnyOtherErrorFromExecute() throws Exception {
        StubExecutor executor = new StubExecutor();
        TemplateDryRun dryRun = new TemplateDryRun(configuration(), TemplateDryRun.TIMEOUT_WHEN_DISABLED_MILLIS, TemplateDryRun.RESPONSE_GRACE_MILLIS, executor);
        executor.throwAfterAccepting = new NoClassDefFoundError("a class the pool needs");

        NoClassDefFoundError thrown = assertThrows(NoClassDefFoundError.class, () -> dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 200 }"))));

        assertThat(thrown.getMessage(), is("a class the pool needs"));
        executor.held.remove(0).run();
        assertEverySlotIsFreeExactlyOnce(dryRun, executor);
    }

    /**
     * Holds every slot with a task that never runs: each is accepted while a slot is free, and one more is refused.
     */
    private static void assertEverySlotIsFreeExactlyOnce(TemplateDryRun dryRun, StubExecutor executor) throws Exception {
        executor.runInline = false;
        for (int i = 0; i < TemplateDryRun.MAX_CONCURRENT_DRY_RUNS; i++) {
            assertThat("dry run " + (i + 1) + " is accepted", dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 200 }"))).isDone(), is(false));
        }
        CompletableFuture<HttpResponse> refused = dryRun.test(dryRunRequest(input("VELOCITY", "{ \"statusCode\": 200 }")));
        assertThat(refused.isDone(), is(true));
        assertThat(refused.get().getStatusCode(), is(429));
    }

    private static HttpRequest dryRunRequest(JsonNode input) {
        return request().withMethod("PUT").withPath("/mockserver/template/test").withBody(input.toString());
    }

    /**
     * Holds each task, or runs it on the caller's thread, then throws the error it was given, once.
     */
    private static final class StubExecutor implements Executor {
        private final List<Runnable> held = new ArrayList<>();
        private boolean runInline;
        private Error throwAfterAccepting;

        @Override
        public void execute(Runnable task) {
            if (runInline) {
                task.run();
            } else {
                held.add(task);
            }
            Error error = throwAfterAccepting;
            throwAfterAccepting = null;
            if (error != null) {
                throw error;
            }
        }
    }

    @Test
    public void rejectsInvalidInputWithABadRequest() throws Exception {
        TemplateDryRun dryRun = new TemplateDryRun(configuration());

        assertBadRequest(dryRun, "", "a body is required");
        assertBadRequest(dryRun, "[]", "must be a JSON object");
        assertBadRequest(dryRun, "{\"templateType\":\"FREEMARKER\",\"template\":\"x\"}", "templateType must be");
        assertBadRequest(dryRun, "{\"templateType\":\"VELOCITY\"}", "template is required");
        assertBadRequest(dryRun, "{\"templateType\":\"VELOCITY\",\"template\":\"x\",\"actionType\":\"RESPONSE\"}", "actionType must be");
        assertBadRequest(dryRun, "{\"templateType\":\"VELOCITY\",\"template\":\"x\",\"request\":{\"method\":7}}", "request is not a valid request");
    }

    private static void assertBadRequest(TemplateDryRun dryRun, String body, String error) throws Exception {
        HttpResponse response = dryRun.test(request().withMethod("PUT").withPath("/mockserver/template/test").withBody(body)).get(30, TimeUnit.SECONDS);
        assertThat(response.getStatusCode(), is(400));
        assertThat(body(response).path("error").asText(), containsString(error));
    }

    private static void requireGraalJs() {
        assertThat("GraalJS is on mockserver-core's test classpath", JavaScriptTemplateEngine.isPolyglotAvailable(), is(true));
    }

    @Test
    public void capsLongRenderedOutputWithoutSplittingAnEmojiAtTheCut() throws Exception {
        String template = "a".repeat(TemplateDryRun.MAX_REPORTED_OUTPUT_CHARS - 1) + "\uD83D\uDE00" + "b".repeat(10);

        JsonNode report = body(dryRun(new TemplateDryRun(configuration()), input("VELOCITY", template)));

        assertThat(report.path("renderedOutputTruncated").asBoolean(), is(true));
        assertThat(report.path("renderedOutput").asText(), is("a".repeat(TemplateDryRun.MAX_REPORTED_OUTPUT_CHARS - 1)));
    }

    @Test
    public void capsALongWarningWithoutSplittingAnEmojiAtTheCut() throws Exception {
        String messagePrefix = "scenario.set(\"s\", \"";
        String state = "y".repeat(TemplateDryRun.MAX_REPORTED_WARNING_CHARS - 1 - messagePrefix.length()) + "😀" + "z".repeat(10);
        ScenarioStateTemplateTestLock.LOCK.lock();
        try {
            JsonNode warnings = body(dryRun(new TemplateDryRun(configuration()),
                input("VELOCITY", "$scenario.set('s', '" + state + "'){ \"statusCode\": 200 }"))).path("warnings");

            String message = warnings.get(0).path("message").asText();
            assertThat(warnings.get(0).path("messageTruncated").asBoolean(), is(true));
            assertThat(Character.isHighSurrogate(message.charAt(message.length() - 1)), is(false));
            assertThat(message, is(messagePrefix + "y".repeat(TemplateDryRun.MAX_REPORTED_WARNING_CHARS - 1 - messagePrefix.length())));
        } finally {
            ScenarioStateTemplateTestLock.LOCK.unlock();
        }
    }
}
