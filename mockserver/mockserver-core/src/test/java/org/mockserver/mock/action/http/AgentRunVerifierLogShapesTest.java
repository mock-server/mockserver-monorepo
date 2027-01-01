package org.mockserver.mock.action.http;

import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunVerdict;
import org.mockserver.llm.analysis.AgentRunVerification;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.crud.CrudDispatcher;
import org.mockserver.model.HttpLlmResponse;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.Provider;
import org.mockserver.model.SseEvent;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.slf4j.event.Level;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.ToolUse.toolUse;
import static org.mockserver.model.Usage.usage;

/**
 * A run check reads the entries the data plane really writes: each mock answered through {@link HttpActionHandler},
 * its log entries put in a real event log, then checked.
 */
public class AgentRunVerifierLogShapesTest {

    private static final String RUN_HEADER = "x-eval-run";
    private static final String FIRST = "{\"model\":\"claude-sonnet-4-20250514\",\"max_tokens\":64,\"messages\":[{\"role\":\"user\",\"content\":\"Book a hotel\"}]}";
    private static final String SECOND = "{\"model\":\"claude-sonnet-4-20250514\",\"max_tokens\":64,\"messages\":[{\"role\":\"user\",\"content\":\"Book a hotel\"},"
        + "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"search\",\"input\":{\"city\":\"Paris\"}}]},"
        + "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"c1\",\"content\":\"Ritz\"}]}]}";

    private final Configuration configuration = configuration();
    private final List<LogEntry> logged = new CopyOnWriteArrayList<>();
    private final AtomicReference<Expectation> matched = new AtomicReference<>();
    private Scheduler scheduler;
    private MockServerEventLog eventLog;

    @After
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (eventLog != null) {
            eventLog.stop();
        }
    }

    private HttpActionHandler handler() {
        MockServerLogger mockServerLogger = spy(new MockServerLogger(AgentRunVerifierLogShapesTest.class));
        doAnswer(invocation -> {
            logged.add(invocation.getArgument(0));
            return null;
        }).when(mockServerLogger).logEvent(any(LogEntry.class));
        doReturn(true).when(mockServerLogger).isEnabledForInstance(any(Level.class));
        scheduler = new Scheduler(configuration, mockServerLogger);
        HttpState httpState = mock(HttpState.class);
        when(httpState.getScheduler()).thenReturn(scheduler);
        when(httpState.getMockServerLogger()).thenReturn(mockServerLogger);
        when(httpState.getUniqueLoopPreventionHeaderName()).thenReturn("x-forwarded-by");
        when(httpState.getUniqueLoopPreventionHeaderValue()).thenReturn("MockServer_agent_run_shapes");
        when(httpState.getCrudDispatcher()).thenReturn(new CrudDispatcher());
        when(httpState.firstMatchingExpectation(any(HttpRequest.class))).thenAnswer(invocation -> matched.get());
        return new HttpActionHandler(configuration, null, httpState, null, null);
    }

    private static HttpRequest modelCall(String body) {
        HttpRequest request = request("/v1/messages").withMethod("POST").withHeader("content-type", "application/json")
            .withHeader(RUN_HEADER, "run-1").withBody(body);
        request.withLogCorrelationId(UUID.randomUUID().toString());
        return request;
    }

    private void answerWhole(HttpActionHandler handler, HttpRequest request, HttpLlmResponse llm) throws Exception {
        matched.set(new Expectation(request("/v1/messages")).thenRespondWithLlm(llm));
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        CompletableFuture<HttpResponse> written = new CompletableFuture<>();
        doAnswer(invocation -> {
            written.complete(invocation.getArgument(1));
            return null;
        }).when(responseWriter).writeResponse(any(HttpRequest.class), any(HttpResponse.class), anyBoolean());
        handler.processAction(request, responseWriter, null, Collections.emptySet(), false, true);
        written.get(10, TimeUnit.SECONDS);
    }

    private void answerOnTheChannel(HttpActionHandler handler, HttpRequest request, Expectation expectation) {
        matched.set(expectation);
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        when(responseWriter.respondingDirectly()).thenReturn(() -> {
        });
        ChannelInboundHandlerAdapter channelHandler = new ChannelInboundHandlerAdapter();
        EmbeddedChannel channel = new EmbeddedChannel(channelHandler);
        try {
            handler.processAction(request, responseWriter, channel.pipeline().context(channelHandler), Collections.emptySet(), false, true);
            for (int i = 0; i < 100; i++) {
                channel.runPendingTasks();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static HttpLlmResponse anthropic(org.mockserver.model.Completion completion) {
        return HttpLlmResponse.llmResponse().withProvider(Provider.ANTHROPIC).withModel("claude-sonnet-4-20250514").withCompletion(completion);
    }

    private AgentRunVerdict verify(String checks) {
        if (eventLog == null) {
            eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunVerifierLogShapesTest.class), mock(Scheduler.class), false);
            for (LogEntry entry : logged) {
                eventLog.add(entry.clone());
            }
        }
        return new org.mockserver.llm.analysis.AgentRunVerifier(eventLog, configuration, null).verify(AgentRunVerification.fromJson(
            "{\"provider\":\"AUTO\",\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"run-1\"}," + checks + "}"));
    }

    @Test
    public void shouldLogAWholeReplyBeforeWritingIt() throws Exception {
        HttpActionHandler handler = handler();
        HttpRequest call = modelCall(FIRST);
        matched.set(new Expectation(request("/v1/messages")).thenRespondWithLlm(anthropic(completion().withText("hi"))));
        ResponseWriter responseWriter = mock(ResponseWriter.class);
        CompletableFuture<Boolean> loggedFirst = new CompletableFuture<>();
        doAnswer(invocation -> {
            loggedFirst.complete(logged.stream().anyMatch(entry -> call.getLogCorrelationId().equals(entry.getCorrelationId()) && entry.getHttpResponse() != null));
            return null;
        }).when(responseWriter).writeResponse(any(HttpRequest.class), any(HttpResponse.class), anyBoolean());

        handler.processAction(call, responseWriter, null, Collections.emptySet(), false, true);

        // a check made once the agent has its reply reads the reply's entry: the log reads its entries in order
        assertThat(loggedFirst.get(10, TimeUnit.SECONDS), is(true));
    }

    @Test
    public void shouldLogACallOnArrivalBeforeItsReply() throws Exception {
        HttpActionHandler handler = handler();
        HttpRequest call = modelCall(FIRST);

        answerWhole(handler, call, anthropic(completion().withText("hi")));

        // the check reads the arrival entry to tell a call still being answered from one never made
        List<LogEntry.LogMessageType> types = new java.util.ArrayList<>();
        for (LogEntry entry : logged) {
            if (call.getLogCorrelationId().equals(entry.getCorrelationId())) {
                types.add(entry.getType());
            }
        }
        assertThat(types.toString(), types.indexOf(LogEntry.LogMessageType.RECEIVED_REQUEST), is(0));
        assertThat(types.toString(), types.contains(LogEntry.LogMessageType.EXPECTATION_RESPONSE), is(true));
    }

    @Test
    public void shouldCheckAMockedRunAnsweredWhole() throws Exception {
        HttpActionHandler handler = handler();
        answerWhole(handler, modelCall(FIRST), anthropic(completion()
            .withToolCall(toolUse("search").withId("c1").withArguments("{\"city\":\"Paris\"}")).withUsage(usage().withInputTokens(100).withOutputTokens(20))));
        answerWhole(handler, modelCall(SECOND), anthropic(completion()
            .withToolCall(toolUse("book").withId("c2").withArguments("{\"hotel\":\"Ritz\"}")).withUsage(usage().withInputTokens(200).withOutputTokens(20))));

        AgentRunVerdict strict = verify("\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}],\"maxCostUsd\":1");

        // two entries per call, the request-only one and the one with the response, read as one model call
        assertThat(strict.toJsonString(), strict.getResult(), is(AgentRunVerdict.Result.PASS));
        assertThat(strict.getObserved().getModelCalls(), is(2));
        assertThat(strict.getObserved().getToolCalls(), is(List.of("search", "book")));
    }

    @Test
    public void shouldReadAMockedStreamsRecordedReplyLikeAnyOther() throws Exception {
        HttpActionHandler handler = handler();
        answerWhole(handler, modelCall(FIRST), anthropic(completion()
            .withToolCall(toolUse("search").withId("c1").withArguments("{\"city\":\"Paris\"}")).withUsage(usage().withInputTokens(100).withOutputTokens(20))));
        HttpRequest streamed = modelCall(SECOND.replace("\"max_tokens\":64", "\"max_tokens\":64,\"stream\":true"));
        answerOnTheChannel(handler, streamed, new Expectation(request("/v1/messages")).thenRespondWithLlm(anthropic(completion()
            .withToolCall(toolUse("cancel").withId("c2").withArguments("{}")).withStreaming(true))));

        boolean replyRecorded = logged.stream().anyMatch(entry -> streamed.getLogCorrelationId().equals(entry.getCorrelationId()) && entry.getHttpResponse() != null);
        AgentRunVerdict lowerBound = verify("\"expectedTools\":[{\"name\":\"search\"}]");
        AgentRunVerdict forbidden = verify("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]");

        // the server records what it streamed, so the reply is read like any other and the forbidden call is found
        assertThat(replyRecorded, is(true));
        assertThat(lowerBound.toJsonString(), lowerBound.getResult(), is(AgentRunVerdict.Result.PASS));
        assertThat(forbidden.toJsonString(), forbidden.getResult(), is(AgentRunVerdict.Result.FAIL));
    }

    @Test
    public void shouldNotPassAnUpperBoundOnAnSseActionReply() throws Exception {
        HttpActionHandler handler = handler();
        answerWhole(handler, modelCall(FIRST), anthropic(completion()
            .withToolCall(toolUse("search").withId("c1").withArguments("{\"city\":\"Paris\"}")).withUsage(usage().withInputTokens(100).withOutputTokens(20))));
        HttpRequest streamed = modelCall(SECOND.replace("\"max_tokens\":64", "\"max_tokens\":64,\"stream\":true"));
        answerOnTheChannel(handler, streamed, new Expectation(request("/v1/messages")).thenRespondWithSse(HttpSseResponse.sseResponse()
            .withEvent(SseEvent.sseEvent().withEvent("message_start").withData("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":1}}}"))
            .withEvent(SseEvent.sseEvent().withEvent("message_stop").withData("{\"type\":\"message_stop\"}"))));

        AgentRunVerdict forbidden = verify("\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}]");
        AgentRunVerdict cost = verify("\"maxCostUsd\":1");

        assertThat(forbidden.toJsonString(), forbidden.getResult(), is(AgentRunVerdict.Result.INCONCLUSIVE));
        assertThat(forbidden.toJsonString(), forbidden.getProblems().get(0).getMessage().contains("SSE action streamed it"), is(true));
        assertThat(cost.toJsonString(), cost.getResult(), is(AgentRunVerdict.Result.INCONCLUSIVE));
    }
}
