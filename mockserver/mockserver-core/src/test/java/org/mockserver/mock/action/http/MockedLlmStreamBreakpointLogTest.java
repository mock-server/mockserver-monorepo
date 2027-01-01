package org.mockserver.mock.action.http;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.StreamingFormat;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.breakpoint.BreakpointCallbackDispatcher;
import org.mockserver.mock.breakpoint.BreakpointMatcherRegistry;
import org.mockserver.mock.breakpoint.BreakpointPhase;
import org.mockserver.mock.breakpoint.StreamFrameBreakpointRegistry;
import org.mockserver.mock.breakpoint.StreamFrameCallbackDispatcher;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.model.SseEvent;
import org.mockserver.serialization.WebSocketMessageSerializer;
import org.mockserver.serialization.model.PausedStreamFrameDTO;
import org.mockserver.serialization.model.StreamFrameDecisionDTO;
import org.mockserver.uuid.UUIDService;
import org.slf4j.event.Level;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.model.HttpLlmResponse.llmResponse;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A mocked LLM stream a {@code RESPONSE_STREAM} breakpoint changed or closed is logged with only its head, marked with
 * why, and one it let through unchanged is logged as the whole reply. Mutates the breakpoint singletons, so it runs in
 * the sequential surefire phase.
 */
public class MockedLlmStreamBreakpointLogTest {

    private static final String CLIENT_ID = "streamed-llm-log-breakpoint-client";
    // no other test streams to this path, so the global breakpoint registered here holds no other test's stream
    private static final String BREAKPOINT_PATH = "/mocked-llm-stream-breakpoint-log/v1/messages";

    private final Configuration configuration = Configuration.configuration().logLevel(Level.INFO).breakpointTimeoutMillis(30_000L).breakpointMaxHeld(50);
    private final List<LogEntry> logged = new CopyOnWriteArrayList<>();
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, MockedLlmStreamBreakpointLogTest.class) {
        @Override
        public void logEvent(LogEntry logEntry) {
            logged.add(logEntry);
        }
    };
    private final WebSocketMessageSerializer serializer = new WebSocketMessageSerializer(mockServerLogger);
    private WebSocketClientRegistry webSocketClientRegistry;
    private EmbeddedChannel breakpointClient;
    private HttpSseResponseActionHandler handler;
    private final ChannelInboundHandlerAdapter last = new ChannelInboundHandlerAdapter();
    private final EmbeddedChannel channel = new EmbeddedChannel(last);
    private final ChannelHandlerContext ctx = channel.pipeline().context(last);

    @Before
    public void setUp() {
        resetBreakpointSingletons();
        webSocketClientRegistry = new WebSocketClientRegistry(configuration, mockServerLogger);
        breakpointClient = new EmbeddedChannel();
        ChannelHandlerContext clientContext = mock(ChannelHandlerContext.class);
        when(clientContext.channel()).thenReturn(breakpointClient);
        webSocketClientRegistry.registerClient(CLIENT_ID, clientContext, true);
        ReferenceCountUtil.release(breakpointClient.readOutbound());
        BreakpointMatcherRegistry.getInstance().register(request().withPath(BREAKPOINT_PATH), EnumSet.of(BreakpointPhase.RESPONSE_STREAM), CLIENT_ID, configuration, mockServerLogger);
        handler = new HttpSseResponseActionHandler(mockServerLogger, null, configuration, webSocketClientRegistry);
    }

    @After
    public void tearDown() {
        resetBreakpointSingletons();
        breakpointClient.finishAndReleaseAll();
        channel.finishAndReleaseAll();
    }

    private static void resetBreakpointSingletons() {
        BreakpointMatcherRegistry.getInstance().clear();
        StreamFrameBreakpointRegistry.getInstance().reset();
        BreakpointCallbackDispatcher.getInstance().reset();
        StreamFrameCallbackDispatcher.getInstance().reset();
    }

    @Test
    public void shouldLogTheWholeReplyOfAStreamEveryEventOfWhichWasLetThrough() throws Exception {
        MockedStreamRecording recording = stream("CONTINUE", "CONTINUE", "CONTINUE");

        HttpResponse response = onlyResponse();
        assertThat(response.getFirstHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is("true"));
        assertThat(response.getBodyAsString(), is("{\"whole\":true}"));
        assertThat(recording, is(notNullValue()));
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamABreakpointModified() throws Exception {
        stream("MODIFY", "CONTINUE", "CONTINUE");

        assertHeadOnly(onlyResponse(), MockedStreamRecording.BREAKPOINT_MODIFIED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamABreakpointDroppedAnEventFrom() throws Exception {
        stream("CONTINUE", "DROP", "CONTINUE");

        assertHeadOnly(onlyResponse(), MockedStreamRecording.BREAKPOINT_DROPPED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamABreakpointInjectedAnEventInto() throws Exception {
        stream("INJECT", "CONTINUE", "CONTINUE");

        assertHeadOnly(onlyResponse(), MockedStreamRecording.BREAKPOINT_INJECTED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamABreakpointClosed() throws Exception {
        stream("CLOSE");

        assertHeadOnly(onlyResponse(), MockedStreamRecording.BREAKPOINT_CLOSED);
    }

    /** Streams three events, answering each held event with the next decision in turn. */
    private MockedStreamRecording stream(String... decisions) throws Exception {
        HttpRequest request = request().withMethod("POST").withPath(BREAKPOINT_PATH).withKeepAlive(true);
        request.withLogCorrelationId(UUIDService.getNonSecureUUID());
        HttpSseResponse sseResponse = HttpSseResponse.sseResponse()
            .withStatusCode(200)
            .withHeader("content-type", "text/event-stream")
            .withEvent(SseEvent.sseEvent().withData("one"))
            .withEvent(SseEvent.sseEvent().withData("two"))
            .withEvent(SseEvent.sseEvent().withData("three"));
        MockedStreamRecording recording = new MockedStreamRecording(mockServerLogger, new OpenMockedStreams(), request, llmResponse().withProvider(Provider.ANTHROPIC));
        recording.streaming(sseResponse, response().withStatusCode(200).withHeader("content-type", "application/json").withBody("{\"whole\":true}"), null);

        handler.handle(sseResponse, ctx, request, StreamingFormat.SSE, () -> {
        }, null, recording);
        for (String decision : decisions) {
            decide(decision);
        }
        return recording;
    }

    private void decide(String action) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        TextWebSocketFrame held;
        while ((held = breakpointClient.readOutbound()) == null && System.currentTimeMillis() < deadline) {
            channel.runPendingTasks();
            Thread.sleep(5);
        }
        assertThat("an event was held for a decision", held, is(notNullValue()));
        PausedStreamFrameDTO frame = (PausedStreamFrameDTO) serializer.deserialize(held.text());
        held.release();
        StreamFrameDecisionDTO decision = new StreamFrameDecisionDTO().setCorrelationId(frame.getCorrelationId()).setAction(action);
        if (action.equals("MODIFY") || action.equals("INJECT")) {
            decision.setBody(Base64.getEncoder().encodeToString("data: changed\n\n".getBytes(StandardCharsets.UTF_8)));
        }
        webSocketClientRegistry.receivedTextWebSocketFrame(new TextWebSocketFrame(serializer.serialize(decision)));
        channel.runPendingTasks();
    }

    private HttpResponse onlyResponse() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (responseEntries().isEmpty() && System.currentTimeMillis() < deadline) {
            channel.runPendingTasks();
            Thread.sleep(5);
        }
        List<LogEntry> entries = responseEntries();
        assertThat(entries, hasSize(1));
        return entries.get(0).getHttpResponse();
    }

    private List<LogEntry> responseEntries() {
        return logged.stream().filter(entry -> entry.getType() == LogEntry.LogMessageType.EXPECTATION_RESPONSE && entry.getHttpResponse() != null).collect(java.util.stream.Collectors.toList());
    }

    private static void assertHeadOnly(HttpResponse response, String reason) {
        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getFirstHeader("content-type"), is("text/event-stream"));
        assertThat(response.getFirstHeader(RecordingHeaders.STREAM_TRUNCATED), is("true"));
        assertThat(response.getFirstHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON), is(reason));
        assertThat(response.containsHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is(false));
        assertThat(response.getBodyAsString() == null || response.getBodyAsString().isEmpty(), is(true));
    }
}
