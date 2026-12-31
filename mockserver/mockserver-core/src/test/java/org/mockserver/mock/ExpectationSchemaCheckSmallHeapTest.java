package org.mockserver.mock;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.inprocess.InProcessMockServer;
import org.mockserver.model.HttpResponse;
import org.slf4j.event.Level;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * A {@code PUT /mockserver/expectation} whose schema holds a very long JSON pointer is refused within a 512 MB heap,
 * without compiling the schema: the library builds an object per part of a pointer, which exhausts the heap. Runs in a
 * fresh JVM, as this one's heap is large and already in use; one that runs out of memory exits with an error.
 */
public class ExpectationSchemaCheckSmallHeapTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private String putWithinASmallHeap(String shape) throws Exception {
        Path output = temporaryFolder.newFile().toPath();
        List<String> command = List.of(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-Xmx512m",
            "-XX:+ExitOnOutOfMemoryError",
            "-cp", System.getProperty("java.class.path"),
            SmallHeapProbe.class.getName(),
            shape
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        boolean exited = process.waitFor(120, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
        }
        String logged = Files.readString(output);
        assertThat(logged, exited, is(true));
        assertThat(logged, process.exitValue(), is(0));
        return logged;
    }

    @Test
    public void shouldRefuseARefOfMillionsOfPartsWithinASmallHeap() throws Exception {
        String logged = putWithinASmallHeap("ref");

        assertThat(logged, containsString(SmallHeapProbe.ANSWERED + "400 invalid schema in expectation long-ref, so it was not saved: 1 error:"));
        assertThat(logged, containsString("httpRequest.body JSON schema $.$ref: its JSON pointer has more parts than the schema has levels (1), and so cannot resolve to anything, so matching is undecided for every request"));
    }

    @Test
    public void shouldRefuseADynamicRefOfMillionsOfPartsWithinASmallHeap() throws Exception {
        String logged = putWithinASmallHeap("dynamicRef");

        assertThat(logged, containsString(SmallHeapProbe.ANSWERED + "400 invalid schema in expectation long-ref, so it was not saved: 1 error:"));
        assertThat(logged, containsString("httpRequest.body JSON schema $.$dynamicRef: its JSON pointer has more parts than the schema has levels (1), and so cannot resolve to anything, so matching is undecided for every request"));
    }

    public static class SmallHeapProbe {
        static final String ANSWERED = "answered: ";

        public static void main(String[] arguments) {
            String pointer = "#/definitions/" + "a/".repeat(4_500_000);
            String schema = switch (arguments[0]) {
                case "dynamicRef" -> "{\"$schema\": \"https://json-schema.org/draft/2020-12/schema\", \"$dynamicRef\": \"" + pointer + "\"}";
                default -> "{\"$ref\": \"" + pointer + "\"}";
            };
            String expectation = "{\"id\": \"long-ref\", \"httpRequest\": {\"path\": \"/a\", \"body\": {\"type\": \"JSON_SCHEMA\", \"jsonSchema\": " + schema + "}}, \"httpResponse\": {\"statusCode\": 200}}";
            try (InProcessMockServer mockServer = new InProcessMockServer(configuration().logLevel(Level.ERROR))) {
                HttpResponse response = mockServer.handle(request("/mockserver/expectation").withMethod("PUT").withBody(expectation));
                String body = response.getBodyAsString();
                System.out.println(ANSWERED + response.getStatusCode() + " " + (body.length() > 2_000 ? body.substring(0, 2_000) : body));
            }
        }
    }
}
