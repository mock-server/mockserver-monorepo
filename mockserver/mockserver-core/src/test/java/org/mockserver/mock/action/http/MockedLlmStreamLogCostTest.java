package org.mockserver.mock.action.http;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.SseEvent;
import org.mockserver.model.Usage;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.HttpLlmResponse.llmResponse;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;
import static org.mockserver.testing.AllocationMeasurement.assumeHttpRequestIsNotInstrumented;

/**
 * Pins the bytes {@code processAction} allocates on the thread that serves a mocked SSE stream, a mocked LLM reply
 * that is not streamed and a mocked LLM stream. Logging a mocked LLM stream's reply when it ends must leave the first
 * two exactly as they were, and costs the third one whole-form encode and one log entry. The pins are equalities
 * measured with C1 only, since C2 escape analysis could hide an added allocation; a deliberate change must update
 * them with its reason.
 */
public class MockedLlmStreamLogCostTest {

    // the same as before mocked LLM streams were logged
    static final long SSE_STREAM_BYTES = 5_968;
    static final long WHOLE_LLM_REPLY_BYTES = 7_664;
    // was 33,992 before: the whole-form encode, its tool call ids, the response entry, and the open-stream registry
    static final long STREAMED_LLM_REPLY_BYTES = 38_856;

    private static final int OPERATIONS = 5_000;
    private static final int ATTEMPTS = 3;
    private static final Set<String> LOCAL_ADDRESSES = Set.of("localhost", "127.0.0.1");
    private static final String ANTHROPIC_REQUEST = "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";
    private static volatile Object sink;

    // a ring that holds a whole attempt's entries, with no byte bound, drained before each attempt: an entry the
    // event log drops skips allocations it would otherwise make, so a drop would make the bytes vary
    private final Configuration configuration = configuration().logLevel(Level.WARN).ringBufferSize(1 << 16).maxEventLogSizeInBytes(0L);
    private final MockServerLogger mockServerLogger = new MockServerLogger(configuration, MockedLlmStreamLogCostTest.class);
    private final List<HttpState> states = new ArrayList<>();
    private final ChannelInboundHandlerAdapter last = new ChannelInboundHandlerAdapter();
    private final EmbeddedChannel channel = new EmbeddedChannel(last);
    private final ChannelHandlerContext ctx = channel.pipeline().context(last);

    @After
    public void stop() {
        states.forEach(HttpState::stop);
        channel.finishAndReleaseAll();
    }

    @Test
    public void shouldPinTheCostOfAMockedSseStream() {
        assumeC1Only("the cost of a mocked stream");
        HttpState httpState = httpState();
        httpState.add(new Expectation(request("/events")).thenRespondWithSse(HttpSseResponse.sseResponse()
            .withEvent(SseEvent.sseEvent().withData("one"))
            .withEvent(SseEvent.sseEvent().withData("two"))
            .withEvent(SseEvent.sseEvent().withData("three"))));
        assertBytesPerRequest(httpState, request("/events").withMethod("GET").withKeepAlive(true), ctx, SSE_STREAM_BYTES);
    }

    @Test
    public void shouldPinTheCostOfAMockedLlmReplyThatIsNotStreamed() {
        assumeC1Only("the cost of a mocked LLM reply");
        HttpState httpState = httpState();
        httpState.add(new Expectation(request("/v1/messages")).thenRespondWithLlm(llmResponse().withProvider(Provider.ANTHROPIC).withModel("m")
            .withCompletion(completion().withText("Paris is sunny").withUsage(Usage.usage().withInputTokens(5).withOutputTokens(7)))));
        assertBytesPerRequest(httpState, request("/v1/messages").withMethod("POST").withBody(ANTHROPIC_REQUEST).withKeepAlive(true), null, WHOLE_LLM_REPLY_BYTES);
    }

    @Test
    public void shouldPinTheCostOfAMockedLlmStream() {
        assumeC1Only("the cost of a mocked LLM stream");
        HttpState httpState = httpState();
        httpState.add(new Expectation(request("/v1/messages")).thenRespondWithLlm(llmResponse().withProvider(Provider.ANTHROPIC).withModel("m")
            .withCompletion(completion().withText("Paris is sunny").withUsage(Usage.usage().withInputTokens(5).withOutputTokens(7)).withStreaming(true))));
        assertBytesPerRequest(httpState, request("/v1/messages").withMethod("POST").withBody(ANTHROPIC_REQUEST).withKeepAlive(true), ctx, STREAMED_LLM_REPLY_BYTES);
    }

    private void assertBytesPerRequest(HttpState httpState, HttpRequest request, ChannelHandlerContext ctx, long pinned) {
        HttpActionHandler actionHandler = new HttpActionHandler(configuration, null, httpState, null, null);
        processActions(actionHandler, request, ctx);
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            awaitEventLogDrained(httpState);
            long dropped = httpState.getMockServerLog().getDroppedLogEventCount();
            long before = allocatedBytes();
            processActions(actionHandler, request, ctx);
            least = Math.min(least, (allocatedBytes() - before) / OPERATIONS);
            assertThat("log entries dropped while measuring", httpState.getMockServerLog().getDroppedLogEventCount() - dropped, is(0L));
        }
        assumeHttpRequestIsNotInstrumented();
        assertThat("bytes allocated per " + request.getMethod("") + " " + request.getPath(), least, is(pinned));
    }

    private void processActions(HttpActionHandler actionHandler, HttpRequest request, ChannelHandlerContext ctx) {
        for (int i = 0; i < OPERATIONS; i++) {
            Writer writer = new Writer(configuration, mockServerLogger);
            actionHandler.processAction(request, writer, ctx, LOCAL_ADDRESSES, false, true);
            // a stream written from its writes' listeners goes on in the channel's tasks past 8 nested notifications
            channel.runPendingTasks();
            channel.releaseOutbound();
            sink = writer;
        }
    }

    private static void awaitEventLogDrained(HttpState httpState) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (httpState.getMockServerLog().getRingBufferOccupancy() > 0) {
            assertThat("the event log drained", System.currentTimeMillis() < deadline, is(true));
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private HttpState httpState() {
        HttpState httpState = new HttpState(configuration, mockServerLogger, new Scheduler(configuration, mockServerLogger, true));
        states.add(httpState);
        return httpState;
    }

    private static final class Writer extends ResponseWriter {
        Writer(Configuration configuration, MockServerLogger mockServerLogger) {
            super(configuration, mockServerLogger);
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            sink = response;
        }
    }
}
