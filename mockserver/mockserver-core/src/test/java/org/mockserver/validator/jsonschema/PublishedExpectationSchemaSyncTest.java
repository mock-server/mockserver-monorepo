package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Drift guard for the expectation JSON Schema published on www.mock-server.com.
 *
 * <p>{@code jekyll-www.mock-server.com/schema/expectation.json} must be exactly the schema the server validates
 * expectations against and serves as the MCP resource {@code mockserver://schema/expectation}, which is
 * {@link JsonSchemaExpectationValidator#getSchema()}. {@code expectations.json} is the array form: the core
 * {@code expectations.json} wrapper with that schema as its {@code expectation} definition.
 *
 * <p>After changing a schema file under {@code org/mockserver/model/schema/}, regenerate both copies with the
 * command in {@link #REGENERATE_COMMAND}, run from {@code mockserver/}.
 */
public class PublishedExpectationSchemaSyncTest {

    private static final String WEBSITE_SCHEMA_DIR = "jekyll-www.mock-server.com/schema/";
    private static final String MARKER = "mockserver/mockserver-core/src/main/resources/org/mockserver/model/schema/expectations.json";
    private static final String REGENERATE_PROPERTY = "mockserver.publishedSchema.regenerate";
    static final String REGENERATE_COMMAND = "./mvnw -pl mockserver-core -am test -Dtest=PublishedExpectationSchemaSyncTest"
        + " -Dsurefire.failIfNoSpecifiedTests=false -D" + REGENERATE_PROPERTY + "=true";

    @Test
    public void publishedExpectationSchemaIsTheSchemaTheServerValidatesAgainst() throws Exception {
        assertPublishedCopy("expectation.json", expectationSchema());
    }

    @Test
    public void publishedExpectationsSchemaWrapsTheSchemaTheServerValidatesAgainst() throws Exception {
        assertPublishedCopy("expectations.json", expectationsSchema());
    }

    private static String expectationSchema() {
        return normalise(JsonSchemaExpectationValidator.jsonSchemaExpectationValidator(new MockServerLogger()).getSchema());
    }

    private static String expectationsSchema() throws Exception {
        ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        ObjectNode expectation = (ObjectNode) objectMapper.readTree(expectationSchema());
        JsonNode nested = expectation.remove("definitions");
        ObjectNode expectations = (ObjectNode) objectMapper.readTree(FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/expectations.json"));
        ObjectNode definitions = expectations.putObject("definitions");
        definitions.set("expectation", expectation);
        nested.properties().forEach(entry -> definitions.set(entry.getKey(), entry.getValue()));
        return normalise(ObjectMapperFactory.createObjectMapper(true, false).writeValueAsString(expectations));
    }

    private static String normalise(String json) {
        return json.replace("\r\n", "\n").trim() + "\n";
    }

    private static void assertPublishedCopy(String fileName, String expected) throws Exception {
        Path published = locateRepositoryRoot().toPath().resolve(WEBSITE_SCHEMA_DIR + fileName);
        if (Boolean.getBoolean(REGENERATE_PROPERTY)) {
            Files.createDirectories(published.getParent());
            Files.write(published, expected.getBytes(StandardCharsets.UTF_8));
        }
        assertThat("published schema is missing - expected at " + published, Files.isRegularFile(published), is(true));
        String actual = new String(Files.readAllBytes(published), StandardCharsets.UTF_8);
        assertThat(
            WEBSITE_SCHEMA_DIR + fileName + " is not the schema the server validates against; regenerate it from mockserver/ with "
                + REGENERATE_COMMAND,
            actual.equals(expected), is(true));
    }

    private static File locateRepositoryRoot() {
        File current = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (current != null) {
            if (new File(current, MARKER).isFile()) {
                return current;
            }
            current = current.getParentFile();
        }
        throw new IllegalStateException("could not locate the repository root by walking up from user.dir=" + System.getProperty("user.dir"));
    }
}
