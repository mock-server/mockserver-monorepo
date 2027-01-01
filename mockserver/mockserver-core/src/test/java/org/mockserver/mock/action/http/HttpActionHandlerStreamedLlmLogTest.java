package org.mockserver.mock.action.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpContent;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.Completion;
import org.mockserver.model.Delay;
import org.mockserver.model.ExpectationId;
import org.mockserver.model.Header;
import org.mockserver.model.HttpLlmResponse;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.LlmChaosProfile;
import org.mockserver.model.Provider;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.model.Usage;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.uuid.UUIDService;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationTimes;
import org.slf4j.event.Level;

import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Completion.completion;
import static org.mockserver.model.HttpLlmResponse.llmResponse;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.StreamingPhysics.streamingPhysics;
import static org.mockserver.model.ToolUse.toolUse;

/**
 * A mocked LLM reply that is streamed is logged, once, when its stream ends, with the same response entry a call
 * that is not streamed gets: the reply in its codec's whole form. A stream that chaos or the client cut, or that
 * never started, is logged with only what was sent and marked as not the whole reply. Each test sends requests
 * through {@link HttpActionHandler#processAction} on an {@link EmbeddedChannel} and reads the event log back.
 */
public class HttpActionHandlerStreamedLlmLogTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> LOCAL_ADDRESSES = Set.of("localhost", "127.0.0.1");
    // values a codec generates afresh for every call, so two calls never share them
    private static final Set<String> GENERATED_FIELDS = Set.of("id", "call_id", "toolUseId", "created", "created_at", "system_fingerprint");
    private static final Pattern GENERATED_TOOL_CALL_ID = Pattern.compile("^(toolu_|call_|tooluse_).+");
    private static final Pattern BEDROCK_CHUNK_BYTES = Pattern.compile("\"bytes\":\"([A-Za-z0-9+/=]+)\"");

    private final List<HttpState> states = new ArrayList<>();
    private final List<Scheduler> schedulers = new ArrayList<>();

    @After
    public void stop() {
        states.forEach(HttpState::stop);
        schedulers.forEach(Scheduler::shutdown);
    }

    // ---- every streaming provider: the streamed reply is logged as the reply that is not streamed ----

    @Test
    public void shouldLogAnAnthropicStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.ANTHROPIC, "/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}");
    }

    @Test
    public void shouldLogAnOpenAiChatStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.OPENAI, "/v1/chat/completions", openAiChatBody());
    }

    @Test
    public void shouldLogAnOpenAiResponsesStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.OPENAI_RESPONSES, "/v1/responses", "{\"model\":\"m\",\"stream\":true,\"store\":false,\"input\":\"Hi\"}");
    }

    @Test
    public void shouldLogAGeminiServerSentEventStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.GEMINI, "/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", geminiBody());
    }

    @Test
    public void shouldLogAGeminiJsonArrayStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.GEMINI, "/v1beta/models/gemini-2.5-flash:streamGenerateContent", geminiBody());
    }

    @Test
    public void shouldLogABedrockInvokeModelStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.BEDROCK, "/model/anthropic.claude-3-5-sonnet-20241022-v2:0/invoke-with-response-stream",
            "{\"anthropic_version\":\"bedrock-2023-05-31\",\"max_tokens\":64,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}");
    }

    @Test
    public void shouldLogABedrockConverseStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.BEDROCK, "/model/anthropic.claude-3-5-sonnet-20241022-v2:0/converse-stream",
            "{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"Hi\"}]}]}");
    }

    @Test
    public void shouldLogAnAzureOpenAiStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.AZURE_OPENAI, "/openai/deployments/d/chat/completions?api-version=2024-10-21", openAiChatBody());
    }

    @Test
    public void shouldLogAnOllamaChatStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.OLLAMA, "/api/chat", "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}");
    }

    @Test
    public void shouldLogAnOllamaGenerateStreamAsTheWholeReply() {
        assertStreamedEntryEqualsWholeEntry(Provider.OLLAMA, "/api/generate", "{\"model\":\"m\",\"prompt\":\"Hi\"}");
    }

    @Test
    public void shouldLogEveryOpenAiCompatibleStreamAsTheWholeReply() {
        for (Provider provider : List.of(Provider.MISTRAL, Provider.XAI, Provider.DEEPSEEK, Provider.GROQ, Provider.OPENROUTER, Provider.ORCAROUTER)) {
            assertStreamedEntryEqualsWholeEntry(provider, "/v1/chat/completions", openAiChatBody());
        }
    }

    @Test
    public void shouldLogEachTurnOfAScriptedConversationThatStreams() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        String scenario = "conversation-" + UUIDService.getNonSecureUUID();
        fixture.httpState.add(new Expectation(request().withMethod("POST").withPath("/v1/messages"))
            .withScenarioName(scenario).withScenarioState("Started").withNewScenarioState("turn_1")
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, completion().withText("first turn").withStreaming(true))));
        fixture.httpState.add(new Expectation(request().withMethod("POST").withPath("/v1/messages"))
            .withScenarioName(scenario).withScenarioState("turn_1").withNewScenarioState("__done")
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, completion().withText("second turn").withStreaming(true))));
        String body = "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";

        HttpResponse first = fixture.onlyResponseOf(fixture.stream(post("/v1/messages", body)).correlationId);
        HttpResponse second = fixture.onlyResponseOf(fixture.stream(post("/v1/messages", body)).correlationId);

        assertThat(first.getFirstHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is("true"));
        assertThat(json(first).at("/content/0/text").asText(), is("first turn"));
        assertThat(json(second).at("/content/0/text").asText(), is("second turn"));
    }

    @Test
    public void shouldLogAStreamedContentFilterBlockAsTheBlockACallThatIsNotStreamedGets() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        LlmChaosProfile block = LlmChaosProfile.llmChaosProfile().withContentFilterBlockProbability(1.0);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages").withHeader("x-mode", "stream"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true)).withChaos(block)));
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages").withHeader("x-mode", "whole"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall()).withChaos(block)));
        String body = "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";

        Sent streamed = fixture.stream(post("/v1/messages", body).withHeader("x-mode", "stream"));
        HttpResponse whole = fixture.onlyResponseOf(fixture.whole(post("/v1/messages", body).withHeader("x-mode", "whole")));

        assertThat("the block was streamed", streamed.wire, containsString("message_start"));
        assertSameReply(fixture.onlyResponseOf(streamed.correlationId), whole);
    }

    // ---- a stream that was not sent whole is logged as what was sent ----

    @Test
    public void shouldLogOnlyTheHeadOfAStreamChaosCut() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/chat/completions"))
            .thenRespondWithLlm(llm(Provider.OPENAI, replyWithToolCall().withStreaming(true))
                .withChaos(LlmChaosProfile.llmChaosProfile().withTruncateMode(LlmChaosProfile.TruncateMode.MID_STREAM).withTruncateAtFraction(0.5))));

        HttpResponse logged = fixture.onlyResponseOf(fixture.stream(post("/v1/chat/completions", openAiChatBody())).correlationId);

        assertHeadOnly(logged, "text/event-stream", MockedStreamRecording.CHAOS_TRUNCATED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamChaosMadeMalformed() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/chat/completions"))
            .thenRespondWithLlm(llm(Provider.OPENAI, replyWithToolCall().withStreaming(true))
                .withChaos(LlmChaosProfile.llmChaosProfile().withMalformedSse(true))));

        HttpResponse logged = fixture.onlyResponseOf(fixture.stream(post("/v1/chat/completions", openAiChatBody())).correlationId);

        assertHeadOnly(logged, "text/event-stream", MockedStreamRecording.CHAOS_MALFORMED_EVENT);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamTheClientLeftPartWayThrough() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true))));
        LeavesAfter leavesAfterTwoChunks = new LeavesAfter(2);

        Sent sent = fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"), leavesAfterTwoChunks);

        assertThat("the client left part way through", leavesAfterTwoChunks.left, is(true));
        assertHeadOnly(fixture.onlyResponseOf(sent.correlationId), "text/event-stream", MockedStreamRecording.CLIENT_CLOSED);
    }

    @Test
    public void shouldLogADelayedStreamAsTheWholeReplyWhenItEnds() throws Exception {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), false);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true)
                .withStreamingPhysics(streamingPhysics().withTimeToFirstToken(Delay.milliseconds(100)).withTokensPerSecond(1000)))));

        Sent sent = fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"));

        HttpResponse logged = fixture.awaitOnlyResponseOf(sent.correlationId);
        assertThat(logged.getFirstHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is("true"));
        assertThat(json(logged).at("/content/0/text").asText(), is("Paris is sunny"));
    }

    @Test
    public void shouldLogADelayedStreamTheClientLeftDuringADelayOnceWithOnlyItsHead() throws Exception {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), false);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true)
                .withStreamingPhysics(streamingPhysics().withTimeToFirstToken(Delay.milliseconds(300))))));

        Sent sent = fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"));
        sent.channel.close();

        assertHeadOnly(fixture.awaitOnlyResponseOf(sent.correlationId), "text/event-stream", MockedStreamRecording.CLIENT_CLOSED);
        TimeUnit.MILLISECONDS.sleep(600);
        assertThat("the delayed event finds the client gone and logs nothing more", fixture.responseEntries(sent.correlationId), hasSize(1));
    }

    @Test
    public void shouldLogNothingAndExplainAsMatchedWhileAStreamIsInFlight() throws Exception {
        Fixture fixture = new Fixture(configuration().logLevel(Level.WARN), true);
        Expectation expectation = new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true)));
        fixture.httpState.add(expectation);

        Sent sent = fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"), new Stalls());

        assertThat("nothing is logged until the stream ends", fixture.responseEntries(sent.correlationId), is(empty()));
        JsonNode explained = MAPPER.readTree(fixture.httpState.explain(request("/mockserver/explain").withMethod("PUT")
            .withQueryStringParameter("correlationId", sent.correlationId)).getBodyAsString());
        assertThat(explained.toString(), explained.at("/atArrival/outcome").asText(), is("MATCHED"));
        assertThat(explained.at("/atArrival/expectationId").asText(), is(expectation.getId()));
        sent.channel.close();
        assertHeadOnly(fixture.onlyResponseOf(sent.correlationId), "text/event-stream", MockedStreamRecording.CLIENT_CLOSED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAStreamWhoseEndOfBodyWasNotWritten() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/chat/completions"))
            .thenRespondWithLlm(llm(Provider.OPENAI, replyWithToolCall().withStreaming(true))));
        FailsWrite failsEndOfBody = new FailsWrite(msg -> msg instanceof io.netty.handler.codec.http.LastHttpContent);

        Sent sent = fixture.stream(post("/v1/chat/completions", openAiChatBody()), failsEndOfBody);

        assertThat("every event was written", sent.wire, containsString("[DONE]"));
        assertThat("the end of the body was not", failsEndOfBody.failed, is(true));
        assertHeadOnly(fixture.onlyResponseOf(sent.correlationId), "text/event-stream", MockedStreamRecording.CLIENT_CLOSED);
    }

    @Test
    public void shouldLogOnlyTheHeadOfAJsonArrayStreamWhoseClosingBracketWasNotWritten() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1beta/models/gemini-2.5-flash:streamGenerateContent"))
            .thenRespondWithLlm(llm(Provider.GEMINI, replyWithToolCall().withStreaming(true))));
        FailsWrite failsClosingBracket = new FailsWrite(msg -> msg instanceof HttpContent && !(msg instanceof io.netty.handler.codec.http.LastHttpContent)
            && "]".equals(((HttpContent) msg).content().toString(StandardCharsets.UTF_8)));

        Sent sent = fixture.stream(post("/v1beta/models/gemini-2.5-flash:streamGenerateContent", geminiBody()), failsClosingBracket);

        assertThat("the closing bracket was not written", failsClosingBracket.failed, is(true));
        assertHeadOnly(fixture.onlyResponseOf(sent.correlationId), "application/json", MockedStreamRecording.CLIENT_CLOSED);
    }

    @Test
    public void shouldLogAStreamStillOpenAtStopBeforeTheEventLogStops() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.WARN), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true))));
        // the consumer is handed the event log's ring entry, which is cleared after it returns
        List<String> reachedTheLog = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<HttpResponse> responses = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicReference<String> streamCorrelationId = new AtomicReference<>();
        fixture.httpState.getMockServerLog().setRecordedRequestConsumer(entry -> {
            reachedTheLog.add(entry.getType() + " " + entry.getCorrelationId() + " " + entry.getMessageFormat());
            if (entry.getCorrelationId() != null && entry.getCorrelationId().equals(streamCorrelationId.get()) && entry.getHttpResponse() != null) {
                responses.add(entry.getHttpResponse());
            }
        });

        HttpRequest request = post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}");
        streamCorrelationId.set(request.getLogCorrelationId());
        Sent sent = fixture.stream(request, new Stalls());
        assertThat("the stream is open", fixture.httpState.getOpenMockedStreams().expectationIdOf(sent.correlationId), is(notNullValue()));
        fixture.httpState.stop();

        assertThat("reached the log: " + reachedTheLog, responses, hasSize(1));
        assertHeadOnly(responses.get(0), "text/event-stream", MockedStreamRecording.MOCKSERVER_STOPPED);
        assertThat("nothing is left open", fixture.httpState.getOpenMockedStreams().expectationIdOf(sent.correlationId), is(nullValue()));
    }

    @Test
    public void shouldLogAStreamAStopClosesAsEndedByTheStop() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.WARN), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true))));

        Sent sent = fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"), new Stalls());
        // as the stop of HTTP/3 does, before it closes its streams
        fixture.httpState.completeOpenRecordedStreams(0);
        sent.channel.close();

        assertHeadOnly(fixture.onlyResponseOf(sent.correlationId), "text/event-stream", MockedStreamRecording.MOCKSERVER_STOPPED);
    }

    @Test
    public void shouldLogAStreamThatFailedBeforeItsHeadWithNoResponse() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        // COHERE has a codec that cannot stream, so the stream fails before anything is sent
        fixture.httpState.add(new Expectation(request().withPath("/v2/chat"))
            .thenRespondWithLlm(llm(Provider.COHERE, replyWithToolCall().withStreaming(true))));

        Sent sent = fixture.stream(post("/v2/chat", "{\"model\":\"m\",\"stream\":true,\"messages\":[]}"));

        List<LogEntry> entries = fixture.responseEntries(sent.correlationId);
        assertThat(entries, hasSize(1));
        assertThat(entries.get(0).getHttpResponse(), is(nullValue()));
        assertThat(entries.get(0).getMessageFormat(), containsString("returning streaming LLM response"));
    }

    // ---- what reads the entry ----

    @Test
    public void shouldCountAStreamedCallOnceWhenVerifyingByExpectationId() throws Exception {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        Expectation expectation = new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true)));
        fixture.httpState.add(expectation);

        fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"));
        fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}"));

        CompletableFuture<String> result = new CompletableFuture<>();
        fixture.httpState.getMockServerLog().verify(new Verification()
            .withExpectationId(new ExpectationId().withId(expectation.getId()))
            .withTimes(VerificationTimes.exactly(2)), result::complete);
        assertThat(result.get(10, TimeUnit.SECONDS), is(""));
    }

    @Test
    public void shouldRedactTheLoggedWholeReplyAsAReplyThatIsNotStreamed() {
        Configuration configuration = configuration().logLevel(Level.INFO).redactSecretsInLog(true).fixtureBodyRedactFields("password");
        Fixture fixture = new Fixture(configuration, true);
        Completion reply = completion().withText("done").withToolCall(toolUse("login").withId("toolu_fixed").withArguments("{\"password\":\"hunter2\"}"));
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages").withHeader("x-mode", "stream"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, reply.mutableCopy().withStreaming(true))));
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages").withHeader("x-mode", "whole"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, reply)));
        String body = "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}";
        String streamed = fixture.stream(post("/v1/messages", body).withHeader("x-mode", "stream")).correlationId;
        String whole = fixture.whole(post("/v1/messages", body).withHeader("x-mode", "whole"));

        HttpResponse redactedStream = fixture.onlyEntryOf(streamed).getRedactedHttpResponse(configuration);
        HttpResponse redactedWhole = fixture.onlyEntryOf(whole).getRedactedHttpResponse(configuration);

        assertThat(redactedStream.getBodyAsString(), not(containsString("hunter2")));
        assertThat(json(redactedStream).at("/content/1/input/password"), is(json(redactedWhole).at("/content/1/input/password")));
        assertSameReply(redactedStream, redactedWhole);
    }

    @Test
    public void shouldCutTheLoggedWholeReplyToMaxLoggedBodyBytesAsAReplyThatIsNotStreamed() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO).maxLoggedBodyBytes(40), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true))));

        HttpResponse logged = fixture.onlyResponseOf(fixture.stream(post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}")).correlationId);

        assertThat(logged.getFirstHeader(org.mockserver.log.MockServerEventLog.TRUNCATED_BODY_HEADER), is(notNullValue()));
        assertThat(logged.getBodyAsRawBytes().length, is(40));
    }

    @Test
    public void shouldNotRecordAStreamOfLoadGeneratedTraffic() {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath("/v1/messages"))
            .thenRespondWithLlm(llm(Provider.ANTHROPIC, replyWithToolCall().withStreaming(true))));
        HttpRequest request = post("/v1/messages", "{\"model\":\"m\",\"max_tokens\":64,\"stream\":true,\"messages\":[]}");
        request.setLoadGenerated(true);

        Sent sent = fixture.stream(request);

        assertThat(sent.wire, containsString("message_stop"));
        assertThat(fixture.responseEntries(sent.correlationId), is(empty()));
    }

    // ---- helpers ----

    private void assertStreamedEntryEqualsWholeEntry(Provider provider, String path, String body) {
        Fixture fixture = new Fixture(configuration().logLevel(Level.INFO), true);
        fixture.httpState.add(new Expectation(request().withPath(path.split("\\?")[0]).withHeader("x-mode", "stream"))
            .thenRespondWithLlm(llm(provider, replyWithToolCall().withStreaming(true))));
        fixture.httpState.add(new Expectation(request().withPath(path.split("\\?")[0]).withHeader("x-mode", "whole"))
            .thenRespondWithLlm(llm(provider, replyWithToolCall())));

        Sent streamed = fixture.stream(post(path, body).withHeader("x-mode", "stream"));
        String whole = fixture.whole(post(path, body).withHeader("x-mode", "whole"));

        HttpResponse streamedResponse = fixture.onlyResponseOf(streamed.correlationId);
        assertThat(provider + " streamed entry is the whole form", streamedResponse.getFirstHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is("true"));
        assertSameReply(streamedResponse, fixture.onlyResponseOf(whole));
        for (String toolCallId : generatedToolCallIds(json(streamedResponse))) {
            assertThat(provider + " logged tool call id " + toolCallId + " is the one streamed", streamed.wire, containsString(toolCallId));
        }
        if (!(provider == Provider.GEMINI || provider == Provider.OLLAMA)) {
            assertThat(provider + " generates a tool call id", generatedToolCallIds(json(streamedResponse)), not(empty()));
        }
    }

    private static void assertSameReply(HttpResponse streamed, HttpResponse whole) {
        assertThat(streamed.getStatusCode(), is(whole.getStatusCode()));
        assertThat(headers(streamed.clone().removeHeader(RecordingHeaders.STREAMED_WHOLE_FORM)), is(headers(whole)));
        assertThat(withoutGeneratedValues(json(streamed)), is(withoutGeneratedValues(json(whole))));
    }

    private static void assertHeadOnly(HttpResponse logged, String contentType, String reason) {
        assertThat(logged.getStatusCode(), is(200));
        assertThat(logged.getFirstHeader("content-type"), is(contentType));
        assertThat(logged.getFirstHeader(RecordingHeaders.STREAM_TRUNCATED), is("true"));
        assertThat(logged.getFirstHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON), is(reason));
        assertThat(logged.containsHeader(RecordingHeaders.STREAMED_WHOLE_FORM), is(false));
        assertThat("no body that was not sent", logged.getBodyAsRawBytes() == null || logged.getBodyAsRawBytes().length == 0, is(true));
    }

    private static List<String> headers(HttpResponse response) {
        return response.getHeaderList().stream().map(Header::toString).sorted().collect(Collectors.toList());
    }

    private static JsonNode json(HttpResponse response) {
        try {
            return MAPPER.readTree(response.getBodyAsString());
        } catch (Exception e) {
            throw new AssertionError("not JSON: " + response.getBodyAsString(), e);
        }
    }

    private static JsonNode withoutGeneratedValues(JsonNode node) {
        JsonNode copy = node.deepCopy();
        blankGenerated(copy);
        return copy;
    }

    private static void blankGenerated(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            List<String> generated = new ArrayList<>();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (GENERATED_FIELDS.contains(field.getKey()) && field.getValue().isValueNode()) {
                    generated.add(field.getKey());
                } else {
                    blankGenerated(field.getValue());
                }
            }
            generated.forEach(name -> ((ObjectNode) node).put(name, "<generated>"));
        } else if (node.isArray()) {
            node.forEach(HttpActionHandlerStreamedLlmLogTest::blankGenerated);
        }
    }

    private static List<String> generatedToolCallIds(JsonNode node) {
        List<String> ids = new ArrayList<>();
        collectToolCallIds(node, ids);
        return ids;
    }

    private static void collectToolCallIds(JsonNode node, List<String> ids) {
        if (node.isObject()) {
            node.fields().forEachRemaining(field -> {
                if (field.getValue().isTextual() && GENERATED_FIELDS.contains(field.getKey()) && GENERATED_TOOL_CALL_ID.matcher(field.getValue().asText()).matches()) {
                    ids.add(field.getValue().asText());
                } else {
                    collectToolCallIds(field.getValue(), ids);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectToolCallIds(child, ids));
        }
    }

    private static Completion replyWithToolCall() {
        return completion()
            .withText("Paris is sunny")
            .withToolCall(toolUse("get_weather").withArguments("{\"city\":\"Paris\"}"))
            .withUsage(Usage.usage().withInputTokens(5).withOutputTokens(7));
    }

    private static HttpLlmResponse llm(Provider provider, Completion completion) {
        return llmResponse().withProvider(provider).withModel("m").withCompletion(completion);
    }

    private static String openAiChatBody() {
        return "{\"model\":\"m\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}";
    }

    private static String geminiBody() {
        return "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":\"Hi\"}]}]}";
    }

    private static HttpRequest post(String pathAndQuery, String body) {
        String[] parts = pathAndQuery.split("\\?", 2);
        HttpRequest request = request().withMethod("POST").withPath(parts[0]).withBody(body).withKeepAlive(true);
        if (parts.length > 1) {
            String[] parameter = parts[1].split("=", 2);
            request.withQueryStringParameter(parameter[0], parameter[1]);
        }
        request.withLogCorrelationId(UUIDService.getNonSecureUUID());
        return request;
    }

    private static final class Sent {
        final String correlationId;
        final String wire;
        final EmbeddedChannel channel;

        Sent(String correlationId, String wire, EmbeddedChannel channel) {
            this.correlationId = correlationId;
            this.wire = wire;
            this.channel = channel;
        }
    }

    /** Fails the write of a body chunk after {@code chunks} have been written and closes the connection, as a client leaving does. */
    private static final class LeavesAfter extends ChannelOutboundHandlerAdapter {
        private final int chunks;
        private int written;
        private volatile boolean left;

        LeavesAfter(int chunks) {
            this.chunks = chunks;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof HttpContent && written++ >= chunks) {
                ReferenceCountUtil.release(msg);
                left = true;
                promise.setFailure(new ClosedChannelException());
                ctx.close();
                return;
            }
            super.write(ctx, msg, promise);
        }
    }

    /** Never completes the write of the first event, as a client that stopped reading holds a stream open. */
    private static final class Stalls extends ChannelOutboundHandlerAdapter {
        private boolean stalled;

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (!stalled && msg instanceof HttpContent) {
                stalled = true;
                ReferenceCountUtil.release(msg);
                return;
            }
            super.write(ctx, msg, promise);
        }
    }

    /** Fails the first write {@code fails} accepts, without closing the connection. */
    private static final class FailsWrite extends ChannelOutboundHandlerAdapter {
        private final java.util.function.Predicate<Object> fails;
        private volatile boolean failed;

        FailsWrite(java.util.function.Predicate<Object> fails) {
            this.fails = fails;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (!failed && fails.test(msg)) {
                failed = true;
                ReferenceCountUtil.release(msg);
                promise.setFailure(new ClosedChannelException());
                return;
            }
            super.write(ctx, msg, promise);
        }
    }

    private final class Fixture {
        final HttpState httpState;
        final HttpActionHandler actionHandler;
        final Configuration configuration;
        final boolean synchronous;

        Fixture(Configuration configuration, boolean synchronous) {
            this.configuration = configuration;
            this.synchronous = synchronous;
            MockServerLogger mockServerLogger = new MockServerLogger(configuration, HttpActionHandlerStreamedLlmLogTest.class);
            Scheduler scheduler = new Scheduler(configuration, mockServerLogger, synchronous);
            schedulers.add(scheduler);
            httpState = new HttpState(configuration, mockServerLogger, scheduler);
            states.add(httpState);
            actionHandler = new HttpActionHandler(configuration, null, httpState, null, null);
        }

        Sent stream(HttpRequest request, io.netty.channel.ChannelHandler... before) {
            ChannelInboundHandlerAdapter last = new ChannelInboundHandlerAdapter();
            io.netty.channel.ChannelHandler[] handlers = new io.netty.channel.ChannelHandler[before.length + 1];
            System.arraycopy(before, 0, handlers, 0, before.length);
            handlers[before.length] = last;
            EmbeddedChannel channel = new EmbeddedChannel(handlers);
            actionHandler.processAction(request, new CapturingWriter(configuration), channel.pipeline().context(last), LOCAL_ADDRESSES, false, synchronous);
            if (synchronous) {
                runPendingTasks(channel);
            }
            return new Sent(request.getLogCorrelationId(), synchronous ? wire(channel) : "", channel);
        }

        String whole(HttpRequest request) {
            CapturingWriter writer = new CapturingWriter(configuration);
            actionHandler.processAction(request, writer, null, LOCAL_ADDRESSES, false, true);
            assertThat("the call that is not streamed was answered", writer.response, is(notNullValue()));
            return request.getLogCorrelationId();
        }

        List<LogEntry> entries(String correlationId) {
            CompletableFuture<List<LogEntry>> entries = new CompletableFuture<>();
            httpState.getMockServerLog().retrieveLogEntriesByCorrelationId(correlationId, entries::complete);
            try {
                return entries.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        /** The response entries a reply logs, leaving out the request-only one a reply that is not streamed logs first. */
        List<LogEntry> responseEntries(String correlationId) {
            return entries(correlationId).stream()
                .filter(entry -> entry.getType() == LogEntry.LogMessageType.EXPECTATION_RESPONSE)
                .filter(entry -> !entry.getMessageFormat().startsWith("returning LLM response"))
                .collect(Collectors.toList());
        }

        LogEntry onlyEntryOf(String correlationId) {
            List<LogEntry> entries = responseEntries(correlationId);
            if (entries.size() != 1) {
                throw new AssertionError("expected one response entry for " + correlationId + " but the log has: "
                    + entries(correlationId).stream().map(entry -> entry.getType() + " " + entry.getMessage()
                    + (entry.getThrowable() != null ? " " + entry.getThrowable() : "")).collect(Collectors.joining("\n")));
            }
            return entries.get(0);
        }

        HttpResponse onlyResponseOf(String correlationId) {
            HttpResponse response = onlyEntryOf(correlationId).getHttpResponse();
            assertThat(response, is(notNullValue()));
            return response;
        }

        HttpResponse awaitOnlyResponseOf(String correlationId) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 10_000;
            while (responseEntries(correlationId).isEmpty() && System.currentTimeMillis() < deadline) {
                TimeUnit.MILLISECONDS.sleep(20);
            }
            return onlyResponseOf(correlationId);
        }

        /**
         * Netty notifies a write's listeners inline only 8 deep, then on the channel's executor, which on an
         * {@link EmbeddedChannel} runs only when asked, so a stream written from a write's listener needs this.
         */
        private void runPendingTasks(EmbeddedChannel channel) {
            int queued = -1;
            for (int i = 0; i < 10_000 && channel.outboundMessages().size() != queued; i++) {
                queued = channel.outboundMessages().size();
                channel.runPendingTasks();
            }
        }

        private String wire(EmbeddedChannel channel) {
            StringBuilder wire = new StringBuilder();
            Object outbound;
            while ((outbound = channel.readOutbound()) != null) {
                if (outbound instanceof HttpContent) {
                    wire.append(((HttpContent) outbound).content().toString(StandardCharsets.ISO_8859_1));
                }
                ReferenceCountUtil.release(outbound);
            }
            Matcher chunks = BEDROCK_CHUNK_BYTES.matcher(wire);
            StringBuilder decoded = new StringBuilder();
            while (chunks.find()) {
                decoded.append(new String(Base64.getDecoder().decode(chunks.group(1)), StandardCharsets.UTF_8));
            }
            return wire.append(decoded).toString();
        }
    }

    private static final class CapturingWriter extends ResponseWriter {
        volatile HttpResponse response;

        CapturingWriter(Configuration configuration) {
            super(configuration, new MockServerLogger(configuration, CapturingWriter.class));
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
        }
    }
}
