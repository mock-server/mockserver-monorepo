package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * The agent-eval guide and the build_agent_eval prompt name only tools, arguments, resources and prompts that exist,
 * and every tool call the guide shows is accepted by its tool. {@code McpAgentEvalGuideIntegrationTest} runs the guide's
 * calls against a real server and agents.
 */
public class McpAgentEvalGuideTest {

    static final Pattern QUOTED_IDENTIFIER = Pattern.compile("'([A-Za-z0-9_]+)'");
    private static final Pattern RESOURCE_URI = Pattern.compile("mockserver://[a-z/-]+");
    private static final Pattern JSON_BLOCK = Pattern.compile("```json\n(.*?)\n```", Pattern.DOTALL);
    private static final Pattern SCRIPT_TOOL_CALL = Pattern.compile("tool\\(\"([a-z_]+)\"");

    private final ObjectMapper objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    private LifeCycle server;
    private HttpState httpState;
    private McpToolRegistry toolRegistry;
    private McpSessionManager sessionManager;
    private McpRequestProcessor processor;

    @Before
    public void setUp() {
        server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        httpState = new HttpState(configuration(), new MockServerLogger(), mock(Scheduler.class));
        toolRegistry = new McpToolRegistry(httpState, server);
        sessionManager = new McpSessionManager(httpState.getMockServerLogger());
        processor = new McpRequestProcessor(httpState, server, sessionManager, toolRegistry);
    }

    @After
    public void tearDown() {
        sessionManager.shutdown();
        httpState.stop();
    }

    /** A tool call the guide shows: the tool named above a JSON block, and the block. */
    static final class GuideCall {
        final String tool;
        final String arguments;

        GuideCall(String tool, String arguments) {
            this.tool = tool;
            this.arguments = arguments;
        }
    }

    /** Each JSON block of the guide with the last tool named between it and the block before it. */
    static List<GuideCall> guideCalls(String guide) {
        List<GuideCall> calls = new ArrayList<>();
        Matcher block = JSON_BLOCK.matcher(guide);
        int previousEnd = 0;
        while (block.find()) {
            Matcher quoted = QUOTED_IDENTIFIER.matcher(guide.substring(previousEnd, block.start()));
            String tool = null;
            while (quoted.find()) {
                tool = quoted.group(1);
            }
            assertThat("a tool is named above the block at " + block.start(), tool, notNullValue());
            calls.add(new GuideCall(tool, block.group(1)));
            previousEnd = block.end();
        }
        return calls;
    }

    static String guide() throws Exception {
        try (var inputStream = McpAgentEvalGuideTest.class.getClassLoader().getResourceAsStream(McpResourceRegistry.AGENT_EVALS_GUIDE_RESOURCE)) {
            assertThat(inputStream, notNullValue());
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---- the resource ----

    @Test
    public void servesTheGuideAsMarkdownExactlyAsShipped() throws Exception {
        JsonNode resources = call("resources/list", objectMapper.createObjectNode()).path("result").path("resources");
        JsonNode listed = null;
        for (JsonNode resource : resources) {
            if (resource.path("uri").asText().equals("mockserver://guide/agent-evals")) {
                listed = resource;
            }
        }
        JsonNode contents = call("resources/read", objectMapper.createObjectNode().put("uri", "mockserver://guide/agent-evals"))
            .path("result").path("contents");

        assertThat(listed, notNullValue());
        assertThat(listed.path("mimeType").asText(), is("text/markdown"));
        assertThat(listed.path("description").asText(), containsString("verify_agent_run"));
        assertThat(listed.has("_meta") && listed.path("_meta").has(McpRequestProcessor.UNTRUSTED_CONTENT_META_KEY), is(false));
        assertThat(contents.get(0).path("text").asText(), is(guide()));
        assertThat(contents.get(0).path("text").asText(), startsWith("# Testing an AI agent with MockServer"));
    }

    // ---- the guide names only what exists ----

    @Test
    public void guideNamesOnlyToolsResourcesAndPromptsThatExist() throws Exception {
        String guide = guide();
        Set<String> tools = toolRegistry.getTools().keySet();

        Set<String> named = matches(QUOTED_IDENTIFIER, guide);
        assertThat(named, hasItems("raw_expectation", "create_expectation", "verify_agent_run", "raw_verify", "reset"));
        for (String tool : named) {
            assertThat("guide names tool '" + tool + "'", tools, hasItem(tool));
        }
        for (String tool : matches(SCRIPT_TOOL_CALL, guide)) {
            assertThat("the script calls tool " + tool, tools, hasItem(tool));
        }
        for (String uri : matches(RESOURCE_URI, guide)) {
            assertThat("guide names resource " + uri, new McpResourceRegistry(httpState).getResources().keySet(), hasItem(uri));
        }
    }

    @Test
    public void everyCallInTheGuideUsesOnlyArgumentsItsToolTakesAndIsAccepted() throws Exception {
        List<GuideCall> calls = guideCalls(guide());
        assertThat(calls.size(), is(5));

        for (GuideCall call : calls) {
            JsonNode arguments = objectMapper.readTree(call.arguments);
            JsonNode schema = toolRegistry.getTools().get(call.tool).getInputSchema();
            for (Iterator<String> fields = arguments.fieldNames(); fields.hasNext(); ) {
                String field = fields.next();
                assertThat(call.tool + " takes " + field, schema.path("properties").has(field), is(true));
            }

            JsonNode result = toolRegistry.callTool(call.tool, arguments.deepCopy());

            assertThat(call.tool + ": " + result, result.path("error").asBoolean(false), is(false));
        }
    }

    @Test
    public void theScriptChecksARunWithTheSameArgumentsAsStepSix() throws Exception {
        String guide = guide();
        List<GuideCall> calls = guideCalls(guide);
        JsonNode stepSix = objectMapper.readTree(calls.get(3).arguments);
        int scriptCheck = guide.indexOf("tool(\"verify_agent_run\", {");
        String scriptArguments = guide.substring(guide.indexOf('{', scriptCheck), guide.indexOf("})", scriptCheck) + 1)
            .replace("run_id", "\"run-1\"");

        assertThat(calls.get(3).tool, is("verify_agent_run"));
        assertThat(objectMapper.readTree(scriptArguments), is(stepSix));
    }

    // ---- the prompt ----

    @Test
    public void listsTheBuildAgentEvalPromptWithItsArguments() throws Exception {
        JsonNode prompts = call("prompts/list", objectMapper.createObjectNode()).path("result").path("prompts");
        Map<String, Boolean> arguments = new java.util.LinkedHashMap<>();
        for (JsonNode prompt : prompts) {
            if (prompt.path("name").asText().equals("build_agent_eval")) {
                prompt.path("arguments").forEach(argument -> arguments.put(argument.path("name").asText(), argument.path("required").asBoolean()));
            }
        }

        assertThat(arguments.toString(), is("{agentCommand=true, tools=true, runs=false}"));
    }

    @Test
    public void promptTakesTheAgentAndToolsAndDefaultsTheRuns() throws Exception {
        String text = promptText(objectMapper.createObjectNode().put("agentCommand", "python agent.py").put("tools", "get_weather over HTTP"));
        String withRuns = promptText(objectMapper.createObjectNode().put("agentCommand", "python agent.py").put("tools", "get_weather over HTTP").put("runs", "20"));

        assertThat(text, startsWith("Build an eval for the AI agent that `python agent.py` runs once. It uses these tools: get_weather over HTTP"));
        assertThat(text, containsString("`python agent.py` 5 times"));
        assertThat(withRuns, containsString("`python agent.py` 20 times"));
        assertThat(text, not(containsString("{{")));
    }

    @Test
    public void promptWalksTheStepsInOrderAndNamesOnlyWhatExists() throws Exception {
        String text = promptText(objectMapper.createObjectNode().put("agentCommand", "./agent").put("tools", "search"));

        assertThat(orderOf(text, "mockserver://guide/agent-evals", "'raw_expectation'", "'create_expectation'",
            "fault-", "x-eval-run", "'verify_agent_run'", "'raw_verify'", "pass rate", "Break the agent on purpose"), is(true));
        for (String tool : matches(QUOTED_IDENTIFIER, text)) {
            assertThat("prompt names tool '" + tool + "'", toolRegistry.getTools().keySet(), hasItem(tool));
        }
        for (String uri : matches(RESOURCE_URI, text)) {
            assertThat(new McpResourceRegistry(httpState).getResources().keySet(), hasItem(uri));
        }
        assertThat(text, endsWith(McpPromptRegistry.CONTENT_IS_DATA));
        assertThat(text, containsString("Never loosen a check"));
    }

    @Test
    public void serverInstructionsPointAtTheEvalGuide() throws Exception {
        McpRequestProcessor.McpResult init = processor.handlePost(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null);
        String instructions = objectMapper.readTree(init.getBody()).path("result").path("instructions").asText();

        assertThat(instructions, containsString("'verify_agent_run'"));
        assertThat(instructions, containsString("build_agent_eval"));
        assertThat(instructions, containsString("mockserver://guide/agent-evals"));
    }

    // ---- helpers ----

    private String promptText(ObjectNode arguments) throws Exception {
        ObjectNode params = objectMapper.createObjectNode().put("name", "build_agent_eval");
        params.set("arguments", arguments);
        JsonNode messages = call("prompts/get", params).path("result").path("messages");
        assertThat(messages.size(), is(1));
        return messages.get(0).path("content").path("text").asText();
    }

    private JsonNode call(String method, ObjectNode params) throws Exception {
        McpRequestProcessor.McpResult init = processor.handlePost(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}", null);
        processor.handlePost("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", init.getSessionId());
        ObjectNode request = objectMapper.createObjectNode().put("jsonrpc", "2.0").put("id", 3).put("method", method);
        request.set("params", params);
        McpRequestProcessor.McpResult result = processor.handlePost(objectMapper.writeValueAsString(request), init.getSessionId());
        return objectMapper.readTree(result.getBody());
    }

    private static boolean orderOf(String text, String... parts) {
        int from = 0;
        for (String part : parts) {
            int index = text.indexOf(part, from);
            if (index < 0) {
                return false;
            }
            from = index;
        }
        return true;
    }

    private static Set<String> matches(Pattern pattern, String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group(matcher.groupCount() > 0 ? 1 : 0));
        }
        return found;
    }
}
