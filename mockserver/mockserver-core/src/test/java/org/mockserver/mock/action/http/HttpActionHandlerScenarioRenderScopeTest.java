package org.mockserver.mock.action.http;

import com.sun.net.httpserver.HttpServer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.HttpContent;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.grpc.GrpcStreamMessageTemplateRenderer;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.RequestMatchers;
import org.mockserver.mock.crud.CrudDispatcher;
import org.mockserver.model.AfterAction;
import org.mockserver.model.Delay;
import org.mockserver.model.FailurePolicy;
import org.mockserver.model.FileBody;
import org.mockserver.model.GrpcStreamMessage;
import org.mockserver.model.HttpOverrideForwardedRequest;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.HttpTemplate;
import org.mockserver.model.SseEvent;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.templates.TemplateDryRun;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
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
 * While {@code controlPlaneNamespaceMapping} is set, every route that renders a template binds the {@code scenario}
 * helper for an expectation with no namespace, an administrator's, and not for an expectation with a namespace, as
 * scenario state is shared by every namespace. Driven through the real data-plane action handler where the route
 * has no channel, and through the stream handlers and renderers where it has.
 * <p>
 * An unset scenario reads as {@code Started}, so a render that holds {@code Started} has reached the scenario helper.
 */
public class HttpActionHandlerScenarioRenderScopeTest {

    private static final String VELOCITY_SCENARIO = "$scenario.get('render-scope-flow')";
    private static final String MUSTACHE_SCENARIO = "{{#scenario.get}}render-scope-flow{{/scenario.get}}";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private Scheduler scheduler;
    private final AtomicReference<Expectation> matchedExpectation = new AtomicReference<>();
    private final List<LogEntry> logged = new CopyOnWriteArrayList<>();
    private HttpServer upstream;
    private NioEventLoopGroup forwardClientGroup;
    private final List<String> upstreamBodies = new CopyOnWriteArrayList<>();

    @After
    public void stop() {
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

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"))).javascriptTemplateExecutionTimeout(0L);
    }

    private static Expectation administrators(String id) {
        return new Expectation(request("/rendered")).withId(id);
    }

    private static Expectation namespaced(String id) {
        return new Expectation(request("/rendered")).withId(id).withNamespace("payments");
    }

    private synchronized EventLoopGroup forwardClientGroup() {
        if (forwardClientGroup == null) {
            forwardClientGroup = new NioEventLoopGroup(2);
        }
        return forwardClientGroup;
    }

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

    private HttpActionHandler handler(Configuration configuration) {
        MockServerLogger mockServerLogger = spy(new MockServerLogger(HttpActionHandlerScenarioRenderScopeTest.class));
        doAnswer(invocation -> {
            logged.add(invocation.getArgument(0));
            return null;
        }).when(mockServerLogger).logEvent(any(LogEntry.class));
        doReturn(true).when(mockServerLogger).isEnabledForInstance(any(Level.class));
        scheduler = new Scheduler(configuration, mockServerLogger);
        HttpState httpState = mock(HttpState.class);
        RequestMatchers requestMatchers = mock(RequestMatchers.class);
        // answers only for the matched expectation's own id, so a lookup by the wrong id renders as unknown
        when(requestMatchers.storedExpectation(anyString())).thenAnswer(invocation -> {
            Expectation expectation = matchedExpectation.get();
            return expectation != null && expectation.getId().equals(invocation.getArgument(0)) ? expectation : null;
        });
        when(httpState.getRequestMatchers()).thenReturn(requestMatchers);
        when(httpState.getScheduler()).thenReturn(scheduler);
        when(httpState.getMockServerLogger()).thenReturn(mockServerLogger);
        when(httpState.getUniqueLoopPreventionHeaderName()).thenReturn("x-forwarded-by");
        when(httpState.getUniqueLoopPreventionHeaderValue()).thenReturn("MockServer_render_scope_test");
        when(httpState.getCrudDispatcher()).thenReturn(new CrudDispatcher());
        when(httpState.firstMatchingExpectation(any(HttpRequest.class))).thenAnswer(invocation -> matchedExpectation.get());
        return new HttpActionHandler(configuration, this::forwardClientGroup, httpState, null, null);
    }

    private HttpResponse dispatch(HttpActionHandler actionHandler, Expectation expectation) throws Exception {
        matchedExpectation.set(expectation);
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        CompletableFuture<HttpResponse> written = new CompletableFuture<>();
        doAnswer(invocation -> {
            written.complete(invocation.getArgument(1));
            return null;
        }).when(responseWriter).writeResponse(any(HttpRequest.class), any(HttpResponse.class), anyBoolean());
        actionHandler.processAction(request("/rendered"), responseWriter, null, Collections.emptySet(), false, true);
        return written.get(10, TimeUnit.SECONDS);
    }

    private String awaitUpstreamBody() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (upstreamBodies.isEmpty() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat("the upstream received the rendered request", upstreamBodies.isEmpty(), is(false));
        return upstreamBodies.remove(0);
    }

    // ---- response template ----

    @Test
    public void aResponseTemplateHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        HttpActionHandler actionHandler = handler(mapped());
        List<HttpTemplate> templates = List.of(
            template(HttpTemplate.TemplateType.VELOCITY, "{ \"statusCode\": 200, \"body\": \"" + VELOCITY_SCENARIO + "\" }"),
            template(HttpTemplate.TemplateType.MUSTACHE, "{ \"statusCode\": 200, \"body\": \"" + MUSTACHE_SCENARIO + "\" }"),
            template(HttpTemplate.TemplateType.JAVASCRIPT, "return { statusCode: 200, body: typeof scenario === 'object' ? 'Started' : 'none' };")
        );
        for (HttpTemplate responseTemplate : templates) {
            String engine = responseTemplate.getTemplateType().name();
            assertThat(engine, dispatch(actionHandler, administrators("rt-a").thenRespond(responseTemplate)).getBodyAsString(), is("Started"));
            assertThat(engine, dispatch(actionHandler, namespaced("rt-n").thenRespond(responseTemplate)).getBodyAsString(), not(containsString("Started")));
        }
    }

    // ---- forward template and override-forward response template ----

    @Test
    public void aForwardTemplateHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        int port = startUpstream();
        HttpActionHandler actionHandler = handler(mapped());
        HttpTemplate forward = template(HttpTemplate.TemplateType.VELOCITY,
            "{ \"method\": \"POST\", \"path\": \"/up\", \"headers\": { \"host\": [\"127.0.0.1:" + port + "\"] }, \"body\": \"" + VELOCITY_SCENARIO + "\" }");

        dispatch(actionHandler, administrators("fw-a").thenForward(forward));
        assertThat(awaitUpstreamBody(), is("Started"));
        dispatch(actionHandler, namespaced("fw-n").thenForward(forward));
        assertThat(awaitUpstreamBody(), not(containsString("Started")));
    }

    @Test
    public void anOverrideForwardResponseTemplateHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        int port = startUpstream();
        HttpActionHandler actionHandler = handler(mapped());
        for (HttpTemplate responseTemplate : List.of(
            template(HttpTemplate.TemplateType.VELOCITY, "{ \"statusCode\": 200, \"body\": \"" + VELOCITY_SCENARIO + "\" }"),
            template(HttpTemplate.TemplateType.MUSTACHE, "{ \"statusCode\": 200, \"body\": \"" + MUSTACHE_SCENARIO + "\" }"))) {
            HttpOverrideForwardedRequest override = HttpOverrideForwardedRequest.forwardOverriddenRequest(request().withHeader("Host", "127.0.0.1:" + port))
                .withResponseTemplate(responseTemplate);
            String engine = responseTemplate.getTemplateType().name();
            assertThat(engine, dispatch(actionHandler, administrators("ov-a").thenForward(override)).getBodyAsString(), is("Started"));
            assertThat(engine, dispatch(actionHandler, namespaced("ov-n").thenForward(override)).getBodyAsString(), not(containsString("Started")));
        }
    }

    // ---- webhooks ----

    @Test
    public void aWebhookTemplateHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        int port = startUpstream();
        HttpActionHandler actionHandler = handler(mapped());
        HttpTemplate webhook = template(HttpTemplate.TemplateType.VELOCITY,
            "{ \"method\": \"POST\", \"path\": \"/hook\", \"headers\": { \"host\": [\"127.0.0.1:" + port + "\"] }, \"body\": \"" + VELOCITY_SCENARIO + "\" }");

        dispatch(actionHandler, administrators("af-a").withAfterAction(AfterAction.afterAction().withHttpRequestTemplate(webhook)).thenRespond(response("served")));
        assertThat("after-action", awaitUpstreamBody(), is("Started"));
        dispatch(actionHandler, namespaced("af-n").withAfterAction(AfterAction.afterAction().withHttpRequestTemplate(webhook)).thenRespond(response("served")));
        assertThat("after-action", awaitUpstreamBody(), not(containsString("Started")));

        AfterAction blocking = AfterAction.beforeAction().withHttpRequestTemplate(webhook).withFailurePolicy(FailurePolicy.FAIL_FAST);
        dispatch(actionHandler, administrators("bf-a").withBeforeAction(blocking).thenRespond(response("served")));
        assertThat("before-action", awaitUpstreamBody(), is("Started"));
        dispatch(actionHandler, namespaced("bf-n").withBeforeAction(blocking).thenRespond(response("served")));
        assertThat("before-action", awaitUpstreamBody(), not(containsString("Started")));
    }

    // ---- FILE body ----

    @Test
    public void aTemplatedFileBodyHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        File file = temporaryFolder.newFile("scenario.vm");
        Files.writeString(file.toPath(), VELOCITY_SCENARIO, StandardCharsets.UTF_8);
        HttpActionHandler actionHandler = handler(mapped());
        HttpResponse fileResponse = response().withBody(FileBody.file(file.getAbsolutePath(), HttpTemplate.TemplateType.VELOCITY));

        assertThat(dispatch(actionHandler, administrators("fb-a").thenRespond(fileResponse)).getBodyAsString(), is("Started"));
        assertThat(dispatch(actionHandler, namespaced("fb-n").thenRespond(fileResponse)).getBodyAsString(), not(containsString("Started")));
    }

    // ---- delay ----

    private boolean aDelayRenderedTheScenarioHelper() {
        // a delay template that does not render a number falls back to the static delay, logging what it rendered
        return logged.stream().anyMatch(entry -> String.valueOf(entry.getMessageFormat()).contains("falling back to static delay")
            && entry.getArguments() != null && java.util.Arrays.toString(entry.getArguments()).contains("\"Started\""));
    }

    @Test
    public void aDelayTemplateHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        HttpActionHandler actionHandler = handler(mapped());
        Delay delay = Delay.template(HttpTemplate.TemplateType.VELOCITY, VELOCITY_SCENARIO);

        logged.clear();
        dispatch(actionHandler, administrators("dl-a").thenRespond(response("served").withDelay(delay)));
        assertThat("an action delay", aDelayRenderedTheScenarioHelper(), is(true));
        logged.clear();
        dispatch(actionHandler, namespaced("dl-n").thenRespond(response("served").withDelay(delay)));
        assertThat("an action delay", aDelayRenderedTheScenarioHelper(), is(false));

        // a response template's own delay is resolved on the write path, which looks the expectation up
        HttpTemplate withDelay = template(HttpTemplate.TemplateType.VELOCITY,
            "{ \"statusCode\": 200, \"body\": \"served\", \"delay\": { \"templateType\": \"VELOCITY\", \"template\": \"" + VELOCITY_SCENARIO.replace("$", "\\$") + "\" } }");
        logged.clear();
        dispatch(actionHandler, administrators("dt-a").thenRespond(withDelay));
        assertThat("a rendered response's delay", aDelayRenderedTheScenarioHelper(), is(true));
        logged.clear();
        dispatch(actionHandler, namespaced("dt-n").thenRespond(withDelay));
        assertThat("a rendered response's delay", aDelayRenderedTheScenarioHelper(), is(false));
    }

    // ---- streams ----

    private static String drainOutbound(EmbeddedChannel channel) {
        StringBuilder outbound = new StringBuilder();
        Object message;
        while ((message = channel.readOutbound()) != null) {
            if (message instanceof HttpContent content) {
                outbound.append(content.content().toString(StandardCharsets.UTF_8));
                content.release();
            }
        }
        return outbound.toString();
    }

    private static String sseFor(Configuration configuration, Expectation expectation) {
        HttpSseResponseActionHandler sseHandler = new HttpSseResponseActionHandler(new MockServerLogger(HttpActionHandlerScenarioRenderScopeTest.class), mock(Scheduler.class), configuration);
        ChannelInboundHandlerAdapter dummy = new ChannelInboundHandlerAdapter();
        EmbeddedChannel channel = new EmbeddedChannel(dummy);
        ChannelHandlerContext ctx = channel.pipeline().context(dummy);
        HttpSseResponse sse = HttpSseResponse.sseResponse()
            .withTemplateType(HttpTemplate.TemplateType.VELOCITY)
            .withEvent(SseEvent.sseEvent().withData(VELOCITY_SCENARIO));
        sseHandler.handle(sse, ctx, request("/rendered"), org.mockserver.llm.StreamingFormat.SSE, () -> {
        }, expectation);
        return drainOutbound(channel);
    }

    @Test
    public void anSseEventHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        Configuration configuration = mapped();
        assertThat(sseFor(configuration, administrators("sse-a")), containsString("data: Started"));
        assertThat(sseFor(configuration, namespaced("sse-n")), not(containsString("Started")));
        assertThat("not known", sseFor(configuration, null), not(containsString("Started")));
    }

    @Test
    public void aWebSocketOrGrpcStreamPayloadHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        // the WebSocket and gRPC server-stream handlers render each payload through this renderer
        Configuration configuration = mapped();
        StreamTemplateRenderer renderer = new StreamTemplateRenderer(new MockServerLogger(), configuration);
        for (HttpTemplate.TemplateType type : List.of(HttpTemplate.TemplateType.VELOCITY, HttpTemplate.TemplateType.MUSTACHE)) {
            String payload = type == HttpTemplate.TemplateType.VELOCITY ? VELOCITY_SCENARIO : MUSTACHE_SCENARIO;
            assertThat(type.name(), renderer.render(type, payload, request("/rendered"), administrators("ws-a")), is("Started"));
            assertThat(type.name(), renderer.render(type, payload, request("/rendered"), namespaced("ws-n")), not(containsString("Started")));
            assertThat(type.name(), renderer.render(type, payload, request("/rendered"), null), not(containsString("Started")));
        }
    }

    // dispatched through processAction with a channel, so the WebSocket or gRPC server-stream handler is given the
    // matched expectation; returns every byte written to the connection
    private String streamedThroughTheActionHandler(HttpActionHandler actionHandler, Expectation expectation, HttpRequest request, boolean httpCodec) {
        matchedExpectation.set(expectation);
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        when(responseWriter.respondingDirectly()).thenReturn(() -> {
        });
        ChannelInboundHandlerAdapter handler = new ChannelInboundHandlerAdapter();
        EmbeddedChannel channel = httpCodec ? new EmbeddedChannel(new io.netty.handler.codec.http.HttpServerCodec(), handler) : new EmbeddedChannel(handler);
        try {
            actionHandler.processAction(request, responseWriter, channel.pipeline().context(handler), Collections.emptySet(), false, true);
            StringBuilder written = new StringBuilder();
            Object message;
            while ((message = channel.readOutbound()) != null) {
                if (message instanceof io.netty.buffer.ByteBuf bytes) {
                    written.append(bytes.toString(StandardCharsets.UTF_8));
                } else if (message instanceof HttpContent content) {
                    written.append(content.content().toString(StandardCharsets.UTF_8));
                }
                io.netty.util.ReferenceCountUtil.release(message);
            }
            return written.toString();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static HttpRequest webSocketUpgrade() {
        return request("/rendered")
            .withMethod("GET")
            .withHeader("Host", "localhost")
            .withHeader("Upgrade", "websocket")
            .withHeader("Connection", "Upgrade")
            .withHeader("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
            .withHeader("Sec-WebSocket-Version", "13");
    }

    @Test
    public void aRoutedWebSocketMessageHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        HttpActionHandler actionHandler = handler(mapped());
        org.mockserver.model.HttpWebSocketResponse webSocket = org.mockserver.model.HttpWebSocketResponse.webSocketResponse()
            .withTemplateType(HttpTemplate.TemplateType.VELOCITY)
            .withMessage(org.mockserver.model.WebSocketMessage.webSocketMessage("state=" + VELOCITY_SCENARIO));

        String administrators = streamedThroughTheActionHandler(actionHandler, administrators("wsr-a").thenRespondWithWebSocket(webSocket), webSocketUpgrade(), true);
        String namespaced = streamedThroughTheActionHandler(actionHandler, namespaced("wsr-n").thenRespondWithWebSocket(webSocket), webSocketUpgrade(), true);

        assertThat(administrators, containsString("101 Switching Protocols"));
        assertThat(administrators, containsString("state=Started"));
        assertThat(namespaced, containsString("101 Switching Protocols"));
        assertThat(namespaced, containsString("state="));
        assertThat(namespaced, not(containsString("Started")));
    }

    @Test
    public void aRoutedGrpcServerStreamMessageHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        HttpActionHandler actionHandler = handler(mapped());
        org.mockserver.model.GrpcStreamResponse stream = org.mockserver.model.GrpcStreamResponse.grpcStreamResponse()
            .withMessage(GrpcStreamMessage.grpcStreamMessage("{\"state\": \"" + VELOCITY_SCENARIO + "\"}").withTemplateType(HttpTemplate.TemplateType.VELOCITY))
            .withStatusName("OK");

        String administrators = streamedThroughTheActionHandler(actionHandler, administrators("gsr-a").thenRespondWithGrpcStream(stream), request("/some.Service/Method"), false);
        String namespaced = streamedThroughTheActionHandler(actionHandler, namespaced("gsr-n").thenRespondWithGrpcStream(stream), request("/some.Service/Method"), false);

        assertThat(administrators, containsString("\"state\": \"Started\""));
        assertThat(namespaced, containsString("\"state\""));
        assertThat(namespaced, not(containsString("Started")));
    }

    @Test
    public void aGrpcBidiMessageHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        GrpcStreamMessageTemplateRenderer renderer = new GrpcStreamMessageTemplateRenderer(new MockServerLogger(), mapped());
        GrpcStreamMessage message = GrpcStreamMessage.grpcStreamMessage("{\"state\": \"" + VELOCITY_SCENARIO + "\"}").withTemplateType(HttpTemplate.TemplateType.VELOCITY);

        assertThat(renderer.render(message, "{}", administrators("bidi-a")), is("{\"state\": \"Started\"}"));
        assertThat(renderer.render(message, "{}", namespaced("bidi-n")), not(containsString("Started")));
        assertThat(renderer.render(message, "{}"), not(containsString("Started")));
    }

    // ---- an administrator's dry run ----

    @Test
    public void aTemplateDryRunRendersAsAnAdministratorsTemplate() throws Exception {
        String body = "{ \"templateType\": \"VELOCITY\", \"template\": \"{ \\\"statusCode\\\": 200, \\\"body\\\": \\\"" + VELOCITY_SCENARIO.replace("$", "\\$") + "\\\" }\" }";
        HttpResponse report = new TemplateDryRun(mapped()).test(request("/mockserver/template/test").withMethod("PUT").withBody(body)).get(10, TimeUnit.SECONDS);

        assertThat(report.getBodyAsString(), containsString("Started"));
    }
}
