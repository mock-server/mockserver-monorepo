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
import org.mockserver.mock.HttpState;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ObjectMapperFactory;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * An MCP tool that creates an expectation whose schema matcher is itself invalid says which keyword is wrong and
 * where, and creates nothing, not even the valid entries sent with it.
 */
public class McpInvalidSchemaMatcherTest {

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
    public void rawExpectationNamesTheInvalidSchemaKeywordAndCreatesNoneOfTheBatch() {
        ArrayNode expectations = objectMapper.createArrayNode();
        ObjectNode valid = expectations.addObject();
        valid.putObject("httpRequest").put("path", "/one");
        valid.putObject("httpResponse").put("statusCode", 200);
        ObjectNode invalid = expectations.addObject().put("id", "bad");
        ObjectNode body = invalid.putObject("httpRequest").put("path", "/two").putObject("body").put("type", "JSON_SCHEMA");
        body.putObject("jsonSchema").put("type", "string").put("pattern", "([a-z");
        invalid.putObject("httpResponse").put("statusCode", 200);

        JsonNode result = toolRegistry.callTool("raw_expectation", objectMapper.createObjectNode().set("expectation", expectations));

        assertThat(result.toString(), result.path("error").asBoolean(), is(true));
        assertThat(result.path("message").asText(), is("Failed to create raw expectation: invalid schema in expectation bad, so none of the 2 expectations in this request was saved: 1 error:\n"
            + " - httpRequest.body JSON schema $.pattern: \"([a-z\" is not a valid regular expression: Unclosed character class near index 4\n"
            + "a schema that does not compile is checked for other problems once it compiles"));
        assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(0));
    }

    @Test
    public void loadExpectationsFromFileCreatesNoneOfTheFileWhenOneSchemaIsInvalid() throws Exception {
        java.nio.file.Path fixture = java.nio.file.Files.createTempFile("invalid-schema-fixture", ".json");
        try {
            java.nio.file.Files.write(fixture, ("[{\"id\": \"good\", \"httpRequest\": {\"path\": \"/one\"}, \"httpResponse\": {\"statusCode\": 200}},"
                + " {\"id\": \"bad\", \"httpRequest\": {\"path\": \"/two\", \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": {\"type\": \"string\", \"pattern\": \"([a-z\"}}},"
                + " \"httpResponse\": {\"statusCode\": 200}}]").getBytes(java.nio.charset.StandardCharsets.UTF_8));

            JsonNode result = toolRegistry.callTool("load_expectations_from_file", objectMapper.createObjectNode().put("path", fixture.toString()));

            assertThat(result.toString(), result.path("error").asBoolean(), is(true));
            assertThat(result.path("message").asText(), org.hamcrest.Matchers.startsWith("Failed to load expectations from file: invalid schema in expectation bad, so none of the 2 expectations in this request was saved: 1 error:\n"
                + " - httpRequest.body JSON schema $.pattern: \"([a-z\" is not a valid regular expression"));
            assertThat(httpState.getRequestMatchers().retrieveActiveExpectations(null).size(), is(0));
        } finally {
            java.nio.file.Files.deleteIfExists(fixture);
        }
    }
}
