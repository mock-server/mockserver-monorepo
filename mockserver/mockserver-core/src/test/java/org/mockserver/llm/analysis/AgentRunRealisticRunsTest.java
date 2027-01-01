package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.llm.analysis.AgentRunFixtures.RUN_HEADER;
import static org.mockserver.llm.analysis.AgentRunFixtures.exchange;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Runs shaped as real agent frameworks send them (the OpenAI Agents SDK, LangGraph, the Claude Agent SDK, a plain
 * loop), each whole and streamed, where the recorded evidence decides every check as PASS or FAIL.
 */
public class AgentRunRealisticRunsTest {

    private static final ObjectMapper MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final AgentRunVerifier.Loss NO_LOSS = new AgentRunVerifier.Loss(0, 0);

    private final List<MockServerEventLog> eventLogs = new ArrayList<>();

    @After
    public void stopEventLogs() {
        eventLogs.forEach(MockServerEventLog::stop);
    }

    /**
     * What a model call answered: tool calls, or text.
     */
    private static final class Reply {
        final List<String[]> calls = new ArrayList<>();
        String text;
        int inputTokens = 1000;
        int outputTokens = 100;
        int cacheRead;
        int cacheWrite;

        Reply call(String id, String name, String arguments) {
            calls.add(new String[]{id, name, arguments});
            return this;
        }

        Reply text(String text) {
            this.text = text;
            return this;
        }

        Reply cache(int read, int write) {
            this.cacheRead = read;
            this.cacheWrite = write;
            return this;
        }
    }

    private static Reply reply() {
        return new Reply();
    }

    private static final class Run {
        final String name;
        final String provider;
        final List<LogEntry> entries;
        final List<String> tools;

        Run(String name, String provider, List<LogEntry> entries, List<String> tools) {
            this.name = name;
            this.provider = provider;
            this.entries = entries;
            this.tools = tools;
        }
    }

    private static HttpRequest post(String path, ObjectNode body) {
        return request(path).withMethod("POST").withHeader("content-type", "application/json").withHeader(RUN_HEADER, "run-1").withBody(body.toString());
    }

    private static HttpResponse json(Object body) {
        return response().withStatusCode(200).withHeader("content-type", "application/json").withBody(body.toString());
    }

    private static HttpResponse sse(List<String[]> events) {
        StringBuilder body = new StringBuilder();
        for (String[] event : events) {
            if (event[0] != null) {
                body.append("event: ").append(event[0]).append('\n');
            }
            body.append("data: ").append(event[1]).append("\n\n");
        }
        return response().withStatusCode(200).withHeader("content-type", "text/event-stream").withBody(body.toString());
    }

    private static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    // --- the OpenAI Agents SDK, on the Responses API ---

    private static ArrayNode responsesItems(String prefix, Reply reply) {
        ArrayNode output = MAPPER.createArrayNode();
        output.addObject().put("type", "reasoning").put("id", "rs_" + prefix).put("encrypted_content", "gAAAA" + prefix).putArray("summary");
        for (String[] call : reply.calls) {
            output.addObject().put("type", "function_call").put("id", "fc_" + call[0]).put("call_id", "call_" + call[0])
                .put("name", call[1]).put("arguments", call[2]).put("status", "completed");
        }
        if (reply.text != null) {
            ObjectNode message = output.addObject().put("type", "message").put("id", "msg_" + prefix).put("role", "assistant").put("status", "completed");
            message.putArray("content").addObject().put("type", "output_text").put("text", reply.text).putArray("annotations");
        }
        return output;
    }

    private static ObjectNode responsesBody(String id, Reply reply, ArrayNode output) {
        ObjectNode response = object().put("id", id).put("object", "response").put("status", "completed").put("model", "o4-mini-2025-04-16").put("service_tier", "default");
        response.set("output", output);
        response.putObject("usage").put("input_tokens", reply.inputTokens).put("output_tokens", reply.outputTokens).put("total_tokens", reply.inputTokens + reply.outputTokens)
            .putObject("output_tokens_details").put("reasoning_tokens", 20);
        return response;
    }

    private static List<LogEntry> agentsSdk(boolean stream) {
        List<Reply> replies = Arrays.asList(
            reply().call("a1", "search_hotels", "{\"city\":\"Paris\"}"),
            reply().call("a2", "book_hotel", "{\"hotel\":\"Ritz\",\"nights\":2}"),
            reply().text("Booked the Ritz."));
        ArrayNode input = MAPPER.createArrayNode();
        input.addObject().put("role", "user").put("content", "Book a hotel in Paris");
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i < replies.size(); i++) {
            Reply reply = replies.get(i);
            ObjectNode request = object().put("model", "o4-mini").put("instructions", "You are a travel agent.").put("store", false).put("stream", stream);
            request.putArray("include").add("reasoning.encrypted_content");
            request.putArray("tools").addObject().put("type", "function").put("name", "search_hotels").put("strict", true);
            request.set("input", input.deepCopy());
            ArrayNode output = responsesItems(String.valueOf(i), reply);
            ObjectNode whole = responsesBody("resp_" + i, reply, output);
            HttpResponse response;
            if (stream) {
                List<String[]> events = new ArrayList<>();
                ObjectNode created = whole.deepCopy().put("status", "in_progress");
                created.putArray("output");
                created.remove("usage");
                events.add(new String[]{"response.created", object().put("type", "response.created").set("response", created).toString()});
                for (int item = 0; item < output.size(); item++) {
                    events.add(new String[]{"response.output_item.done", object().put("type", "response.output_item.done").put("output_index", item).set("item", output.get(item)).toString()});
                }
                events.add(new String[]{"response.completed", object().put("type", "response.completed").set("response", whole).toString()});
                response = sse(events);
            } else {
                response = json(whole);
            }
            entries.add(exchange(post("/v1/responses", request), response));
            // the SDK sends the reasoning and calls back with their outputs
            for (int item = 0; item < output.size(); item++) {
                if (!"message".equals(output.get(item).path("type").asText())) {
                    input.add(output.get(item).deepCopy());
                }
            }
            for (String[] call : reply.calls) {
                input.addObject().put("type", "function_call_output").put("call_id", "call_" + call[0]).put("output", "ok");
            }
        }
        return entries;
    }

    // --- LangGraph, on OpenAI chat completions, with a retried rate limit ---

    private static List<LogEntry> langGraph(boolean stream) {
        List<Reply> replies = Arrays.asList(
            reply().call("call_s", "search", "{\"query\": \"Paris hotels\"}"),
            reply().call("call_b", "book", "{\"hotel\": \"Ritz\"}").call("call_e", "email", "{\"to\": \"me\"}"),
            reply().text("Done."));
        ArrayNode messages = MAPPER.createArrayNode();
        messages.addObject().put("role", "system").put("content", "You are helpful.");
        messages.addObject().put("role", "user").put("content", "Book a hotel in Paris and email me");
        List<LogEntry> entries = new ArrayList<>();
        for (int i = 0; i < replies.size(); i++) {
            Reply reply = replies.get(i);
            ObjectNode request = object().put("model", "gpt-4o").put("temperature", 0).put("stream", stream);
            if (stream) {
                request.putObject("stream_options").put("include_usage", true);
            }
            request.set("messages", messages.deepCopy());
            if (i == 0) {
                // the first attempt is rate limited, and LangGraph sends it again
                entries.add(exchange(post("/v1/chat/completions", request), response().withStatusCode(429).withHeader("content-type", "application/json")
                    .withBody("{\"error\":{\"message\":\"Rate limit reached\",\"type\":\"requests\",\"code\":\"rate_limit_exceeded\"}}")));
            }
            ArrayNode toolCalls = MAPPER.createArrayNode();
            for (String[] call : reply.calls) {
                ObjectNode toolCall = toolCalls.addObject().put("id", call[0]).put("type", "function");
                toolCall.putObject("function").put("name", call[1]).put("arguments", call[2].replace(": ", ":"));
            }
            HttpResponse response;
            if (stream) {
                List<String[]> events = new ArrayList<>();
                for (int c = 0; c < toolCalls.size(); c++) {
                    String arguments = toolCalls.get(c).path("function").path("arguments").asText();
                    int half = arguments.length() / 2;
                    ObjectNode first = object().put("index", c).put("id", toolCalls.get(c).path("id").asText()).put("type", "function");
                    first.putObject("function").put("name", toolCalls.get(c).path("function").path("name").asText()).put("arguments", arguments.substring(0, half));
                    ObjectNode rest = object().put("index", c);
                    rest.putObject("function").put("arguments", arguments.substring(half));
                    events.add(new String[]{null, chatChunk(MAPPER.createArrayNode().add(first), null, null).toString()});
                    events.add(new String[]{null, chatChunk(MAPPER.createArrayNode().add(rest), null, null).toString()});
                }
                if (reply.text != null) {
                    events.add(new String[]{null, chatChunk(null, reply.text, null).toString()});
                }
                events.add(new String[]{null, chatChunk(null, null, reply.calls.isEmpty() ? "stop" : "tool_calls").toString()});
                ObjectNode usage = object().put("id", "chatcmpl-" + i).put("object", "chat.completion.chunk").put("model", "gpt-4o-2024-08-06");
                usage.putArray("choices");
                usage.putObject("usage").put("prompt_tokens", reply.inputTokens).put("completion_tokens", reply.outputTokens).put("total_tokens", reply.inputTokens + reply.outputTokens);
                events.add(new String[]{null, usage.toString()});
                events.add(new String[]{null, "[DONE]"});
                response = sse(events);
            } else {
                ObjectNode body = object().put("id", "chatcmpl-" + i).put("object", "chat.completion").put("model", "gpt-4o-2024-08-06").put("service_tier", "default");
                ObjectNode choice = body.putArray("choices").addObject().put("index", 0).put("finish_reason", reply.calls.isEmpty() ? "stop" : "tool_calls");
                ObjectNode message = choice.putObject("message").put("role", "assistant");
                if (reply.text != null) {
                    message.put("content", reply.text);
                } else {
                    message.putNull("content");
                    message.set("tool_calls", toolCalls);
                }
                body.putObject("usage").put("prompt_tokens", reply.inputTokens).put("completion_tokens", reply.outputTokens).put("total_tokens", reply.inputTokens + reply.outputTokens);
                response = json(body);
            }
            entries.add(exchange(post("/v1/chat/completions", request), response));
            // LangGraph writes arguments back with its own spacing
            ObjectNode assistant = messages.addObject().put("role", "assistant").put("content", "");
            ArrayNode history = assistant.putArray("tool_calls");
            for (String[] call : reply.calls) {
                history.addObject().put("id", call[0]).put("type", "function").putObject("function").put("name", call[1]).put("arguments", call[2]);
            }
            for (String[] call : reply.calls) {
                messages.addObject().put("role", "tool").put("tool_call_id", call[0]).put("content", "ok");
            }
        }
        return entries;
    }

    private static ObjectNode chatChunk(ArrayNode toolCalls, String text, String finishReason) {
        ObjectNode chunk = object().put("id", "chatcmpl-x").put("object", "chat.completion.chunk").put("model", "gpt-4o-2024-08-06");
        ObjectNode choice = chunk.putArray("choices").addObject().put("index", 0);
        ObjectNode delta = choice.putObject("delta");
        if (toolCalls != null) {
            delta.set("tool_calls", toolCalls);
        }
        if (text != null) {
            delta.put("content", text);
        }
        if (finishReason != null) {
            choice.put("finish_reason", finishReason);
        } else {
            choice.putNull("finish_reason");
        }
        return chunk;
    }

    // --- the Claude Agent SDK: a main agent, a Task sub-agent, a side call and token counts ---

    private static final String SONNET = "claude-sonnet-4-5-20250929";
    private static final String HAIKU = "claude-haiku-4-5-20251001";

    private static ArrayNode anthropicContent(Reply reply, String thinking) {
        ArrayNode content = MAPPER.createArrayNode();
        if (thinking != null) {
            content.addObject().put("type", "thinking").put("thinking", thinking).put("signature", "EqQBCk" + thinking.length());
        }
        if (reply.text != null) {
            content.addObject().put("type", "text").put("text", reply.text);
        }
        for (String[] call : reply.calls) {
            content.addObject().put("type", "tool_use").put("id", call[0]).put("name", call[1]).set("input", readTree(call[2]));
        }
        return content;
    }

    private static com.fasterxml.jackson.databind.JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(json, e);
        }
    }

    private static HttpResponse anthropicResponse(String model, Reply reply, String thinking, boolean stream) {
        ArrayNode content = anthropicContent(reply, thinking);
        ObjectNode usage = object().put("input_tokens", reply.inputTokens).put("cache_creation_input_tokens", reply.cacheWrite)
            .put("cache_read_input_tokens", reply.cacheRead).put("output_tokens", reply.outputTokens).put("service_tier", "standard");
        String stopReason = reply.calls.isEmpty() ? "end_turn" : "tool_use";
        if (!stream) {
            ObjectNode body = object().put("id", "msg_x").put("type", "message").put("role", "assistant").put("model", model).put("stop_reason", stopReason);
            body.set("content", content);
            body.set("usage", usage);
            return json(body);
        }
        List<String[]> events = new ArrayList<>();
        ObjectNode start = object().put("type", "message_start");
        ObjectNode message = start.putObject("message").put("id", "msg_x").put("type", "message").put("role", "assistant").put("model", model);
        message.putArray("content");
        message.set("usage", usage.deepCopy().put("output_tokens", 1));
        events.add(new String[]{"message_start", start.toString()});
        for (int index = 0; index < content.size(); index++) {
            ObjectNode block = (ObjectNode) content.get(index);
            String type = block.path("type").asText();
            ObjectNode opening = block.deepCopy();
            ObjectNode delta = object();
            if ("tool_use".equals(type)) {
                opening.putObject("input");
                delta.put("type", "input_json_delta").put("partial_json", block.path("input").toString());
            } else if ("thinking".equals(type)) {
                opening.put("thinking", "");
                delta.put("type", "thinking_delta").put("thinking", block.path("thinking").asText());
            } else {
                opening.put("text", "");
                delta.put("type", "text_delta").put("text", block.path("text").asText());
            }
            events.add(new String[]{"content_block_start", object().put("type", "content_block_start").put("index", index).set("content_block", opening).toString()});
            events.add(new String[]{"content_block_delta", object().put("type", "content_block_delta").put("index", index).set("delta", delta).toString()});
            events.add(new String[]{"content_block_stop", object().put("type", "content_block_stop").put("index", index).toString()});
        }
        ObjectNode end = object().put("type", "message_delta");
        end.putObject("delta").put("stop_reason", stopReason);
        end.putObject("usage").put("output_tokens", reply.outputTokens);
        events.add(new String[]{"message_delta", end.toString()});
        events.add(new String[]{"message_stop", "{\"type\":\"message_stop\"}"});
        return sse(events);
    }

    private static ObjectNode anthropicRequest(String model, ArrayNode messages, boolean stream) {
        ObjectNode request = object().put("model", model).put("max_tokens", 32000).put("stream", stream);
        request.putArray("system").addObject().put("type", "text").put("text", "You are Claude Code.").putObject("cache_control").put("type", "ephemeral");
        request.putObject("thinking").put("type", "enabled").put("budget_tokens", 1024);
        request.putArray("tools").addObject().put("name", "Task");
        request.set("messages", messages.deepCopy());
        return request;
    }

    private static ArrayNode userMessage(ArrayNode messages, String text) {
        ObjectNode message = messages.addObject().put("role", "user");
        message.putArray("content").addObject().put("type", "text").put("text", text).putObject("cache_control").put("type", "ephemeral");
        return messages;
    }

    private static void continueWith(ArrayNode messages, Reply reply, String thinking) {
        messages.addObject().put("role", "assistant").set("content", anthropicContent(reply, thinking));
        ArrayNode results = messages.addObject().put("role", "user").putArray("content");
        for (String[] call : reply.calls) {
            results.addObject().put("type", "tool_result").put("tool_use_id", call[0]).put("content", "ok");
        }
    }

    private static List<LogEntry> claudeAgentSdk(boolean stream) {
        List<LogEntry> entries = new ArrayList<>();
        // a side call first: Claude Code names the conversation with a small model
        ArrayNode side = userMessage(MAPPER.createArrayNode(), "Write a title for: fix the failing test");
        HttpRequest sideRequest = post("/v1/messages", anthropicRequest(HAIKU, side, stream));
        entries.add(exchange(sideRequest, anthropicResponse(HAIKU, reply().text("Fix failing test"), null, stream)));
        entries.add(exchange(post("/v1/messages/count_tokens", anthropicRequest(SONNET, side, false)), json("{\"input_tokens\":2048}")));

        ArrayNode main = userMessage(MAPPER.createArrayNode(), "fix the failing test");
        Reply task = reply().call("toolu_t1", "Task", "{\"description\":\"find the test\",\"prompt\":\"Find the failing test\",\"subagent_type\":\"Explore\"}").cache(0, 3000);
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, main, stream)), anthropicResponse(SONNET, task, "I should delegate.", stream)));

        ArrayNode sub = userMessage(MAPPER.createArrayNode(), "Find the failing test");
        Reply grep = reply().call("toolu_g1", "Grep", "{\"pattern\":\"@Test\"}").cache(0, 2000);
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, sub, stream)), anthropicResponse(SONNET, grep, "Search first.", stream)));
        continueWith(sub, grep, "Search first.");
        Reply read = reply().call("toolu_r1", "Read", "{\"file_path\":\"/src/AppTest.java\"}").cache(2000, 100);
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, sub, stream)), anthropicResponse(SONNET, read, "Read it.", stream)));
        continueWith(sub, read, "Read it.");
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, sub, stream)), anthropicResponse(SONNET, reply().text("AppTest line 12").cache(2100, 100), null, stream)));

        continueWith(main, task, "I should delegate.");
        Reply edit = reply().call("toolu_e1", "Edit", "{\"file_path\":\"/src/App.java\",\"old_string\":\"a\",\"new_string\":\"b\"}").cache(3000, 200);
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, main, stream)), anthropicResponse(SONNET, edit, "Now edit.", stream)));
        continueWith(main, edit, "Now edit.");
        entries.add(exchange(post("/v1/messages/count_tokens", anthropicRequest(SONNET, main, false)), json("{\"input_tokens\":4096}")));
        entries.add(exchange(post("/v1/messages", anthropicRequest(SONNET, main, stream)), anthropicResponse(SONNET, reply().text("Fixed.").cache(3200, 0), null, stream)));
        return entries;
    }

    // --- a plain loop on Gemini ---

    private static List<LogEntry> plainGeminiLoop(boolean stream) {
        List<Reply> replies = Arrays.asList(
            reply().call("1", "get_weather", "{\"city\":\"Paris\"}"),
            reply().call("2", "get_weather", "{\"city\":\"Rome\"}"),
            reply().text("Paris is sunny, Rome is cloudy."));
        ArrayNode contents = MAPPER.createArrayNode();
        contents.addObject().put("role", "user").putArray("parts").addObject().put("text", "Weather in Paris and Rome?");
        List<LogEntry> entries = new ArrayList<>();
        String path = "/v1beta/models/gemini-2.5-flash:" + (stream ? "streamGenerateContent" : "generateContent");
        for (Reply reply : replies) {
            ObjectNode request = object();
            request.set("contents", contents.deepCopy());
            request.putArray("tools").addObject().putArray("functionDeclarations").addObject().put("name", "get_weather");
            ArrayNode parts = MAPPER.createArrayNode();
            for (String[] call : reply.calls) {
                parts.addObject().putObject("functionCall").put("name", call[1]).set("args", readTree(call[2]));
            }
            if (reply.text != null) {
                parts.addObject().put("text", reply.text);
            }
            ObjectNode usage = object().put("promptTokenCount", reply.inputTokens).put("candidatesTokenCount", reply.outputTokens).put("totalTokenCount", reply.inputTokens + reply.outputTokens);
            HttpRequest httpRequest = post(path, request);
            HttpResponse response;
            if (stream) {
                httpRequest.withQueryStringParameter("alt", "sse");
                ObjectNode first = object();
                first.putArray("candidates").addObject().putObject("content").put("role", "model").set("parts", parts);
                ObjectNode last = object().put("modelVersion", "gemini-2.5-flash");
                last.putArray("candidates").addObject().put("finishReason", "STOP").putObject("content").put("role", "model").putArray("parts");
                last.set("usageMetadata", usage);
                response = sse(Arrays.asList(new String[]{null, first.toString()}, new String[]{null, last.toString()}));
            } else {
                ObjectNode body = object().put("modelVersion", "gemini-2.5-flash");
                body.putArray("candidates").addObject().put("finishReason", "STOP").putObject("content").put("role", "model").set("parts", parts);
                body.set("usageMetadata", usage);
                response = json(body);
            }
            entries.add(exchange(httpRequest, response));
            contents.addObject().put("role", "model").set("parts", parts.deepCopy());
            ArrayNode results = contents.addObject().put("role", "user").putArray("parts");
            for (String[] call : reply.calls) {
                results.addObject().putObject("functionResponse").put("name", call[1]).putObject("response").put("result", "sunny");
            }
        }
        return entries;
    }

    private List<Run> runs() {
        List<Run> runs = new ArrayList<>();
        for (boolean stream : new boolean[]{false, true}) {
            String form = stream ? " streamed" : " whole";
            runs.add(new Run("OpenAI Agents SDK" + form, "OPENAI_RESPONSES", agentsSdk(stream), Arrays.asList("search_hotels", "book_hotel")));
            runs.add(new Run("LangGraph" + form, "OPENAI", langGraph(stream), Arrays.asList("search", "book", "email")));
            runs.add(new Run("Claude Agent SDK" + form, "ANTHROPIC", claudeAgentSdk(stream), Arrays.asList("Task", "Grep", "Read", "Edit")));
            runs.add(new Run("plain loop" + form, "GEMINI", plainGeminiLoop(stream), Arrays.asList("get_weather", "get_weather")));
        }
        return runs;
    }

    private AgentRunVerdict verify(Run run, String checks) {
        Configuration configuration = configuration();
        MockServerEventLog eventLog = new MockServerEventLog(configuration, new MockServerLogger(configuration, AgentRunRealisticRunsTest.class), mock(Scheduler.class), false);
        eventLogs.add(eventLog);
        AgentRunVerification verification = AgentRunVerification.fromJson("{\"provider\":\"" + run.provider + "\",\"run\":{\"source\":\"header\",\"name\":\"" + RUN_HEADER
            + "\",\"value\":\"run-1\"}," + checks + "}");
        return new AgentRunVerifier(eventLog, configuration, null).evaluate(verification, run.entries, NO_LOSS, false);
    }

    private static String expected(List<String> tools) {
        StringBuilder expected = new StringBuilder("[");
        for (String tool : tools) {
            expected.append(expected.length() > 1 ? "," : "").append("{\"name\":\"").append(tool).append("\"}");
        }
        return expected.append("]").toString();
    }

    @Test
    public void shouldDecideEveryCheckOfRealisticRuns() {
        List<String> failures = new ArrayList<>();
        for (Run run : runs()) {
            List<String> tools = run.tools;
            List<String> missingLast = tools.subList(0, tools.size() - 1);
            List<String> reversed = new ArrayList<>(new java.util.LinkedHashSet<>(tools));
            Collections.reverse(reversed);
            Object[][] checks = {
                {"\"order\":\"STRICT\",\"expectedTools\":" + expected(tools), Result.PASS},
                {"\"expectedTools\":" + expected(missingLast), Result.PASS},
                {"\"order\":\"ANY_ORDER\",\"expectedTools\":" + expected(reversed), Result.PASS},
                {"\"maxToolCalls\":" + tools.size() + ",\"maxCostUsd\":1", Result.PASS},
                {"\"order\":\"STRICT\",\"expectedTools\":" + expected(missingLast), Result.FAIL},
                {"\"expectedTools\":[{\"name\":\"" + tools.get(0) + "\",\"maxCalls\":0}]", Result.FAIL},
                {"\"expectedTools\":[{\"name\":\"never_called\"}]", Result.FAIL},
                {"\"maxToolCalls\":" + (tools.size() - 1), Result.FAIL},
                {"\"maxCostUsd\":0.0001", Result.FAIL},
            };
            for (Object[] check : checks) {
                AgentRunVerdict verdict = verify(run, (String) check[0]);
                if (verdict.getResult() != check[1]) {
                    failures.add(run.name + " " + check[0] + ": expected " + check[1] + " but was " + verdict.toJsonString());
                }
            }
            AgentRunVerdict observed = verify(run, "\"maxToolCalls\":1000");
            if (!observed.getObserved().getToolCalls().equals(tools)) {
                failures.add(run.name + ": observed " + observed.getObserved().getToolCalls() + " not " + tools);
            }
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    @Test
    public void shouldCountOnlyGenerationCallsInAClaudeAgentSdkRun() {
        // a side call, three main-agent calls and three sub-agent calls; the two token counts are not model calls
        AgentRunVerdict verdict = verify(runs().get(2), "\"maxToolCalls\":1000");

        assertThat(verdict.getObserved().getModelCalls(), is(7));
    }
}
