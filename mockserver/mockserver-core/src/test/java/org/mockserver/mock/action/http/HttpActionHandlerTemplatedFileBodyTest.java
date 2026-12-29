package org.mockserver.mock.action.http;

import com.sun.net.httpserver.HttpServer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.crud.CrudDispatcher;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.AfterAction;
import org.mockserver.model.FailurePolicy;
import org.mockserver.model.HttpOverrideForwardedRequest;
import org.mockserver.model.HttpTemplate;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpTemplate.template;

/**
 * A response, forward, override-forward response or webhook template that renders a FILE body, driven through the real
 * data-plane action handler. While {@code controlPlaneNamespaceMapping} is set a response answers a logged 500 and a
 * webhook is not sent, and no file is read, whichever engine rendered it and whoever created the expectation; without
 * a mapping the rendered FILE body is served or sent as before.
 */
public class HttpActionHandlerTemplatedFileBodyTest {

    private static final String SECRET = "TOP-SECRET-FILE-CONTENT";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private Scheduler scheduler;
    private final AtomicReference<Expectation> matchedExpectation = new AtomicReference<>();
    private final List<LogEntry> logged = new CopyOnWriteArrayList<>();
    private String secretPath;
    private HttpServer upstream;
    private NioEventLoopGroup forwardClientGroup;
    private final List<String> upstreamBodies = new CopyOnWriteArrayList<>();

    @Before
    public void createSecret() throws Exception {
        File secret = temporaryFolder.newFile("secret.txt");
        Files.write(secret.toPath(), SECRET.getBytes(StandardCharsets.UTF_8));
        secretPath = secret.getAbsolutePath();
    }

    @After
    public void stopScheduler() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        if (forwardClientGroup != null) {
            forwardClientGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
    }

    // only a test that forwards or sends a webhook creates it
    private synchronized EventLoopGroup forwardClientGroup() {
        if (forwardClientGroup == null) {
            forwardClientGroup = new NioEventLoopGroup(2);
        }
        return forwardClientGroup;
    }

    // answers every request with 200 "upstream", keeping each request body
    private int startUpstream() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] answer = "upstream".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        upstream.start();
        return upstream.getAddress().getPort();
    }

    private static boolean mentionsTheRefusal(LogEntry entry) {
        if (String.valueOf(entry.getMessage()).contains(TemplatedFileBodyRefusal.REASON)) {
            return true;
        }
        for (Throwable cause = entry.getThrowable(); cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (String.valueOf(cause.getMessage()).contains(TemplatedFileBodyRefusal.REASON)) {
                return true;
            }
        }
        return false;
    }

    private void awaitRefusalLogged(String what) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (logged.stream().noneMatch(HttpActionHandlerTemplatedFileBodyTest::mentionsTheRefusal) && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(what, logged.stream().anyMatch(HttpActionHandlerTemplatedFileBodyTest::mentionsTheRefusal), is(true));
        assertThat(what, logged.stream().noneMatch(entry -> String.valueOf(entry.getMessage()).contains(SECRET)), is(true));
    }

    private String fileBodyJson() {
        return "\"body\": { \"type\": \"FILE\", \"filePath\": \"" + secretPath + "\" }";
    }

    private String webhookRenderingAFileBody(int port) {
        return "{ \"method\": \"POST\", \"path\": \"/hook\", \"headers\": { \"host\": [\"127.0.0.1:" + port + "\"] }, " + fileBodyJson() + " }";
    }

    private HttpActionHandler handler(Configuration configuration) {
        MockServerLogger mockServerLogger = spy(new MockServerLogger(HttpActionHandlerTemplatedFileBodyTest.class));
        doAnswer(invocation -> {
            logged.add(invocation.getArgument(0));
            return null;
        }).when(mockServerLogger).logEvent(any(LogEntry.class));
        // a webhook that is not sent is logged at INFO
        doReturn(true).when(mockServerLogger).isEnabledForInstance(any(Level.class));
        scheduler = new Scheduler(configuration, mockServerLogger);
        HttpState httpState = mock(HttpState.class);
        when(httpState.getScheduler()).thenReturn(scheduler);
        when(httpState.getMockServerLogger()).thenReturn(mockServerLogger);
        when(httpState.getUniqueLoopPreventionHeaderName()).thenReturn("x-forwarded-by");
        when(httpState.getUniqueLoopPreventionHeaderValue()).thenReturn("MockServer_templated_file_body_test");
        when(httpState.getCrudDispatcher()).thenReturn(new CrudDispatcher());
        when(httpState.firstMatchingExpectation(any(HttpRequest.class))).thenAnswer(invocation -> matchedExpectation.get());
        return new HttpActionHandler(configuration, this::forwardClientGroup, httpState, null, null);
    }

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
    }

    private HttpResponse dispatch(HttpActionHandler actionHandler, Expectation expectation) throws Exception {
        matchedExpectation.set(expectation);
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        CompletableFuture<HttpResponse> written = new CompletableFuture<>();
        doAnswer(invocation -> {
            written.complete(invocation.getArgument(1));
            return null;
        }).when(responseWriter).writeResponse(any(HttpRequest.class), any(HttpResponse.class), anyBoolean());
        actionHandler.processAction(request("/templated"), responseWriter, null, Collections.emptySet(), false, true);
        return written.get(10, TimeUnit.SECONDS);
    }

    private List<HttpTemplate> responseTemplatesRenderingAFileBody() {
        String fileBody = "\"body\": { \"type\": \"FILE\", \"filePath\": \"" + secretPath + "\" }";
        return List.of(
            template(HttpTemplate.TemplateType.VELOCITY, "{ \"statusCode\": 200, " + fileBody + " }"),
            template(HttpTemplate.TemplateType.MUSTACHE, "{ \"statusCode\": 200, " + fileBody + " }"),
            template(HttpTemplate.TemplateType.JAVASCRIPT, "return { 'statusCode': 200, 'body': { 'type': 'FILE', 'filePath': '" + secretPath + "' } };")
        );
    }

    private void assertRefusedWithoutReadingTheFile(HttpResponse response, String what) {
        assertThat(what, response.getStatusCode(), is(500));
        assertThat(what, response.getBodyAsString(), is("Error reading file for response body"));
        assertThat(what, response.getBodyAsString(), not(containsString(SECRET)));
        assertThat(what, logged.stream().anyMatch(entry -> String.valueOf(entry.getMessage()).contains(TemplatedFileBodyRefusal.REASON)), is(true));
        assertThat(what, logged.stream().noneMatch(entry -> String.valueOf(entry.getMessage()).contains(SECRET)), is(true));
    }

    @Test
    public void withAMappingAResponseTemplateRenderingAFileBodyAnswersALogged500ForEveryEngine() throws Exception {
        HttpActionHandler actionHandler = handler(mapped().javascriptTemplateExecutionTimeout(0L));
        for (HttpTemplate responseTemplate : responseTemplatesRenderingAFileBody()) {
            logged.clear();
            HttpResponse response = dispatch(actionHandler, new Expectation(request("/templated")).thenRespond(responseTemplate));
            assertRefusedWithoutReadingTheFile(response, responseTemplate.getTemplateType().name());
        }
    }

    @Test
    public void withAMappingAForwardTemplateRenderingAFileBodyAnswersALogged500WithoutForwarding() throws Exception {
        HttpActionHandler actionHandler = handler(mapped());
        String forward = "{ \"method\": \"POST\", \"path\": \"/upstream\", \"headers\": { \"host\": [\"127.0.0.1:1\"] }, \"body\": { \"type\": \"FILE\", \"filePath\": \"" + secretPath + "\" } }";
        for (HttpTemplate.TemplateType templateType : List.of(HttpTemplate.TemplateType.VELOCITY, HttpTemplate.TemplateType.MUSTACHE)) {
            logged.clear();
            HttpResponse response = dispatch(actionHandler, new Expectation(request("/templated")).thenForward(template(templateType, forward)));
            assertRefusedWithoutReadingTheFile(response, "forward " + templateType);
        }
    }

    @Test
    public void withAMappingAnOverrideForwardResponseTemplateRenderingAFileBodyAnswersALogged500() throws Exception {
        int port = startUpstream();
        HttpActionHandler actionHandler = handler(mapped());
        for (HttpTemplate.TemplateType templateType : List.of(HttpTemplate.TemplateType.VELOCITY, HttpTemplate.TemplateType.MUSTACHE)) {
            logged.clear();
            HttpResponse response = dispatch(actionHandler, overrideForwardRenderingAFileBody(port, templateType));
            assertRefusedWithoutReadingTheFile(response, "override forward response " + templateType);
        }
    }

    @Test
    public void withoutAMappingAnOverrideForwardResponseTemplateRenderingAFileBodyIsServedAsBefore() throws Exception {
        int port = startUpstream();
        HttpResponse response = dispatch(handler(configuration()), overrideForwardRenderingAFileBody(port, HttpTemplate.TemplateType.VELOCITY));
        assertThat(response.getStatusCode(), is(200));
        assertThat(new String(response.getBodyAsRawBytes(), StandardCharsets.UTF_8), is(SECRET));
    }

    private Expectation overrideForwardRenderingAFileBody(int port, HttpTemplate.TemplateType templateType) {
        return new Expectation(request("/templated")).thenForward(HttpOverrideForwardedRequest.forwardOverriddenRequest(request().withHeader("Host", "127.0.0.1:" + port))
            .withResponseTemplate(template(templateType, "{ \"statusCode\": 200, " + fileBodyJson() + " }")));
    }

    @Test
    public void withAMappingAWebhookTemplateRenderingAFileBodyIsNotSentBeforeOrAfterTheResponse() throws Exception {
        int port = startUpstream();
        HttpActionHandler actionHandler = handler(mapped());
        for (HttpTemplate.TemplateType templateType : List.of(HttpTemplate.TemplateType.VELOCITY, HttpTemplate.TemplateType.MUSTACHE)) {
            logged.clear();
            HttpResponse beforeResponse = dispatch(actionHandler, new Expectation(request("/templated"))
                .withBeforeAction(AfterAction.beforeAction().withHttpRequestTemplate(template(templateType, webhookRenderingAFileBody(port))).withFailurePolicy(FailurePolicy.FAIL_FAST))
                .thenRespond(response("served")));
            assertThat("before " + templateType, beforeResponse.getStatusCode(), is(502));
            assertThat("before " + templateType, beforeResponse.getBodyAsString(), containsString(TemplatedFileBodyRefusal.REASON));
            assertThat("before " + templateType, beforeResponse.getBodyAsString(), not(containsString(SECRET)));
            awaitRefusalLogged("before " + templateType);

            logged.clear();
            HttpResponse afterResponse = dispatch(actionHandler, new Expectation(request("/templated"))
                .withAfterAction(AfterAction.afterAction().withHttpRequestTemplate(template(templateType, webhookRenderingAFileBody(port))))
                .thenRespond(response("served")));
            assertThat("after " + templateType, afterResponse.getBodyAsString(), is("served"));
            awaitRefusalLogged("after " + templateType);
        }
        assertThat(upstreamBodies, is(List.of()));
    }

    @Test
    public void withoutAMappingAWebhookTemplateRenderingAFileBodyIsSentAsBefore() throws Exception {
        int port = startUpstream();
        HttpResponse response = dispatch(handler(configuration()), new Expectation(request("/templated"))
            .withAfterAction(AfterAction.afterAction().withHttpRequestTemplate(template(HttpTemplate.TemplateType.VELOCITY, webhookRenderingAFileBody(port))))
            .thenRespond(response("served")));
        assertThat(response.getBodyAsString(), is("served"));
        long deadline = System.currentTimeMillis() + 10_000;
        while (upstreamBodies.isEmpty() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        // a webhook sends a FILE body's path, not the file
        assertThat(upstreamBodies, is(List.of(secretPath)));
    }

    @Test
    public void withoutAMappingAResponseTemplateRenderingAFileBodyIsServedAsBefore() throws Exception {
        HttpActionHandler actionHandler = handler(configuration().javascriptTemplateExecutionTimeout(0L));
        for (HttpTemplate responseTemplate : responseTemplatesRenderingAFileBody()) {
            HttpResponse response = dispatch(actionHandler, new Expectation(request("/templated")).thenRespond(responseTemplate));
            assertThat(responseTemplate.getTemplateType().name(), response.getStatusCode(), is(200));
            assertThat(responseTemplate.getTemplateType().name(), new String(response.getBodyAsRawBytes(), StandardCharsets.UTF_8), is(SECRET));
        }
    }
}
