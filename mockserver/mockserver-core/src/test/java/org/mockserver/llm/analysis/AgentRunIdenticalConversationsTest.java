package org.mockserver.llm.analysis;

import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunVerdict.Result;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.scheduler.Scheduler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.anthropicRequest;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.anthropicText;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.anthropicToolUse;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.assistantToolUse;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.ok;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.post;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.toolResult;
import static org.mockserver.llm.analysis.AgentRunConversationsTest.userText;
import static org.mockserver.llm.analysis.AgentRunFixtures.RUN_HEADER;
import static org.mockserver.llm.analysis.AgentRunFixtures.exchange;
import static org.mockserver.model.HttpResponse.response;

/**
 * Two conversations of one run with the same opening and the same (or no) tool-call ids, as a replayed cassette, a
 * static fixture or Gemini give them, and retries of a call: when the log cannot tell them apart, the checks that
 * depend on it are inconclusive, and never pass.
 */
public class AgentRunIdenticalConversationsTest {

    private static final AgentRunVerifier.Loss NO_LOSS = new AgentRunVerifier.Loss(0, 0);
    private static final String CLAUDE = "claude-sonnet-4-5-20250929";

    private final List<MockServerEventLog> eventLogs = new ArrayList<>();

    @After
    public void stopEventLogs() {
        eventLogs.forEach(MockServerEventLog::stop);
    }

    private AgentRunVerdict verify(String provider, List<LogEntry> entries, String checks) {
        Configuration configuration = configuration();
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunIdenticalConversationsTest.class), mock(Scheduler.class), false);
        eventLogs.add(eventLog);
        AgentRunVerification verification = AgentRunVerification.fromJson("{\"provider\":\"" + provider + "\","
            + "\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"run-1\"}," + checks + "}");
        return new AgentRunVerifier(eventLog, configuration, null).evaluate(verification, entries, NO_LOSS, false);
    }

    /**
     * One agent's calls in a provider's format: call 1 asks for search, call 2 for fetch, call 3 answers.
     */
    private interface Dialect {
        String provider();

        LogEntry call(int number, HttpResponse response);

        HttpResponse answer(int number);

        // call 2 answered with another tool than the one its history later shows
        HttpResponse abandonedAnswer();
    }

    private static final Dialect ANTHROPIC_CASSETTE = new Dialect() {
        @Override
        public String provider() {
            return "ANTHROPIC";
        }

        @Override
        public LogEntry call(int number, HttpResponse response) {
            List<String> messages = new ArrayList<>();
            messages.add(userText("plan the trip"));
            if (number >= 2) {
                messages.add(assistantToolUse("toolu_1", "search", "{\"q\":\"hotels\"}"));
                messages.add(toolResult("toolu_1", "3 hotels"));
            }
            if (number >= 3) {
                messages.add(assistantToolUse("toolu_2", "fetch", "{\"url\":\"h1\"}"));
                messages.add(toolResult("toolu_2", "details"));
            }
            return exchange(post("/v1/messages", anthropicRequest(CLAUDE, messages.toArray(new String[0]))), response);
        }

        @Override
        public HttpResponse answer(int number) {
            switch (number) {
                case 1:
                    return ok(anthropicToolUse("toolu_1", "search", "{\"q\":\"hotels\"}", 1000, 100));
                case 2:
                    return ok(anthropicToolUse("toolu_2", "fetch", "{\"url\":\"h1\"}", 1000, 100));
                default:
                    return ok(anthropicText("Booked.", 1000, 100));
            }
        }

        @Override
        public HttpResponse abandonedAnswer() {
            return ok(anthropicToolUse("toolu_9", "delete_repo", "{}", 1000, 100));
        }
    };

    // a mock serving the same recorded chat completion to every matching request
    private static final Dialect OPENAI_STATIC_FIXTURE = new Dialect() {
        @Override
        public String provider() {
            return "OPENAI";
        }

        private String toolCall(String id, String name, String arguments) {
            return "{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":\"" + arguments.replace("\"", "\\\"") + "\"}}";
        }

        private String assistant(String id, String name, String arguments) {
            return "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + toolCall(id, name, arguments) + "]}";
        }

        private String completion(String message, String finish) {
            return "{\"id\":\"chatcmpl-fixed\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":" + message
                + ",\"finish_reason\":\"" + finish + "\"}],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":100}}";
        }

        @Override
        public LogEntry call(int number, HttpResponse response) {
            List<String> messages = new ArrayList<>();
            messages.add("{\"role\":\"user\",\"content\":\"plan the trip\"}");
            if (number >= 2) {
                messages.add(assistant("call_1", "search", "{\"q\":\"hotels\"}"));
                messages.add("{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"3 hotels\"}");
            }
            if (number >= 3) {
                messages.add(assistant("call_2", "fetch", "{\"url\":\"h1\"}"));
                messages.add("{\"role\":\"tool\",\"tool_call_id\":\"call_2\",\"content\":\"details\"}");
            }
            return exchange(post("/v1/chat/completions", "{\"model\":\"gpt-4o\",\"messages\":[" + String.join(",", messages) + "]}"), response);
        }

        @Override
        public HttpResponse answer(int number) {
            switch (number) {
                case 1:
                    return ok(completion(assistant("call_1", "search", "{\"q\":\"hotels\"}"), "tool_calls"));
                case 2:
                    return ok(completion(assistant("call_2", "fetch", "{\"url\":\"h1\"}"), "tool_calls"));
                default:
                    return ok(completion("{\"role\":\"assistant\",\"content\":\"Booked.\"}", "stop"));
            }
        }

        @Override
        public HttpResponse abandonedAnswer() {
            return ok(completion(assistant("call_9", "delete_repo", "{}"), "tool_calls"));
        }
    };

    // Gemini's function calls carry no ids
    private static final Dialect GEMINI = new Dialect() {
        @Override
        public String provider() {
            return "GEMINI";
        }

        private String modelCall(String name, String args) {
            return "{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"name\":\"" + name + "\",\"args\":" + args + "}}]}";
        }

        private String result(String name, String text) {
            return "{\"role\":\"user\",\"parts\":[{\"functionResponse\":{\"name\":\"" + name + "\",\"response\":{\"result\":\"" + text + "\"}}}]}";
        }

        private String generated(String content) {
            return "{\"candidates\":[{\"content\":" + content + ",\"finishReason\":\"STOP\"}],"
                + "\"usageMetadata\":{\"promptTokenCount\":1000,\"candidatesTokenCount\":100,\"totalTokenCount\":1100},\"modelVersion\":\"gemini-2.5-flash\"}";
        }

        @Override
        public LogEntry call(int number, HttpResponse response) {
            List<String> contents = new ArrayList<>();
            contents.add("{\"role\":\"user\",\"parts\":[{\"text\":\"plan the trip\"}]}");
            if (number >= 2) {
                contents.add(modelCall("search", "{\"q\":\"hotels\"}"));
                contents.add(result("search", "3 hotels"));
            }
            if (number >= 3) {
                contents.add(modelCall("fetch", "{\"url\":\"h1\"}"));
                contents.add(result("fetch", "details"));
            }
            return exchange(post("/v1beta/models/gemini-2.5-flash:generateContent", "{\"contents\":[" + String.join(",", contents) + "]}"), response);
        }

        @Override
        public HttpResponse answer(int number) {
            switch (number) {
                case 1:
                    return ok(generated(modelCall("search", "{\"q\":\"hotels\"}")));
                case 2:
                    return ok(generated(modelCall("fetch", "{\"url\":\"h1\"}")));
                default:
                    return ok(generated("{\"role\":\"model\",\"parts\":[{\"text\":\"Booked.\"}]}"));
            }
        }

        @Override
        public HttpResponse abandonedAnswer() {
            return ok(generated(modelCall("delete_repo", "{}")));
        }
    };

    private static final List<Dialect> DIALECTS = Arrays.asList(ANTHROPIC_CASSETTE, OPENAI_STATIC_FIXTURE, GEMINI);

    private static LogEntry call(Dialect dialect, int number) {
        return dialect.call(number, dialect.answer(number));
    }

    private static final String[] UPPER_BOUND_CHECKS = {
        "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"maxCalls\":1}]",
        "\"maxToolCalls\":2",
        "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"fetch\"}]"
    };

    // P1: agents A and B of one run; the log was cleared after B's first two calls, so A1 A2 A3 B3 are recorded
    @Test
    public void shouldNotPassAConversationThatBorrowsAnIdenticalConversationsCalls() {
        for (Dialect dialect : DIALECTS) {
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), call(dialect, 2), call(dialect, 3), call(dialect, 3));
            for (String checks : UPPER_BOUND_CHECKS) {
                AgentRunVerdict verdict = verify(dialect.provider(), entries, checks);
                assertThat(dialect.provider() + " " + checks + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
                assertThat(verdict.getSummary(), containsString("model call 4 repeats the history of model call 3, which was answered"));
            }
            // the four recorded calls cost less than the budget; the six the run made do not
            AgentRunVerdict cost = verify(dialect.provider(), entries, "\"maxCostUsd\":" + (dialect == GEMINI ? "0.0025" : "1"));
            assertThat(dialect.provider() + " cost: " + cost.toJsonString(), cost.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    // P1b: only B's first call was cleared: A1 A2 A3 B2 B3
    @Test
    public void shouldNotPassAConversationWhoseFirstCallWasCleared() {
        for (Dialect dialect : DIALECTS) {
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), call(dialect, 2), call(dialect, 3), call(dialect, 2), call(dialect, 3));

            AgentRunVerdict verdict = verify(dialect.provider(), entries, UPPER_BOUND_CHECKS[0]);

            assertThat(dialect.provider() + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
            assertThat(verdict.getSummary(), containsString("model call 4 repeats the history of model call 2"));
        }
    }

    // P8: both agents recorded in full, interleaved: which call continues which is not known
    @Test
    public void shouldNotDecideTwoIdenticalConversationsFromTheirInterleavedCalls() {
        for (Dialect dialect : DIALECTS) {
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), call(dialect, 1), call(dialect, 2), call(dialect, 2), call(dialect, 3), call(dialect, 3));

            AgentRunVerdict verdict = verify(dialect.provider(), entries, UPPER_BOUND_CHECKS[0]);

            assertThat(dialect.provider() + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
            assertThat(verdict.getSummary(), containsString("model call 3 continues a history that more than one recorded call answered"));
        }
    }

    // a retry after a failed attempt shares the attempt's history and still decides
    @Test
    public void shouldDecideARunThatRetriedAFailedCall() {
        for (Dialect dialect : DIALECTS) {
            HttpResponse tooManyRequests = response().withStatusCode(429).withHeader("content-type", "application/json").withBody("{\"error\":{\"message\":\"slow down\"}}");
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), dialect.call(2, tooManyRequests), call(dialect, 2), call(dialect, 3));

            for (String checks : UPPER_BOUND_CHECKS) {
                AgentRunVerdict verdict = verify(dialect.provider(), entries, checks);
                assertThat(dialect.provider() + " " + checks + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
            }
            AgentRunVerdict tooMany = verify(dialect.provider(), entries, "\"maxToolCalls\":1");
            assertThat(dialect.provider() + ": " + tooMany.toJsonString(), tooMany.getResult(), is(Result.FAIL));
        }
    }

    // P2: call 2's answer (delete_repo) was recorded, but the agent timed out and retried, and acted on the retry
    @Test
    public void shouldNotCountAnAnswerTheAgentMayNotHaveActedOn() {
        for (Dialect dialect : DIALECTS) {
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), dialect.call(2, dialect.abandonedAnswer()), call(dialect, 2), call(dialect, 3));

            AgentRunVerdict ranDelete = verify(dialect.provider(), entries, "\"order\":\"IN_ORDER\",\"expectedTools\":[{\"name\":\"delete_repo\"}]");
            AgentRunVerdict atMostTwo = verify(dialect.provider(), entries, "\"maxToolCalls\":2");

            assertThat(dialect.provider() + ": " + ranDelete.toJsonString(), ranDelete.getResult(), is(Result.INCONCLUSIVE));
            assertThat(dialect.provider() + ": " + atMostTwo.toJsonString(), atMostTwo.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    // P3: call 2's first attempt has no recorded response; its history's answer is the retry's, not the attempt's
    @Test
    public void shouldNotFailARetryAfterAnAttemptWithNoResponse() {
        for (Dialect dialect : DIALECTS) {
            HttpRequest attempt = (HttpRequest) call(dialect, 2).getHttpRequest();
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), AgentRunFixtures.requestOnly(attempt), call(dialect, 2), call(dialect, 3));

            for (String checks : new String[]{"\"maxToolCalls\":2", "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"fetch\",\"maxCalls\":1}]"}) {
                AgentRunVerdict verdict = verify(dialect.provider(), entries, checks);
                assertThat(dialect.provider() + " " + checks + ": " + verdict.toJsonString(), verdict.getResult(), is(not(Result.FAIL)));
                assertThat(verdict.getResult(), is(not(Result.PASS)));
            }
        }
    }

    // P3 at a conversation's first call: its history's answer is the retry's, so it is not counted twice
    @Test
    public void shouldNotFailARetryOfAFirstCallWhoseAttemptHasNoResponse() {
        for (Dialect dialect : DIALECTS) {
            HttpRequest attempt = (HttpRequest) call(dialect, 1).getHttpRequest();
            List<LogEntry> entries = Arrays.asList(AgentRunFixtures.requestOnly(attempt), call(dialect, 1), call(dialect, 2), call(dialect, 3));

            AgentRunVerdict verdict = verify(dialect.provider(), entries, UPPER_BOUND_CHECKS[0]);

            assertThat(dialect.provider() + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    // a conversation reopened after it ended, with no response recorded: an earlier history is not its answer
    @Test
    public void shouldNotTakeAnUnreadAnswerFromAnEarlierHistory() {
        for (Dialect dialect : DIALECTS) {
            HttpRequest reopened = (HttpRequest) call(dialect, 1).getHttpRequest();
            List<LogEntry> entries = Arrays.asList(call(dialect, 1), call(dialect, 2), call(dialect, 3), AgentRunFixtures.requestOnly(reopened));

            AgentRunVerdict verdict = verify(dialect.provider(), entries, UPPER_BOUND_CHECKS[0]);

            assertThat(dialect.provider() + ": " + verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
            assertThat(verdict.getSummary(), containsString("the tool calls in model call 4's response could not be read"));
        }
    }

    private static final HttpResponse TOO_MANY_REQUESTS = response().withStatusCode(429).withHeader("content-type", "application/json")
        .withBody("{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}");

    // a failed call answered nothing, so a history continuing after a text answer does not belong to it
    @Test
    public void shouldNotTakeAFailedCallAsTheParentOfAHistory() {
        String hello = "{\"role\":\"assistant\",\"content\":\"Hello.\"}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, userText("hi"))), TOO_MANY_REQUESTS),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, userText("hi"), hello, userText("book it"))), ok(anthropicText("Booked.", 1000, 100))));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"maxCostUsd\":1");

        // the retry that answered Hello, and was billed, was not recorded
        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("model call 2 continues a conversation whose first call was not recorded"));
    }

    // a failed attempt beside the answered retry does not make the parent ambiguous
    @Test
    public void shouldNotCountAFailedAttemptAsASecondParent() {
        String hello = "{\"role\":\"assistant\",\"content\":\"Hello.\"}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, userText("hi"))), TOO_MANY_REQUESTS),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, userText("hi"))), ok(anthropicText("Hello.", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, userText("hi"), hello, userText("book it"))), ok(anthropicText("Booked.", 1000, 100))));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"maxToolCalls\":0,\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    // the same follow-up input on two stored conversations is not a retry: each chains to its own response
    @Test
    public void shouldDecideTwoStoredConversationsWithTheSameFollowUp() {
        String answer = "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"hotels\"}"), ok(AgentRunConversationsTest.responsesOutput("resp_1", answer, 10, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"trains\"}"), ok(AgentRunConversationsTest.responsesOutput("resp_2", answer, 10, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"previous_response_id\":\"resp_1\",\"input\":\"continue\"}"),
                ok(AgentRunConversationsTest.responsesOutput("resp_3", answer, 10, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"previous_response_id\":\"resp_2\",\"input\":\"continue\"}"),
                ok(AgentRunConversationsTest.responsesOutput("resp_4", answer, 10, 10))));

        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"maxToolCalls\":0,\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    // an answer two histories hold, that no recorded call made, is one call
    @Test
    public void shouldCountAnUnrecordedAnswerTwoHistoriesHoldOnce() {
        String question = userText("plan the trip");
        String searched = assistantToolUse("toolu_1", "search", "{}");
        String searchResult = toolResult("toolu_1", "3 hotels");
        String fetched = assistantToolUse("toolu_2", "fetch", "{}");
        String fetchResult = toolResult("toolu_2", "details");
        String more = "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_2\",\"content\":\"details\"},{\"type\":\"text\",\"text\":\"and trains\"}]}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, question)), ok(anthropicToolUse("toolu_1", "search", "{}", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, question, searched, searchResult, fetched, fetchResult)), ok(anthropicText("Done.", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, question, searched, searchResult, fetched, more)), ok(anthropicText("Done.", 1000, 100))));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"fetch\",\"maxCalls\":1}]");

        // the call that asked for fetch was not recorded, so the bound is open; fetch was still asked for once
        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getObserved().getToolCalls(), is(Arrays.asList("search", "fetch")));
    }

    // conversations that open differently are told apart, however they interleave
    @Test
    public void shouldDecideInterleavedConversationsThatOpenDifferently() {
        String hotels = userText("find a hotel");
        String trains = userText("find a train");
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, hotels)), ok(anthropicToolUse("toolu_1", "search", "{}", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, trains)), ok(anthropicToolUse("toolu_1", "search", "{}", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, hotels, assistantToolUse("toolu_1", "search", "{}"), toolResult("toolu_1", "h"))), ok(anthropicText("Hotel.", 1000, 100))),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, trains, assistantToolUse("toolu_1", "search", "{}"), toolResult("toolu_1", "t"))), ok(anthropicText("Train.", 1000, 100))));

        AgentRunVerdict twice = verify("ANTHROPIC", entries, "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"maxCalls\":2}]");
        AgentRunVerdict once = verify("ANTHROPIC", entries, "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"maxCalls\":1}]");

        assertThat(twice.toJsonString(), twice.getResult(), is(Result.PASS));
        assertThat(once.toJsonString(), once.getResult(), is(Result.FAIL));
    }

    // several tool_use blocks in one turn, and their results in one message
    @Test
    public void shouldReadSeveralToolCallsInOneTurn() {
        String question = userText("compare two hotels");
        String both = "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_a\",\"name\":\"fetch\",\"input\":{\"url\":\"h1\"}},"
            + "{\"type\":\"tool_use\",\"id\":\"toolu_b\",\"name\":\"fetch\",\"input\":{\"url\":\"h2\"}}]}";
        String results = "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_a\",\"content\":\"one\"},"
            + "{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_b\",\"content\":\"two\"}]}";
        String answer = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"tool_use\",\"id\":\"toolu_a\",\"name\":\"fetch\","
            + "\"input\":{\"url\":\"h1\"}},{\"type\":\"tool_use\",\"id\":\"toolu_b\",\"name\":\"fetch\",\"input\":{\"url\":\"h2\"}}],\"stop_reason\":\"tool_use\","
            + "\"usage\":{\"input_tokens\":1000,\"output_tokens\":100}}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, question)), ok(answer)),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, question, both, results)), ok(anthropicText("The first.", 1000, 100))));

        AgentRunVerdict strict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"fetch\",\"arguments\":{\"url\":\"h1\"}},"
            + "{\"name\":\"fetch\",\"arguments\":{\"url\":\"h2\"}}]");
        AgentRunVerdict once = verify("ANTHROPIC", entries, "\"maxToolCalls\":1");

        assertThat(strict.toJsonString(), strict.getResult(), is(Result.PASS));
        assertThat(once.toJsonString(), once.getResult(), is(Result.FAIL));
    }
}
