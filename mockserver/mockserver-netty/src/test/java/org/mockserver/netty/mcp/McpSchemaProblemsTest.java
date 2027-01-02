package org.mockserver.netty.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;

/**
 * MCP tool results carry the server's structured problems beside their text ({@code problems} on a refused document,
 * located under the argument that held it, and {@code schemaProblems} on a mismatch), and the mismatch hints
 * MCP adds read the problems' kind rather than the difference text.
 */
public class McpSchemaProblemsTest {

    private HttpState httpState;
    private McpToolRegistry toolRegistry;
    private ObjectMapper objectMapper;

    @Before
    public void setUp() {
        LifeCycle server = mock(LifeCycle.class);
        when(server.getScheduler()).thenReturn(mock(Scheduler.class));
        httpState = new HttpState(configuration(), new MockServerLogger(), mock(Scheduler.class));
        toolRegistry = new McpToolRegistry(httpState, server);
        objectMapper = ObjectMapperFactory.buildObjectMapperWithoutRemovingEmptyValues();
    }

    @After
    public void stopHttpState() {
        httpState.stop();
    }

    @Test
    public void rawExpectationGivesEachSchemaErrorAsAProblemToo() {
        ObjectNode expectation = objectMapper.createObjectNode();
        expectation.putObject("httpRequest").put("path", "/health").put("extra_field", "x");
        expectation.putObject("httpResponse").put("statusCode", 200);

        JsonNode result = toolRegistry.callTool("raw_expectation", objectMapper.createObjectNode().set("expectation", expectation));

        // each validationErrors line is one problem, in the same order
        List<String> errors = texts(result.path("validationErrors"));
        JsonNode problems = result.path("problems");
        assertThat(result.toString(), lines(problems, "$.expectation", ""), is(errors));
        JsonNode extra = at(problems, "$.expectation.httpRequest.extra_field");
        assertThat(result.toString(), extra.path("kind").asText(), is("NOT_ALLOWED"));
        assertThat(extra.path("keyword").asText(), is("additionalProperties"));
        assertThat(extra.path("message").asText(), is("field is not allowed, the schema does not allow additional properties"));
        assertThat(extra.has("expectation"), is(false));
    }

    @Test
    public void rawExpectationNumbersTheProblemsOfEachEntryOfAnArray() {
        ArrayNode expectations = objectMapper.createArrayNode();
        ObjectNode valid = expectations.addObject();
        valid.putObject("httpRequest").put("path", "/one");
        valid.putObject("httpResponse").put("statusCode", 200);
        ObjectNode invalid = expectations.addObject();
        invalid.putObject("httpRequest").put("paht", "/two");
        invalid.putObject("httpResponse").put("statusCode", 200);

        JsonNode result = toolRegistry.callTool("raw_expectation", objectMapper.createObjectNode().set("expectation", expectations));

        JsonNode problems = result.path("problems");
        assertThat(result.toString(), lines(problems, "$.expectation[1]", "expectation 2: "), is(texts(result.path("validationErrors"))));
        assertThat(at(problems, "$.expectation[1].httpRequest.paht").path("kind").asText(), is("NOT_ALLOWED"));
        // the closest declared field travels as the problem's hint, as the validationErrors line ends with it
        assertThat(at(problems, "$.expectation[1].httpRequest.paht").path("hint").asText(), is("did you mean \"path\"?"));
        // the entry is in the location, so no separate position is given
        problems.forEach(problem -> assertThat(problem.toString(), problem.has("expectation"), is(false)));
    }

    @Test
    public void rawVerifyGivesEachSchemaErrorAsAProblemToo() {
        ObjectNode verification = objectMapper.createObjectNode();
        verification.putObject("httpRequest").put("path", "/orders");
        verification.put("times", 1);

        JsonNode result = toolRegistry.callTool("raw_verify", objectMapper.createObjectNode().set("verification", verification));

        List<String> errors = texts(result.path("validationErrors"));
        JsonNode problems = result.path("problems");
        assertThat(result.toString(), problems.size() > 0, is(true));
        assertThat(problems.size(), is(errors.size()));
        assertThat(problems.toString(), locations(problems).contains("$.verification.times"), is(true));
        assertThat(result.path("kind").asText(), is("INVALID_VERIFICATION"));
    }

    @Test
    public void debugRequestMismatchPassesTheProblemsThrough() throws Exception {
        httpState.add(new Expectation(request().withMethod("POST").withPath("/orders")
            .withBody(jsonSchema("{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"integer\"}}}"))).withId("orders").thenRespond(response()));
        ObjectNode params = objectMapper.createObjectNode().put("method", "POST").put("path", "/orders");
        params.putObject("body").put("id", "abc");

        JsonNode result = toolRegistry.callTool("debug_request_mismatch", params);

        JsonNode problem = result.path("results").get(0).path("schemaProblems").path("body").get(0);
        assertThat(result.toString(), problem.path("kind").asText(), is("TYPE"));
        assertThat(problem.path("location").asText(), is("$.id"));
    }

    @Test
    public void debugRequestMismatchHintsFromTheKindOfAHeaderSchemaThatCannotBeChecked() {
        httpState.add(new Expectation(request().withMethod("GET").withPath("/count")
            .withHeader(header(string("X-Count"), schemaString("{\"if\":{\"minLength\":1},\"then\":{\"$ref\":\"#/definitions/missing\"}}")))).withId("count").thenRespond(response()));
        ObjectNode params = objectMapper.createObjectNode().put("method", "GET").put("path", "/count");
        params.putObject("headers").put("X-Count", "1");

        JsonNode result = toolRegistry.callTool("debug_request_mismatch", params);

        JsonNode closest = result.path("results").get(0);
        assertThat(result.toString(), closest.path("schemaProblems").path("headers").get(0).path("kind").asText(), is("UNDECIDED"));
        assertThat(closest.path("remediation").path("headers").asText(),
            is("the expectation's headers schema cannot be checked, so the expectation never matches: correct the schema"));
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.asText()));
        return texts;
    }

    /**
     * each problem as its validationErrors line, as SchemaProblem.line() writes it: prefix, location within the document
     * (less {@code argument}, where the tool moved it), message, then any branch and hint
     */
    private static List<String> lines(JsonNode problems, String argument, String prefix) {
        List<String> lines = new ArrayList<>();
        problems.forEach(problem -> lines.add(prefix + "$" + problem.path("location").asText().substring(argument.length()) + ": " + problem.path("message").asText()
            + (problem.hasNonNull("branch") ? " (" + problem.path("branch").asText() + ")" : "")
            + (problem.hasNonNull("hint") ? "; " + problem.path("hint").asText() : "")));
        return lines;
    }

    private static JsonNode at(JsonNode problems, String location) {
        for (JsonNode problem : problems) {
            if (location.equals(problem.path("location").asText())) {
                return problem;
            }
        }
        throw new AssertionError("no problem at " + location + " in " + problems);
    }

    private static List<String> locations(JsonNode problems) {
        List<String> locations = new ArrayList<>();
        problems.forEach(problem -> locations.add(problem.path("location").asText()));
        return locations;
    }
}
