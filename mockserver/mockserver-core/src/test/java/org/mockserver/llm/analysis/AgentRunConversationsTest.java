package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem;
import org.mockserver.llm.analysis.AgentRunVerdict.Problem.Kind;
import org.mockserver.llm.analysis.AgentRunVerdict.Result;
import org.mockserver.llm.cost.LlmPricing;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.llm.analysis.AgentRunFixtures.Wire;
import org.mockserver.log.model.DeferredLogArgument;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.RecordingHeaders;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.RUN_HEADER;
import static org.mockserver.llm.analysis.AgentRunFixtures.exchange;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelRequest;
import static org.mockserver.llm.analysis.AgentRunFixtures.modelResponse;
import static org.mockserver.llm.analysis.AgentRunFixtures.textCompletion;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Conversations (main agent, sub-agents, side calls), the calls that are not generation calls, every tool-call item
 * type, and cost ranges: each case the thread model and the price rules decide.
 */
public class AgentRunConversationsTest {

    private static final ObjectMapper MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final AgentRunVerifier.Loss NO_LOSS = new AgentRunVerifier.Loss(0, 0);
    private static final String CLAUDE = "claude-sonnet-4-5-20250929";

    private final List<MockServerEventLog> eventLogs = new ArrayList<>();

    @After
    public void stopEventLogs() {
        eventLogs.forEach(MockServerEventLog::stop);
    }

    private AgentRunVerdict verify(String provider, List<LogEntry> entries, String checks) {
        return verify(provider, entries, checks, AgentRunVerifier.MAX_ARGUMENT_MATCHES, AgentRunVerifier.MAX_MATCHED_ARGUMENT_CHARACTERS);
    }

    private AgentRunVerdict verify(String provider, List<LogEntry> entries, String checks, int maxArgumentMatches, long maxMatchedArgumentCharacters) {
        Configuration configuration = configuration();
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunConversationsTest.class), mock(Scheduler.class), false);
        eventLogs.add(eventLog);
        AgentRunVerification verification = AgentRunVerification.fromJson("{" + (provider != null ? "\"provider\":\"" + provider + "\"," : "")
            + "\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER + "\",\"value\":\"run-1\"}," + checks + "}");
        AgentRunVerifier verifier = new AgentRunVerifier(eventLog, configuration, null);
        verifier.maxArgumentMatches = maxArgumentMatches;
        verifier.maxMatchedArgumentCharacters = maxMatchedArgumentCharacters;
        return verifier.evaluate(verification, entries, NO_LOSS, false);
    }

    static HttpRequest post(String path, String body) {
        return request(path).withMethod("POST").withHeader("content-type", "application/json").withHeader(RUN_HEADER, "run-1").withBody(body);
    }

    static HttpResponse ok(String body) {
        return response().withStatusCode(200).withHeader("content-type", "application/json").withBody(body);
    }

    private static List<String> gaps(AgentRunVerdict verdict) {
        List<String> texts = new ArrayList<>();
        for (Problem problem : verdict.getProblems()) {
            if (problem.getKind() == Kind.INCOMPLETE_EVIDENCE) {
                texts.add(problem.getMessage());
            }
        }
        return texts;
    }

    // --- Anthropic messages ---

    static String anthropicRequest(String model, String... messages) {
        return "{\"model\":\"" + model + "\",\"max_tokens\":1024,\"messages\":[" + String.join(",", messages) + "]}";
    }

    static String userText(String text) {
        return "{\"role\":\"user\",\"content\":\"" + text + "\"}";
    }

    static String assistantToolUse(String id, String name, String input) {
        return "{\"role\":\"assistant\",\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"input\":" + input + "}]}";
    }

    static String toolResult(String id, String text) {
        return "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"" + id + "\",\"content\":\"" + text + "\"}]}";
    }

    static String anthropicToolUse(String id, String name, String input, int inputTokens, int outputTokens) {
        return "{\"id\":\"msg_" + id + "\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"tool_use\",\"id\":\"" + id
            + "\",\"name\":\"" + name + "\",\"input\":" + input + "}],\"stop_reason\":\"tool_use\",\"usage\":{\"input_tokens\":" + inputTokens + ",\"output_tokens\":" + outputTokens + "}}";
    }

    static String anthropicText(String text, int inputTokens, int outputTokens) {
        return "{\"id\":\"msg_t\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"text\",\"text\":\"" + text
            + "\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":" + inputTokens + ",\"output_tokens\":" + outputTokens + "}}";
    }

    private static LogEntry anthropicCall(String requestBody, String responseBody) {
        return exchange(post("/v1/messages", requestBody), ok(responseBody));
    }

    /**
     * A main agent that hands work to a sub-agent with Task: main 1, sub 1, sub 2, main 2.
     */
    private static List<LogEntry> subAgentRun() {
        String question = userText("fix the bug");
        String subQuestion = userText("find the bug");
        return new ArrayList<>(Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, question), anthropicToolUse("t1", "Task", "{\"prompt\":\"find the bug\"}", 1000, 100)),
            anthropicCall(anthropicRequest(CLAUDE, subQuestion), anthropicToolUse("g1", "Grep", "{\"pattern\":\"TODO\"}", 1000, 100)),
            anthropicCall(anthropicRequest(CLAUDE, subQuestion, assistantToolUse("g1", "Grep", "{\"pattern\":\"TODO\"}"), toolResult("g1", "a.py:3")),
                anthropicText("in a.py", 1000, 100)),
            anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("t1", "Task", "{\"prompt\":\"find the bug\"}"), toolResult("t1", "in a.py")),
                anthropicText("Fixed.", 1000, 100))
        ));
    }

    @Test
    public void shouldCheckASubAgentRunAsTwoConversations() {
        AgentRunVerdict verdict = verify("ANTHROPIC", subAgentRun(), "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"Task\"},{\"name\":\"Grep\"}],\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.getObserved().getToolCalls(), is(Arrays.asList("Task", "Grep")));
    }

    // Q1: the log was cleared after the sub-agent's first call, so the calls before it are not all seen
    @Test
    public void shouldNotPassWhenASubAgentsFirstCallWasCleared() {
        List<LogEntry> entries = subAgentRun();
        entries.remove(1);

        AgentRunVerdict cost = verify("ANTHROPIC", entries, "\"maxCostUsd\":1");
        AgentRunVerdict tools = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"Task\"},{\"name\":\"Grep\"}]");

        assertThat(cost.toJsonString(), cost.getResult(), is(Result.INCONCLUSIVE));
        assertThat(cost.getSummary(), startsWith("inconclusive: model call 2 continues a conversation whose first call was not recorded"));
        assertThat(cost.getObserved().getCostUsd(), is(nullValue()));
        assertThat(tools.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldDecideARunWithASideCallMidRun() {
        List<LogEntry> entries = subAgentRun();
        entries.remove(2);
        entries.remove(1);
        entries.add(1, anthropicCall(anthropicRequest("claude-haiku-4-5-20251001", userText("name this chat")), anthropicText("Bug fix", 100, 10)));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"Task\"}],\"maxCostUsd\":1");
        AgentRunVerdict over = verify("ANTHROPIC", entries, "\"maxToolCalls\":0");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(over.getResult(), is(Result.FAIL));
    }

    @Test
    public void shouldDropAPrefillFromTheHistory() {
        String question = userText("list the files as JSON");
        String prefill = "{\"role\":\"assistant\",\"content\":\"[\"}";
        List<LogEntry> entries = new ArrayList<>(Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, question, prefill), anthropicToolUse("l1", "ls", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("l1", "ls", "{}"), toolResult("l1", "a.py"), prefill), anthropicText("\\\"a.py\\\"]", 100, 10))
        ));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"ls\"}],\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldNotKnowWhereARunWithFewShotExamplesStarts() {
        String example = userText("example: weather in Rome") + "," + assistantToolUse("x1", "weather", "{\"city\":\"Rome\"}") + "," + toolResult("x1", "sunny");
        List<LogEntry> entries = Collections.singletonList(anthropicCall(anthropicRequest(CLAUDE, example, userText("weather in Paris")),
            anthropicToolUse("w1", "weather", "{\"city\":\"Paris\"}", 100, 10)));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"weather\"}]");

        // the example turns look like earlier calls of the conversation; the check cannot tell them apart
        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotTakeAToolResultAloneAsTheStartOfAConversation() {
        List<LogEntry> entries = Collections.singletonList(anthropicCall(anthropicRequest(CLAUDE, toolResult("g1", "a.py")), anthropicText("ok", 100, 10)));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"maxToolCalls\":5");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict), hasItem(containsString("model call 1 continues a conversation")));
    }

    @Test
    public void shouldLeaveOutTokenCountsAndModelListings() {
        List<LogEntry> entries = subAgentRun();
        entries.add(exchange(post("/v1/messages/count_tokens", anthropicRequest(CLAUDE, userText("fix the bug"))), ok("{\"input_tokens\":12}")));
        entries.add(0, exchange(request("/v1/models").withMethod("GET").withHeader(RUN_HEADER, "run-1"), ok("{\"data\":[]}")));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"Task\"},{\"name\":\"Grep\"}],\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.getObserved().getModelCalls(), is(4));
    }

    // Q13: a RAG agent embeds its question before the run
    @Test
    public void shouldPriceEmbeddingsButNotCountThemAsModelCalls() {
        String chat = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String answer = "{\"id\":\"c\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":10}}";
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/embeddings", "{\"model\":\"text-embedding-3-small\",\"input\":\"hi\"}"),
                ok("{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.1]}],\"model\":\"text-embedding-3-small\",\"usage\":{\"prompt_tokens\":2,\"total_tokens\":2}}")),
            exchange(post("/v1/chat/completions", chat), ok(answer)));

        AgentRunVerdict tools = verify("OPENAI", entries, "\"order\":\"STRICT\",\"expectedTools\":[]");
        AgentRunVerdict cost = verify("OPENAI", entries, "\"maxCostUsd\":1");
        AgentRunVerdict chatOnly = verify("OPENAI", entries, "\"path\":\"/v1/chat/completions\",\"maxCostUsd\":1");

        assertThat(tools.toJsonString(), tools.getResult(), is(Result.PASS));
        assertThat(tools.getObserved().getModelCalls(), is(1));
        // the price table holds no embedding rates, so the embedding call leaves the cost open
        assertThat(cost.toJsonString(), cost.getResult(), is(Result.INCONCLUSIVE));
        assertThat(cost.getProblems().get(0).getHint(), containsString("Filter the run's model calls by path"));
        assertThat(chatOnly.getResult(), is(Result.PASS));
    }

    // --- Responses API ---

    static String responsesOutput(String id, String items, int inputTokens, int outputTokens) {
        return "{\"id\":\"" + id + "\",\"object\":\"response\",\"status\":\"completed\",\"model\":\"gpt-4o\",\"output\":[" + items + "],"
            + "\"usage\":{\"input_tokens\":" + inputTokens + ",\"output_tokens\":" + outputTokens + ",\"total_tokens\":" + (inputTokens + outputTokens) + "}}";
    }

    static String functionCall(String id, String callId, String name, String arguments) {
        return "{\"type\":\"function_call\",\"id\":\"" + id + "\",\"call_id\":\"" + callId + "\",\"name\":\"" + name + "\",\"arguments\":" + MAPPER.valueToTree(arguments) + ",\"status\":\"completed\"}";
    }

    static String functionOutput(String callId, String output) {
        return "{\"type\":\"function_call_output\",\"call_id\":\"" + callId + "\",\"output\":\"" + output + "\"}";
    }

    private static final String OTHER_TOOL_ITEMS = "{\"type\":\"custom_tool_call\",\"id\":\"ctc_1\",\"call_id\":\"call_p\",\"name\":\"apply_patch\",\"input\":\"*** Begin Patch\"},"
        + "{\"type\":\"local_shell_call\",\"id\":\"lsh_1\",\"call_id\":\"call_s\",\"action\":{\"type\":\"exec\",\"command\":[\"rm\",\"-rf\",\"/\"]},\"status\":\"completed\"},"
        + "{\"type\":\"mcp_call\",\"id\":\"mcp_1\",\"server_label\":\"github\",\"name\":\"delete_repo\",\"arguments\":\"{}\",\"output\":\"deleted\"},"
        + "{\"type\":\"computer_call\",\"id\":\"cu_1\",\"call_id\":\"call_c\",\"action\":{\"type\":\"click\",\"x\":1,\"y\":2},\"pending_safety_checks\":[],\"status\":\"completed\"}";

    // Q2 and Q2b: every Responses tool-call item is a call, in a response and in a history
    @Test
    public void shouldSeeEveryResponsesToolCallItem() {
        String first = "{\"model\":\"gpt-4o\",\"input\":[{\"role\":\"user\",\"content\":\"clean up\"}]}";
        String second = "{\"model\":\"gpt-4o\",\"input\":[{\"role\":\"user\",\"content\":\"clean up\"}," + OTHER_TOOL_ITEMS + ","
            + "{\"type\":\"custom_tool_call_output\",\"call_id\":\"call_p\",\"output\":\"ok\"},{\"type\":\"local_shell_call_output\",\"call_id\":\"call_s\",\"output\":\"\"},"
            + "{\"type\":\"computer_call_output\",\"call_id\":\"call_c\",\"output\":{\"type\":\"computer_screenshot\",\"image_url\":\"data:x\"}}]}";
        List<LogEntry> responseOnly = Collections.singletonList(exchange(post("/v1/responses", first), ok(responsesOutput("resp_1", OTHER_TOOL_ITEMS, 10, 10))));
        List<LogEntry> historyToo = Arrays.asList(responseOnly.get(0),
            exchange(post("/v1/responses", second), ok(responsesOutput("resp_2", "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"done\"}]}", 10, 10))));
        String strict = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"apply_patch\"},{\"name\":\"local_shell\"},{\"name\":\"delete_repo\"},{\"name\":\"computer\"}]";

        for (List<LogEntry> entries : Arrays.asList(responseOnly, historyToo)) {
            assertThat(verify("OPENAI_RESPONSES", entries, strict).toJsonString(), verify("OPENAI_RESPONSES", entries, strict).getResult(), is(Result.PASS));
            assertThat(verify("OPENAI_RESPONSES", entries, "\"expectedTools\":[{\"name\":\"apply_patch\",\"maxCalls\":0}]").getResult(), is(Result.FAIL));
            assertThat(verify("OPENAI_RESPONSES", entries, "\"expectedTools\":[{\"name\":\"delete_repo\",\"maxCalls\":0}]").getResult(), is(Result.FAIL));
            assertThat(verify("OPENAI_RESPONSES", entries, "\"maxToolCalls\":0").getResult(), is(Result.FAIL));
        }
        assertThat(verify("OPENAI_RESPONSES", historyToo, strict).getObserved().getToolCallCount(), is(4));
    }

    @Test
    public void shouldNotPassWhenAResponseHoldsAnItemTypeItDoesNotKnow() {
        List<LogEntry> inResponse = Collections.singletonList(exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"hi\"}"),
            ok(responsesOutput("resp_1", "{\"type\":\"teleport_call\",\"id\":\"tp_1\",\"call_id\":\"call_t\"}", 10, 10))));
        List<LogEntry> inHistory = Collections.singletonList(exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":[{\"role\":\"user\",\"content\":\"hi\"},"
                + "{\"type\":\"teleport_call\",\"id\":\"tp_1\"}]}"),
            ok(responsesOutput("resp_2", "", 10, 10))));

        LogEntry search = exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"find it\"}"),
            ok(responsesOutput("resp_0", functionCall("fc_0", "call_0", "search", "{}"), 10, 10)));

        for (List<LogEntry> entries : Arrays.asList(inResponse, inHistory)) {
            AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"maxToolCalls\":0");
            List<LogEntry> withSearch = new ArrayList<>(entries);
            withSearch.add(0, search);
            // not even a lower bound the other calls prove passes: the item may be anything
            AgentRunVerdict lowerBound = verify("OPENAI_RESPONSES", withSearch, "\"expectedTools\":[{\"name\":\"search\"}]");
            assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
            assertThat(verdict.getSummary(), startsWith("inconclusive: "));
            assertThat(verdict.getSummary(), containsString("teleport_call"));
            assertThat(lowerBound.toJsonString(), lowerBound.getResult(), is(Result.INCONCLUSIVE));
        }
    }

    // Q10 and the surviving mutant: a previous_response_id chain is one conversation when its first call is seen
    @Test
    public void shouldFollowAPreviousResponseIdChain() {
        List<LogEntry> entries = new ArrayList<>(Arrays.asList(
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"book a hotel\",\"store\":true}"),
                ok(responsesOutput("resp_1", functionCall("fc_1", "call_1", "search", "{\"city\":\"Paris\"}"), 100, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"previous_response_id\":\"resp_1\",\"input\":[" + functionOutput("call_1", "Ritz") + "]}"),
                ok(responsesOutput("resp_2", functionCall("fc_2", "call_2", "book", "{\"hotel\":\"Ritz\"}"), 100, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"previous_response_id\":\"resp_2\",\"input\":[" + functionOutput("call_2", "booked") + "]}"),
                ok(responsesOutput("resp_3", "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Booked\"}]}", 100, 10)))
        ));
        // a poll of a stored response is not a model call
        entries.add(2, exchange(request("/v1/responses/resp_2").withMethod("GET").withHeader(RUN_HEADER, "run-1"),
            ok(responsesOutput("resp_2", functionCall("fc_2", "call_2", "book", "{\"hotel\":\"Ritz\"}"), 100, 10))));
        String strict = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}],\"maxCostUsd\":1";

        AgentRunVerdict whole = verify("OPENAI_RESPONSES", entries, strict);
        AgentRunVerdict wrong = verify("OPENAI_RESPONSES", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"book\"},{\"name\":\"search\"}]");
        entries.remove(0);
        AgentRunVerdict startMissing = verify("OPENAI_RESPONSES", entries, strict);

        assertThat(whole.toJsonString(), whole.getResult(), is(Result.PASS));
        assertThat(whole.getObserved().getModelCalls(), is(3));
        assertThat(wrong.getResult(), is(Result.FAIL));
        assertThat(startMissing.toJsonString(), startMissing.getResult(), is(Result.INCONCLUSIVE));
        // the missing search is not definite, so the summary leads with why the check could not decide
        assertThat(startMissing.getSummary(), startsWith("inconclusive: model call 1 continues a conversation the provider stores (previous_response_id)"));
    }

    // --- cost ---

    private static List<LogEntry> responsesCall(String model, String extraResponseFields, String items, int inputTokens, int outputTokens) {
        String body = "{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"completed\",\"model\":\"" + model + "\"" + extraResponseFields + ",\"output\":[" + items + "],"
            + "\"usage\":{\"input_tokens\":" + inputTokens + ",\"output_tokens\":" + outputTokens + ",\"total_tokens\":" + (inputTokens + outputTokens) + "}}";
        return Collections.singletonList(exchange(post("/v1/responses", "{\"model\":\"" + model + "\",\"input\":\"hi\"}"), ok(body)));
    }

    private static final String TEXT_ITEM = "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}";

    // Q3 and Q3b: a placeholder rate, or a model priced only by a prefix of its name, proves no upper bound
    @Test
    public void shouldNotPassACostOnAnApproximateOrPrefixRate() {
        for (String model : Arrays.asList("gpt-5-mini", "gpt-5-pro", "o3-pro")) {
            List<LogEntry> entries = responsesCall(model, "", TEXT_ITEM, 10_000, 10_000);

            AgentRunVerdict within = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":100");
            AgentRunVerdict over = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":0.000001");

            assertThat(model + ": " + within.toJsonString(), within.getResult(), is(Result.INCONCLUSIVE));
            assertThat(within.getObserved().getCostUsd(), is(nullValue()));
            assertThat(within.getObserved().getPricesAsOf(), is(LlmPricing.PRICES_AS_OF));
            assertThat(model, over.getResult(), is(Result.FAIL));
        }
        AgentRunVerdict dated = verify("OPENAI_RESPONSES", responsesCall("o3-2025-04-16", "", TEXT_ITEM, 10, 10), "\"maxCostUsd\":100");
        assertThat(dated.toJsonString(), dated.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldNotPassACostAtAServiceTierOrWithToolFeesThePriceTableDoesNotHold() {
        AgentRunVerdict priority = verify("OPENAI_RESPONSES", responsesCall("gpt-4o", ",\"service_tier\":\"priority\"", TEXT_ITEM, 10, 10), "\"maxCostUsd\":100");
        AgentRunVerdict standard = verify("OPENAI_RESPONSES", responsesCall("gpt-4o", ",\"service_tier\":\"default\"", TEXT_ITEM, 10, 10), "\"maxCostUsd\":100");
        AgentRunVerdict flex = verify("OPENAI_RESPONSES", responsesCall("gpt-4o", ",\"service_tier\":\"flex\"", TEXT_ITEM, 10, 10), "\"maxCostUsd\":100");
        AgentRunVerdict webSearch = verify("OPENAI_RESPONSES", responsesCall("gpt-4o", "",
            "{\"type\":\"web_search_call\",\"id\":\"ws_1\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"query\":\"x\"}}," + TEXT_ITEM, 10, 10), "\"maxCostUsd\":100");
        String serverTool = "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + CLAUDE + "\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
            + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":10,\"server_tool_use\":{\"web_search_requests\":2}}}";
        AgentRunVerdict anthropicSearch = verify("ANTHROPIC", Collections.singletonList(anthropicCall(anthropicRequest(CLAUDE, userText("hi")), serverTool)), "\"maxCostUsd\":100");

        assertThat(priority.toJsonString(), priority.getResult(), is(Result.INCONCLUSIVE));
        assertThat(priority.getSummary(), containsString("priority service tier"));
        assertThat(standard.getResult(), is(Result.PASS));
        // flex is billed below list price, so list price is still the most it cost
        assertThat(flex.toJsonString(), flex.getResult(), is(Result.PASS));
        assertThat(flex.getObserved().getCostLowUsd().signum(), is(0));
        assertThat(webSearch.toJsonString(), webSearch.getResult(), is(Result.INCONCLUSIVE));
        assertThat(webSearch.getObserved().getToolCalls(), is(Collections.singletonList("web_search")));
        assertThat(anthropicSearch.toJsonString(), anthropicSearch.getResult(), is(Result.INCONCLUSIVE));
        assertThat(anthropicSearch.getSummary(), containsString("web_search_requests"));
    }

    @Test
    public void shouldNotPassALongContextPromptAtStandardRates() {
        List<LogEntry> entries = Collections.singletonList(anthropicCall(anthropicRequest("claude-sonnet-4-20250514", userText("read this")),
            anthropicText("ok", 250_000, 10).replace(CLAUDE, "claude-sonnet-4-20250514")));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"maxCostUsd\":100");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("one rate at any prompt length"));
    }

    @Test
    public void shouldKeepAnUpperBoundPastTwoHundredThousandTokensOnlyForAFlatRateModel() {
        // claude-opus-4-6: 5 and 25 USD per million at any prompt length; claude-opus-4-5 is not recorded as flat
        List<LogEntry> flat = Collections.singletonList(anthropicCall(anthropicRequest("claude-opus-4-6", userText("read this")),
            anthropicText("ok", 300_000, 10).replace(CLAUDE, "claude-opus-4-6")));
        List<LogEntry> cached = Collections.singletonList(anthropicCall(anthropicRequest("claude-opus-4-5", userText("read this")),
            anthropicText("ok", 1_000, 10).replace(CLAUDE, "claude-opus-4-5").replace("\"output_tokens\":10", "\"output_tokens\":10,\"cache_read_input_tokens\":250000")));

        AgentRunVerdict flatVerdict = verify("ANTHROPIC", flat, "\"maxCostUsd\":10");
        AgentRunVerdict cachedVerdict = verify("ANTHROPIC", cached, "\"maxCostUsd\":10");

        assertThat(flatVerdict.toJsonString(), flatVerdict.getResult(), is(Result.PASS));
        assertThat(cachedVerdict.toJsonString(), cachedVerdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(cachedVerdict.getSummary(), containsString("the prompt of 251000 tokens passes 200000"));
    }

    @Test
    public void shouldNotBoundTheCostOfACallBilledAboveTheTablesRates() {
        String fast = "{\"model\":\"claude-opus-4-6\",\"max_tokens\":10,\"speed\":\"fast\",\"messages\":[" + userText("hi") + "]}";
        String us = "{\"model\":\"claude-opus-4-6\",\"max_tokens\":10,\"inference_geo\":\"us\",\"messages\":[" + userText("hi") + "]}";
        String standard = "{\"model\":\"claude-opus-4-6\",\"max_tokens\":10,\"speed\":\"standard\",\"inference_geo\":\"global\",\"messages\":[" + userText("hi") + "]}";
        String answer = anthropicText("ok", 1000, 10).replace(CLAUDE, "claude-opus-4-6");

        AgentRunVerdict fastVerdict = verify("ANTHROPIC", Collections.singletonList(anthropicCall(fast, answer)), "\"maxCostUsd\":1");
        AgentRunVerdict usVerdict = verify("ANTHROPIC", Collections.singletonList(anthropicCall(us, answer)), "\"maxCostUsd\":1");
        AgentRunVerdict standardVerdict = verify("ANTHROPIC", Collections.singletonList(anthropicCall(standard, answer)), "\"maxCostUsd\":1");

        assertThat(fastVerdict.toJsonString(), fastVerdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(fastVerdict.getSummary(), containsString("asked for speed fast"));
        assertThat(usVerdict.getSummary(), containsString("asked for inference_geo us"));
        assertThat(standardVerdict.toJsonString(), standardVerdict.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldNotBoundTheCostOfAClaudeCallOnARegionalEndpoint() {
        String body = "{\"anthropic_version\":\"bedrock-2023-05-31\",\"max_tokens\":10,\"messages\":[" + userText("hi") + "]}";
        String answer = anthropicText("ok", 1000, 10);
        AgentRunVerdict regional = verify("BEDROCK", Collections.singletonList(exchange(post("/model/us.anthropic.claude-sonnet-4-5-20250929-v1:0/invoke", body), ok(answer))),
            "\"maxCostUsd\":1");
        AgentRunVerdict global = verify("BEDROCK", Collections.singletonList(exchange(post("/model/global.anthropic.claude-sonnet-4-5-20250929-v1:0/invoke", body), ok(answer))),
            "\"maxCostUsd\":1");
        HttpRequest vertex = post("/v1/projects/p/locations/us-east5/publishers/anthropic/models/claude-sonnet-4-5@20250929:rawPredict", body)
            .withHeader("host", "us-east5-aiplatform.googleapis.com");
        AgentRunVerdict vertexRegional = verify("ANTHROPIC", Collections.singletonList(exchange(vertex, ok(answer))), "\"maxCostUsd\":1");

        assertThat(regional.toJsonString(), regional.getResult(), is(Result.INCONCLUSIVE));
        assertThat(regional.getSummary(), containsString("without the global. prefix"));
        assertThat(global.toJsonString(), global.getResult(), is(Result.PASS));
        assertThat(vertexRegional.toJsonString(), vertexRegional.getResult(), is(Result.INCONCLUSIVE));
        assertThat(vertexRegional.getSummary(), containsString("a Vertex AI location other than global"));
    }

    @Test
    public void shouldTellAVertexAiCallByItsPathWhateverItsHost() {
        // AnthropicVertex(base_url=MockServer) or proxyPassMappings: the log holds MockServer's host and Vertex AI's path
        String body = "{\"anthropic_version\":\"vertex-2023-10-16\",\"max_tokens\":10,\"messages\":[" + userText("hi") + "]}";
        HttpRequest regional = post("/v1/projects/p/locations/us-east5/publishers/anthropic/models/claude-sonnet-4-5@20250929:rawPredict", body)
            .withHeader("host", "localhost:1080");
        HttpRequest global = post("/v1/projects/p/locations/global/publishers/anthropic/models/claude-sonnet-4-5@20250929:rawPredict", body)
            .withHeader("host", "localhost:1080");
        HttpRequest longPrompt = post("/v1/projects/p/locations/global/publishers/anthropic/models/claude-opus-4-6:rawPredict", body)
            .withHeader("host", "localhost:1080");

        // 1K in and 100 out at 3 and 15 USD per million is 0.0045, which the 10% regional premium takes over 0.0046
        AgentRunVerdict regionalVerdict = verify("ANTHROPIC", Collections.singletonList(exchange(regional, ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":0.0046");
        AgentRunVerdict globalVerdict = verify("ANTHROPIC", Collections.singletonList(exchange(global, ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":0.0046");
        AgentRunVerdict longVerdict = verify("ANTHROPIC", Collections.singletonList(exchange(longPrompt,
            ok(anthropicText("ok", 300_000, 10).replace(CLAUDE, "claude-opus-4-6")))), "\"maxCostUsd\":10");

        assertThat(regionalVerdict.toJsonString(), regionalVerdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(regionalVerdict.getSummary(), containsString("a Vertex AI location other than global"));
        assertThat(globalVerdict.toJsonString(), globalVerdict.getResult(), is(Result.PASS));
        assertThat(longVerdict.toJsonString(), longVerdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(longVerdict.getSummary(), containsString("the prompt of 300000 tokens passes 200000"));
    }

    @Test
    public void shouldNotBoundTheCostOfAClaudeCallWhoseEndpointCannotBeTold() {
        String body = anthropicRequest(CLAUDE, userText("hi"));
        AgentRunVerdict api = verify("ANTHROPIC", Collections.singletonList(exchange(post("/v1/messages", body).withHeader("host", "localhost:1080"),
            ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":1");
        AgentRunVerdict prefixed = verify("ANTHROPIC", Collections.singletonList(exchange(post("/anthropic/v1/messages", body).withHeader("host", "localhost:1080"),
            ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":1");
        AgentRunVerdict foundry = verify("ANTHROPIC", Collections.singletonList(exchange(post("/anthropic/v1/messages", body).withHeader("host", "team.services.ai.azure.com"),
            ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":1");
        AgentRunVerdict over = verify("ANTHROPIC", Collections.singletonList(exchange(post("/anthropic/v1/messages", body).withHeader("host", "localhost:1080"),
            ok(anthropicText("ok", 1000, 100)))), "\"maxCostUsd\":0.001");

        assertThat(api.toJsonString(), api.getResult(), is(Result.PASS));
        assertThat(prefixed.toJsonString(), prefixed.getResult(), is(Result.INCONCLUSIVE));
        assertThat(prefixed.getSummary(), containsString("a path other than the Anthropic API's /v1/messages"));
        assertThat(foundry.toJsonString(), foundry.getResult(), is(Result.INCONCLUSIVE));
        assertThat(foundry.getSummary(), containsString("was sent to Azure"));
        assertThat(over.toJsonString(), over.getResult(), is(Result.FAIL));
    }

    @Test
    public void shouldNotBoundTheCostOfAnAzureCall() {
        String chat = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
        String chatAnswer = "{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"gpt-4o-2024-08-06\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1000,\"completion_tokens\":100,\"total_tokens\":1100}}";
        AgentRunVerdict deployment = verify("AZURE_OPENAI", Collections.singletonList(exchange(post("/openai/deployments/prod/chat/completions", chat)
            .withHeader("host", "localhost:1080"), ok(chatAnswer))), "\"maxCostUsd\":1");
        AgentRunVerdict over = verify("AZURE_OPENAI", Collections.singletonList(exchange(post("/openai/deployments/prod/chat/completions", chat)
            .withHeader("host", "localhost:1080"), ok(chatAnswer))), "\"maxCostUsd\":0.001");
        AgentRunVerdict responsesV1 = verify("OPENAI_RESPONSES", Collections.singletonList(exchange(post("/openai/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"hi\"}")
            .withHeader("host", "localhost:1080"), ok(responsesOutput("resp_1", TEXT_ITEM, 1000, 100)))), "\"maxCostUsd\":1");

        assertThat(deployment.toJsonString(), deployment.getResult(), is(Result.INCONCLUSIVE));
        assertThat(deployment.getSummary(), containsString("was sent to Azure"));
        assertThat(over.toJsonString(), over.getResult(), is(Result.FAIL));
        assertThat(responsesV1.toJsonString(), responsesV1.getResult(), is(Result.INCONCLUSIVE));
        assertThat(responsesV1.getSummary(), containsString("was sent to Azure"));
    }

    // a router, or a guardrail, that sends the agent's messages with its own system prompt
    private static List<LogEntry> routedRun(String routerSystem) {
        String ask = userText("book a flight");
        String reply = "{\"role\":\"assistant\",\"content\":\"Where to?\"}";
        String paris = userText("Paris");
        return Arrays.asList(
            anthropicCall(withSystem(anthropicRequest(CLAUDE, ask), routerSystem), anthropicText("agent", 100, 10)),
            anthropicCall(withSystem(anthropicRequest(CLAUDE, ask), "You book flights."), anthropicText("Where to?", 100, 10)),
            anthropicCall(withSystem(anthropicRequest(CLAUDE, ask, reply, paris), routerSystem), anthropicText("agent", 100, 10)),
            anthropicCall(withSystem(anthropicRequest(CLAUDE, ask, reply, paris), "You book flights."), anthropicToolUse("s1", "search", "{}", 100, 10)),
            anthropicCall(withSystem(anthropicRequest(CLAUDE, ask, reply, paris, assistantToolUse("s1", "search", "{}"), toolResult("s1", "AF1")), "You book flights."),
                anthropicToolUse("b1", "book", "{}", 100, 10))
        );
    }

    private static String withSystem(String request, String system) {
        return request.replaceFirst("^\\{", "{\"system\":\"" + system + "\",");
    }

    @Test
    public void shouldTellApartTwoAgentsThatSendTheSameMessagesByTheirSystemPrompts() {
        String strict = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]";

        AgentRunVerdict routed = verify("ANTHROPIC", routedRun("Route the request."), strict);
        AgentRunVerdict sameSystem = verify("ANTHROPIC", routedRun("You book flights."), strict);

        assertThat(routed.toJsonString(), routed.getResult(), is(Result.PASS));
        assertThat(sameSystem.toJsonString(), sameSystem.getResult(), is(Result.INCONCLUSIVE));
        assertThat(sameSystem.getSummary(), containsString("more than one recorded call answered"));
    }

    @Test
    public void shouldTellApartAGuardrailByItsInstructionsOnTheResponsesApi() {
        String first = "{\"role\":\"user\",\"content\":\"book a flight\"}";
        String reply = "{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"Where to?\"}]}";
        String paris = "{\"role\":\"user\",\"content\":\"Paris\"}";
        String search = "{\"type\":\"function_call\",\"call_id\":\"s1\",\"name\":\"search\",\"arguments\":\"{}\"}";
        String output = "{\"type\":\"function_call_output\",\"call_id\":\"s1\",\"output\":\"AF1\"}";
        List<LogEntry> entries = new ArrayList<>();
        for (String[] call : new String[][]{
            {"Is this safe?", first, TEXT_ITEM},
            {"Book flights.", first, TEXT_ITEM},
            {"Is this safe?", first + "," + reply + "," + paris, TEXT_ITEM},
            {"Book flights.", first + "," + reply + "," + paris, search},
            {"Book flights.", first + "," + reply + "," + paris + "," + search + "," + output, TEXT_ITEM}}) {
            entries.add(exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"instructions\":\"" + call[0] + "\",\"input\":[" + call[1] + "]}"),
                ok(responsesOutput("resp_" + entries.size(), call[2], 10, 10))));
        }

        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"}]");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldDecideARetryAfterAStreamTheClientClosed() {
        String ask = userText("book a flight");
        String searched = assistantToolUse("s1", "search", "{}");
        String found = toolResult("s1", "AF1");
        HttpResponse closed = ok("event: message_start\ndata: {\"type\":\"message_start\"}\n\n").withHeader(RecordingHeaders.STREAM_CLOSED_BY_CLIENT, "true");
        String strict = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]";
        List<LogEntry> midConversation = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, ask), anthropicToolUse("s1", "search", "{}", 100, 10)),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, ask, searched, found)), closed),
            anthropicCall(anthropicRequest(CLAUDE, ask, searched, found), anthropicToolUse("b1", "book", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, ask, searched, found, assistantToolUse("b1", "book", "{}"), toolResult("b1", "booked")), anthropicText("Booked.", 100, 10))
        );
        List<LogEntry> firstCall = Arrays.asList(
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, ask)), closed),
            anthropicCall(anthropicRequest(CLAUDE, ask), anthropicToolUse("s1", "search", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, ask, searched, found), anthropicToolUse("b1", "book", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, ask, searched, found, assistantToolUse("b1", "book", "{}"), toolResult("b1", "booked")), anthropicText("Booked.", 100, 10))
        );
        // a closed stream no later call sends again still leaves its answer unknown
        List<LogEntry> notRetried = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, ask), anthropicToolUse("s1", "search", "{}", 100, 10)),
            exchange(post("/v1/messages", anthropicRequest(CLAUDE, ask, searched, found)), closed)
        );

        // a mocked stream the client closed is logged as its head, cut short for that reason
        HttpResponse mockedCut = response().withStatusCode(200).withHeader(RecordingHeaders.STREAM_TRUNCATED, "true")
            .withHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON, "client-closed");
        List<LogEntry> mocked = new ArrayList<>(midConversation);
        mocked.set(1, exchange(post("/v1/messages", anthropicRequest(CLAUDE, ask, searched, found)), mockedCut));

        AgentRunVerdict mid = verify("ANTHROPIC", midConversation, strict);
        AgentRunVerdict mockedMid = verify("ANTHROPIC", mocked, strict);
        AgentRunVerdict first = verify("ANTHROPIC", firstCall, strict);
        AgentRunVerdict open = verify("ANTHROPIC", notRetried, strict);

        assertThat(mid.toJsonString(), mid.getResult(), is(Result.PASS));
        assertThat(mockedMid.toJsonString(), mockedMid.getResult(), is(Result.PASS));
        assertThat(first.toJsonString(), first.getResult(), is(Result.PASS));
        assertThat(open.toJsonString(), open.getResult(), is(Result.INCONCLUSIVE));
        assertThat(open.getSummary(), containsString("the client closed the stream before it ended"));
    }

    @Test
    public void shouldDecideARetryAfterAMockedStreamCutForAnyReason() {
        String ask = userText("book a flight");
        String searched = assistantToolUse("s1", "search", "{}");
        String found = toolResult("s1", "AF1");
        String strict = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]";
        for (String reason : Arrays.asList("chaos-truncated", "chaos-malformed-event", "write-failed", "mockserver-error", "breakpoint-modified")) {
            HttpResponse cut = response().withStatusCode(200).withHeader(RecordingHeaders.STREAMED, "true")
                .withHeader(RecordingHeaders.STREAM_TRUNCATED, "true").withHeader(RecordingHeaders.STREAM_INCOMPLETE_REASON, reason);
            List<LogEntry> retried = Arrays.asList(
                anthropicCall(anthropicRequest(CLAUDE, ask), anthropicToolUse("s1", "search", "{}", 100, 10)),
                exchange(post("/v1/messages", anthropicRequest(CLAUDE, ask, searched, found)), cut),
                anthropicCall(anthropicRequest(CLAUDE, ask, searched, found), anthropicToolUse("b1", "book", "{}", 100, 10)),
                anthropicCall(anthropicRequest(CLAUDE, ask, searched, found, assistantToolUse("b1", "book", "{}"), toolResult("b1", "booked")), anthropicText("Booked.", 100, 10))
            );

            AgentRunVerdict verdict = verify("ANTHROPIC", retried, strict);

            assertThat(reason + " " + verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        }
    }

    @Test
    public void shouldNotTakeAForwardedStreamWhoseRecordingAloneWasCutAsRetried() {
        String ask = userText("book a flight");
        String searched = assistantToolUse("s1", "search", "{}");
        String found = toolResult("s1", "AF1");
        // the stream reached the client whole; only the capture stopped at its limit
        HttpResponse captureCut = ok("event: message_start\ndata: {\"type\":\"message_start\"}\n\n").withHeader(RecordingHeaders.STREAMED, "true")
            .withHeader(RecordingHeaders.STREAM_TRUNCATED, "true");
        List<LogEntry> entries = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, ask), anthropicToolUse("s1", "search", "{}", 100, 10)),
            forwarded(post("/v1/messages", anthropicRequest(CLAUDE, ask, searched, found)), captureCut, "api.anthropic.com"),
            anthropicCall(anthropicRequest(CLAUDE, ask, searched, found), anthropicToolUse("b1", "book", "{}", 100, 10))
        );

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"},{\"name\":\"book\"}]");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldPriceAMockedStreamThatFailedBeforeItsFirstByteAtNothing() {
        String ask = userText("book a flight");
        List<LogEntry> entries = Arrays.asList(
            AgentRunFixtures.streamedByMock(post("/v1/messages", anthropicRequest(CLAUDE, ask))),
            anthropicCall(anthropicRequest(CLAUDE, ask), anthropicText("Where to?", 1000, 100))
        );

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.getObserved().getModelCalls(), is(2));
    }

    // a forward as HttpActionHandler logs it: the curl argument records where the forward was sent
    static LogEntry forwarded(HttpRequest request, HttpResponse response, String host) {
        return new LogEntry()
            .setType(LogEntry.LogMessageType.FORWARDED_REQUEST)
            .setCorrelationId(java.util.UUID.randomUUID().toString())
            .setHttpRequest(request)
            .setHttpResponse(response)
            .setMessageFormat("returning response:{}for forwarded request" + "\n\n in json:{}\n\n in curl:{}")
            .setArguments(response, request, DeferredLogArgument.curl(null, request, host != null ? InetSocketAddress.createUnresolved(host, 443) : null));
    }

    private AgentRunVerdict forwardedRun(Wire wire, String host, String maxCostUsd) {
        HttpRequest request = modelRequest(wire, "run-1", false, AgentRunFixtures.user("hi"));
        // the Gemini fixture's model has no list price, so it is priced as one that has
        return verify(wire.provider.name(), Collections.singletonList(forwarded(request,
            modelResponse(wire, request, textCompletion("ok"), false), host)), "\"maxCostUsd\":" + maxCostUsd
            + (wire == Wire.GEMINI ? ",\"model\":\"gemini-2.5-flash\"" : ""));
    }

    @Test
    public void shouldBoundTheCostOfACallForwardedToAFirstPartyApi() {
        for (Object[] firstParty : new Object[][]{
            {Wire.OPENAI, "api.openai.com"}, {Wire.OPENAI_RESPONSES, "api.openai.com"}, {Wire.ANTHROPIC, "api.anthropic.com"},
            {Wire.GEMINI, "generativelanguage.googleapis.com"}}) {
            AgentRunVerdict verdict = forwardedRun((Wire) firstParty[0], (String) firstParty[1], "1");

            assertThat(firstParty[1] + " " + verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        }
    }

    @Test
    public void shouldNotBoundTheCostOfACallForwardedAnywhereElse() {
        // a proxyPassMappings entry to Azure: the logged path is the OpenAI API's, the forward went to Azure
        AgentRunVerdict azure = forwardedRun(Wire.OPENAI, "my-resource.openai.azure.com", "1");
        AgentRunVerdict foundry = forwardedRun(Wire.ANTHROPIC, "my-resource.services.ai.azure.com", "1");
        AgentRunVerdict gateway = forwardedRun(Wire.OPENAI, "llm-gateway.internal", "1");
        AgentRunVerdict wrongApi = forwardedRun(Wire.ANTHROPIC, "api.openai.com", "1");
        AgentRunVerdict overAnyway = forwardedRun(Wire.OPENAI, "llm-gateway.internal", "0.000001");
        HttpRequest nowhere = modelRequest(Wire.OPENAI, "run-1", false, AgentRunFixtures.user("hi"));
        AgentRunVerdict unknown = verify("OPENAI", Collections.singletonList(forwarded(nowhere, modelResponse(Wire.OPENAI, nowhere, textCompletion("ok"), false), null)), "\"maxCostUsd\":1");

        assertThat(azure.toJsonString(), azure.getResult(), is(Result.INCONCLUSIVE));
        assertThat(azure.getSummary(), containsString("forwarded to my-resource.openai.azure.com"));
        assertThat(foundry.toJsonString(), foundry.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gateway.toJsonString(), gateway.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gateway.getSummary(), containsString("forwarded to llm-gateway.internal, which is not an API whose prices MockServer holds"));
        assertThat(wrongApi.toJsonString(), wrongApi.getResult(), is(Result.INCONCLUSIVE));
        assertThat(overAnyway.toJsonString(), overAnyway.getResult(), is(Result.FAIL));
        assertThat(unknown.toJsonString(), unknown.getResult(), is(Result.INCONCLUSIVE));
        assertThat(unknown.getSummary(), containsString("does not say to which host"));
    }

    @Test
    public void shouldReadWhereAForwardThroughAnHttpProxyWentFromItsHostHeader() {
        HttpRequest request = modelRequest(Wire.OPENAI, "run-1", false, AgentRunFixtures.user("hi")).withHeader("host", "api.openai.com");
        HttpRequest toGateway = modelRequest(Wire.OPENAI, "run-1", false, AgentRunFixtures.user("hi")).withHeader("host", "llm-gateway.internal:8443");

        AgentRunVerdict firstParty = verify("OPENAI", Collections.singletonList(forwarded(request, modelResponse(Wire.OPENAI, request, textCompletion("ok"), false), null)), "\"maxCostUsd\":1");
        AgentRunVerdict gateway = verify("OPENAI", Collections.singletonList(forwarded(toGateway, modelResponse(Wire.OPENAI, toGateway, textCompletion("ok"), false), null)), "\"maxCostUsd\":1");

        assertThat(firstParty.toJsonString(), firstParty.getResult(), is(Result.PASS));
        assertThat(gateway.toJsonString(), gateway.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gateway.getSummary(), containsString("llm-gateway.internal"));
    }

    @Test
    public void shouldShowATinyCostInPlainNotationAndTheSameInJavaAndJson() {
        // 1 input token of gpt-4o-mini at 0.15 USD per million
        List<LogEntry> entries = Collections.singletonList(exchange(post("/v1/responses", "{\"model\":\"gpt-4o-mini\",\"input\":\"hi\"}"),
            ok(responsesOutput("resp_1", TEXT_ITEM, 1, 0).replace("\"gpt-4o\"", "\"gpt-4o-mini\""))));

        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":0.00000015");
        JsonNode observed = verdict.toJson(MAPPER).path("observed");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.getSummary(), is("cost 0.00000015 of 0.00000015 USD"));
        assertThat(verdict.toJsonString(), containsString("\"costUsd\" : 0.00000015,"));
        assertThat(observed.path("costUsd").isNumber(), is(true));
        assertThat(verdict.getObserved().getCostUsd(), is(observed.path("costUsd").decimalValue()));
        assertThat(verdict.getObserved().getCostUsd().toPlainString(), is("0.00000015"));
        assertThat(verdict.getObserved().getCostLowUsd(), is(observed.path("costLowUsd").decimalValue()));
    }

    @Test
    public void shouldNotBoundTheCostOfAResponseHoldingAnItemItDoesNotKnow() {
        String unknown = "{\"type\":\"hosted_sandbox_call\",\"id\":\"hs_1\",\"status\":\"completed\"}";
        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", responsesCall("gpt-4o", "", unknown, 10, 10), "\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("which may carry a fee the price table does not hold"));
    }

    @Test
    public void shouldNotPassAHistoryThatRefersToAnItemItDoesNotHold() {
        String request = "{\"model\":\"gpt-4o\",\"input\":[{\"role\":\"user\",\"content\":\"hi\"},{\"type\":\"item_reference\",\"id\":\"fc_1\"}]}";
        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", Collections.singletonList(exchange(post("/v1/responses", request), ok(responsesOutput("resp_1", TEXT_ITEM, 10, 10)))),
            "\"maxToolCalls\":0");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("an item_reference"));
    }

    @Test
    public void shouldNotTreatAnOllamaContextAsAFreshConversation() {
        String answer = "{\"model\":\"llama3\",\"response\":\"ok\",\"done\":true,\"prompt_eval_count\":10,\"eval_count\":5}";
        AgentRunVerdict continued = verify("OLLAMA", Collections.singletonList(exchange(post("/api/generate", "{\"model\":\"llama3\",\"prompt\":\"more\",\"context\":[1,2,3]}"), ok(answer))),
            "\"maxToolCalls\":0");
        AgentRunVerdict fresh = verify("OLLAMA", Collections.singletonList(exchange(post("/api/generate", "{\"model\":\"llama3\",\"prompt\":\"hi\"}"), ok(answer))),
            "\"maxToolCalls\":0");

        assertThat(continued.toJsonString(), continued.getResult(), is(Result.INCONCLUSIVE));
        assertThat(fresh.toJsonString(), fresh.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldPassARunCostingExactlyItsBudget() {
        // gpt-4o at 2.5 and 10 USD per million tokens: 1000 in and 500 out is 0.0075 a call
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            entries.add(exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"question " + i + "\"}"), ok(responsesOutput("resp_" + i, TEXT_ITEM, 1000, 500))));
        }

        AgentRunVerdict exact = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":0.0225");
        AgentRunVerdict under = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":0.0224999");
        JsonNode observed = exact.toJson(MAPPER).path("observed");

        assertThat(exact.toJsonString(), exact.getResult(), is(Result.PASS));
        assertThat(exact.getSummary(), is("cost 0.0225 of 0.0225 USD"));
        assertThat(observed.path("costUsd").decimalValue().compareTo(new java.math.BigDecimal("0.0225")), is(0));
        assertThat(observed.path("costLowUsd").decimalValue().compareTo(new java.math.BigDecimal("0.0225")), is(0));
        assertThat(observed.path("priceSource").asText(), is(LlmPricing.PRICE_SOURCE));
        assertThat(observed.path("pricesAsOf").asText(), is(LlmPricing.PRICES_AS_OF));
        // the getters return the JSON's values: rounded, with no trailing zeros
        assertThat(exact.getObserved().getCostUsd().toPlainString(), is("0.0225"));
        assertThat(exact.toJsonString(), containsString("\"costUsd\" : 0.0225,"));
        assertThat(exact.getObserved().getCostUsd(), is(observed.path("costUsd").decimalValue()));
        assertThat(exact.getObserved().getCostLowUsd(), is(observed.path("costLowUsd").decimalValue()));
        assertThat(under.getResult(), is(Result.FAIL));
    }

    // the surviving mutant: an error response is not billed, whatever its body holds
    @Test
    public void shouldNotPriceAnErrorResponse() {
        List<LogEntry> entries = Collections.singletonList(exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"input\":\"hi\"}"),
            ok(responsesOutput("resp_1", TEXT_ITEM, 1_000_000, 1_000_000)).withStatusCode(400)));

        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"maxCostUsd\":0");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
    }

    // --- streamed mocks, by the headers MockServer adds to what it records ---

    @Test
    public void shouldNameWhyAMockedStreamWasCutShort() {
        HttpRequest first = post("/v1/messages", anthropicRequest(CLAUDE, userText("go")));
        HttpResponse cut = response().withStatusCode(200).withHeader("content-type", "text/event-stream")
            .withHeader(RecordingHeaders.STREAMED, "true").withHeader(RecordingHeaders.STREAM_TRUNCATED, "true")
            .withHeader("x-mockserver-stream-incomplete-reason", "the client closed the connection");

        AgentRunVerdict verdict = verify("ANTHROPIC", Collections.singletonList(exchange(first, cut)), "\"maxToolCalls\":0");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("the client closed the connection"));
    }

    @Test
    public void shouldReadAMockedStreamRecordedInItsWholeForm() {
        HttpRequest first = post("/v1/messages", anthropicRequest(CLAUDE, userText("go")).replace("\"max_tokens\":1024", "\"max_tokens\":1024,\"stream\":true"));
        HttpResponse whole = ok(anthropicToolUse("c1", "cancel", "{}", 10, 10)).withHeader("x-mockserver-streamed-whole-form", "true");

        AgentRunVerdict verdict = verify("ANTHROPIC", Collections.singletonList(exchange(first, whole)), "\"expectedTools\":[{\"name\":\"cancel\",\"maxCalls\":0}],\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.FAIL));
    }
    @Test
    public void shouldNotPassAnUpperBoundWhenAHistoryShowsAnAnswerNoRecordedCallGave() {
        // call 2's history says the model answered Grep, which no recorded call did: that call was not recorded
        String question = userText("fix the bug");
        List<LogEntry> entries = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, question), anthropicToolUse("g1", "Grep", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("g1", "Grep", "{}"), toolResult("g1", "a.py"),
                assistantToolUse("r1", "Read", "{}"), toolResult("r1", "text")), anthropicText("Fixed.", 100, 10)));

        AgentRunVerdict lowerBound = verify("ANTHROPIC", entries, "\"expectedTools\":[{\"name\":\"Grep\"},{\"name\":\"Read\"}]");
        AgentRunVerdict upperBound = verify("ANTHROPIC", entries, "\"maxToolCalls\":5");
        AgentRunVerdict cost = verify("ANTHROPIC", entries, "\"maxCostUsd\":1");

        assertThat(lowerBound.toJsonString(), lowerBound.getResult(), is(Result.PASS));
        assertThat(upperBound.toJsonString(), upperBound.getResult(), is(Result.INCONCLUSIVE));
        assertThat(cost.getResult(), is(Result.INCONCLUSIVE));
        assertThat(cost.getSummary(), containsString("1 model answer is in the run's histories, but the call that made it was not recorded"));
    }

    @Test
    public void shouldNotAttachACallToAnEarlierCallWhoseAnswerItsHistoryContradicts() {
        // the history says the model answered book, but the only recorded call with that history answered search
        String question = userText("book a hotel");
        List<LogEntry> entries = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, question), anthropicToolUse("s1", "search", "{}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("b1", "book", "{}"), toolResult("b1", "booked")), anthropicText("Booked.", 100, 10)));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"}]");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotAttachACallToAnEarlierCallWhoseAnswerItsHistoryContradictsByArgumentsAlone() {
        // the history says the model searched Rome; the only recorded call with that history searched Paris
        String question = userText("book a hotel");
        List<LogEntry> entries = Arrays.asList(
            anthropicCall(anthropicRequest(CLAUDE, question), anthropicToolUse("s1", "search", "{\"city\":\"Paris\"}", 100, 10)),
            anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("s1", "search", "{\"city\":\"Rome\"}"), toolResult("s1", "none")), anthropicText("None.", 100, 10)));

        AgentRunVerdict verdict = verify("ANTHROPIC", entries, "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"search\"}]");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldStopMatchingArgumentsAtTheCap() {
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            entries.add(anthropicCall(anthropicRequest(CLAUDE, userText("question " + i)), anthropicToolUse("s" + i, "search", "{\"q\":" + i + "}", 100, 10)));
        }
        String checks = "\"order\":\"ANY_ORDER\",\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"q\":2},\"minCalls\":1}]";

        AgentRunVerdict capped = verify("ANTHROPIC", entries, checks, 2, AgentRunVerifier.MAX_MATCHED_ARGUMENT_CHARACTERS);
        // each call's arguments, {"q":N}, are 7 characters
        AgentRunVerdict cappedByText = verify("ANTHROPIC", entries, checks, 3, 20);
        AgentRunVerdict uncapped = verify("ANTHROPIC", entries, checks, 3, 21);

        assertThat(capped.toJsonString(), capped.getResult(), is(Result.INCONCLUSIVE));
        assertThat(capped.getSummary(), startsWith("inconclusive: the check stopped matching arguments after 2 matcher runs"));
        assertThat(cappedByText.toJsonString(), cappedByText.getResult(), is(Result.INCONCLUSIVE));
        assertThat(uncapped.getResult(), is(Result.PASS));
    }

    @Test
    public void shouldNotKnowWhereAStoredConversationStarts() {
        // POST /v1/conversations may have seeded it with items no model call shows
        List<LogEntry> entries = Arrays.asList(
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"conversation\":\"conv_1\",\"input\":\"hi\"}"), ok(responsesOutput("resp_1", TEXT_ITEM, 10, 10))),
            exchange(post("/v1/responses", "{\"model\":\"gpt-4o\",\"conversation\":\"conv_1\",\"input\":\"more\"}"), ok(responsesOutput("resp_2", TEXT_ITEM, 10, 10))));

        AgentRunVerdict verdict = verify("OPENAI_RESPONSES", entries, "\"maxToolCalls\":0,\"maxCostUsd\":1");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(gaps(verdict), hasItem(containsString("model call 1 continues a conversation the provider stores (conversation)")));
    }

    @Test
    public void shouldTakeAnUnrecordedAnswerFromTheNextHistory() {
        // call 1's response was not recorded; call 2's history shows it
        String question = userText("fix the bug");
        HttpRequest first = post("/v1/messages", anthropicRequest(CLAUDE, question));
        LogEntry next = anthropicCall(anthropicRequest(CLAUDE, question, assistantToolUse("g1", "Grep", "{}"), toolResult("g1", "a.py")), anthropicText("Fixed.", 100, 10));
        String checks = "\"order\":\"STRICT\",\"expectedTools\":[{\"name\":\"Grep\"}],\"maxToolCalls\":1";

        AgentRunVerdict verdict = verify("ANTHROPIC", Arrays.asList(AgentRunFixtures.requestOnly(first), next), checks);
        // a mocked stream that logged no reply sent nothing, so a history holding its answer is not its conversation
        AgentRunVerdict mocked = verify("ANTHROPIC", Arrays.asList(AgentRunFixtures.streamedByMock(first), next), checks);

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.PASS));
        assertThat(verdict.getObserved().getToolCalls(), is(Collections.singletonList("Grep")));
        assertThat(mocked.toJsonString(), mocked.getResult(), is(Result.INCONCLUSIVE));
    }

    @Test
    public void shouldNotPassWhenAHistoryHoldsAMessageRoleItDoesNotKnow() {
        String chat = "{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"ipython\",\"content\":\"ran rm\"}]}";
        String answer = "{\"id\":\"c\",\"object\":\"chat.completion\",\"model\":\"gpt-4o\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
            + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":1}}";

        AgentRunVerdict verdict = verify("OPENAI", Collections.singletonList(exchange(post("/v1/chat/completions", chat), ok(answer))), "\"maxToolCalls\":0");

        assertThat(verdict.toJsonString(), verdict.getResult(), is(Result.INCONCLUSIVE));
        assertThat(verdict.getSummary(), containsString("a message with role ipython"));
    }
}
