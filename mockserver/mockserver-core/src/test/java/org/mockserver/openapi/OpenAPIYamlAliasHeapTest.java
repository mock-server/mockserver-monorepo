package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * At the default limits a YAML spec's aliases may copy only as much as a small heap holds, and a spec whose aliases
 * would copy more is refused before swagger-parser builds any of it. The spec is inline, so no file is needed.
 * Each case loads in a fresh JVM with a 512 MB heap, so this runs in the sequential phase.
 */
public class OpenAPIYamlAliasHeapTest {

    private static final int SPEC_CHARACTERS = 2_900_000;
    private static final int ADVERSARIAL_COPIES = 45;
    private static final String ALIASES_TOO_LARGE = "Unable to load API spec, its YAML aliases would grow it past an estimated ";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    /**
     * An OpenAPI 3.0 YAML spec of about {@code characters} characters whose extension holds one flow mapping of small
     * entries, merged into each of {@code copies} other mappings.
     */
    static String mergedMapping(int characters, int copies) {
        StringBuilder spec = new StringBuilder("openapi: 3.0.3\ninfo: {title: t, version: '1'}\npaths: {}\nx-doc:\n  m: &m {");
        for (int key = 0; spec.length() < characters; key++) {
            spec.append(key == 0 ? "" : ", ").append('k').append(key).append(": 1");
        }
        spec.append("}\n");
        for (int copy = 0; copy < copies; copy++) {
            spec.append("  n").append(copy).append(": {<<: *m}\n");
        }
        return spec.toString();
    }

    /**
     * An OpenAPI 3.0 YAML spec of about {@code characters} characters with one schema of many properties, aliased
     * as {@code copies} schemas, each the request body of its own operation.
     */
    static String aliasedSchema(int characters, int copies) {
        StringBuilder spec = new StringBuilder("openapi: 3.0.3\ninfo: {title: t, version: '1'}\npaths:\n");
        for (int copy = 0; copy < copies; copy++) {
            spec.append("  /p").append(copy).append(": {post: {operationId: o").append(copy)
                .append(", requestBody: {content: {application/json: {schema: {$ref: '#/components/schemas/S").append(copy)
                .append("'}}}}, responses: {'200': {description: ok}}}}\n");
        }
        spec.append("components:\n  schemas:\n    S0: &s {type: object, properties: {");
        for (int property = 0; spec.length() < characters; property++) {
            spec.append(property == 0 ? "" : ", ").append('p').append(property).append(": {type: string}");
        }
        spec.append("}}\n");
        for (int copy = 1; copy < copies; copy++) {
            spec.append("    S").append(copy).append(": *s\n");
        }
        return spec.toString();
    }

    /**
     * An OpenAPI 3.0 YAML spec of about {@code characters} characters whose extension holds one string of NUL
     * characters, aliased by {@code copies} other keys. YAML writes each NUL in two characters, but swagger-parser
     * writes each copy out as JSON, which takes six.
     */
    static String escapedScalar(int characters, int copies) {
        StringBuilder spec = new StringBuilder("openapi: 3.0.3\ninfo: {title: t, version: '1'}\npaths: {}\nx-doc:\n  s: &s \"");
        while (spec.length() < characters) {
            spec.append("\\0");
        }
        spec.append("\"\n");
        for (int copy = 0; copy < copies; copy++) {
            spec.append("  n").append(copy).append(": *s\n");
        }
        return spec.toString();
    }

    private static String spec(String shape, int copies) {
        switch (shape) {
            case "merged":
                return mergedMapping(SPEC_CHARACTERS, copies);
            case "escaped":
                return escapedScalar(SPEC_CHARACTERS, copies);
            default:
                return aliasedSchema(SPEC_CHARACTERS, copies);
        }
    }

    /**
     * @return the most copies whose aliases the default limits allow, up to {@link #ADVERSARIAL_COPIES}
     */
    private static int mostCopiesAllowed(IntFunction<String> spec) {
        int allowed = 0;
        int refused = ADVERSARIAL_COPIES + 1;
        while (refused - allowed > 1) {
            int copies = (allowed + refused) / 2;
            try {
                OpenAPIYamlCheck.check(spec.apply(copies), OpenAPIExpansionLimits.defaults());
                allowed = copies;
            } catch (OpenAPISpecTooLargeException tooLarge) {
                refused = copies;
            }
        }
        return allowed;
    }

    @Test
    public void shouldRefuseAnInlineSpecMergingOneLargeMappingManyTimesWithinASmallHeap() throws Exception {
        // when: it runs out of memory if what the merges copy is weighted by its characters alone
        String logged = withinASmallHeap(Probe.LOAD, "merged", ADVERSARIAL_COPIES);

        // then
        assertThat(logged, containsString(Probe.REJECTED + ALIASES_TOO_LARGE));
        assertThat(logged, containsString("raise maxOpenAPIReferenceGrowth or minOpenAPIGrowthCharacters to load it"));
    }

    @Test
    public void shouldLoadTheLargestMergedMappingTheDefaultLimitsAllowWithinASmallHeap() throws Exception {
        // given
        int copies = mostCopiesAllowed(allowed -> mergedMapping(SPEC_CHARACTERS, allowed));
        assertThat(copies, greaterThan(0));
        assertThat(copies, lessThan(ADVERSARIAL_COPIES));

        // when
        String logged = withinASmallHeap(Probe.LOAD, "merged", copies);

        // then
        assertThat(logged, containsString(Probe.LOADED));
    }

    @Test
    public void shouldLoadTheLargestAliasedSchemaTheDefaultLimitsAllowWithinASmallHeap() throws Exception {
        // given: each copy is built as schemas, which take more heap than plain mappings, and as request matchers
        int copies = mostCopiesAllowed(allowed -> aliasedSchema(SPEC_CHARACTERS, allowed));
        assertThat(copies, greaterThan(1));

        // when
        String logged = withinASmallHeap(Probe.LOAD, "schema", copies);

        // then
        assertThat(logged, containsString(Probe.LOADED));
    }

    @Test
    public void shouldLoadTheLargestAliasedStringOfEscapedCharactersTheDefaultLimitsAllowWithinASmallHeap() throws Exception {
        // given: it runs out of memory if each copied character is weighted the same whatever JSON writes it as
        int copies = mostCopiesAllowed(allowed -> escapedScalar(SPEC_CHARACTERS, allowed));
        assertThat(copies, greaterThan(0));

        // when
        String logged = withinASmallHeap(Probe.LOAD, "escaped", copies);

        // then
        assertThat(logged, containsString(Probe.LOADED));
    }

    @Test
    public void shouldAnswer400ForAnInlineSpecMergingOneLargeMappingManyTimes() throws Exception {
        // when
        String logged = withinASmallHeap(Probe.ANSWER, "merged", ADVERSARIAL_COPIES);

        // then
        assertThat(logged, containsString(Probe.ANSWERED + 400 + " " + ALIASES_TOO_LARGE));
        assertThat(logged, containsString("maxOpenAPIReferenceGrowth (64)"));
    }

    /**
     * Loads one of {@link Probe}'s specs, or sends it to {@code PUT /mockserver/openapi}, in a fresh JVM with a 512 MB
     * heap, as this one's heap is larger and shared; one that runs out of memory exits with an error.
     */
    private String withinASmallHeap(String action, String shape, int copies) throws Exception {
        Path output = temporaryFolder.newFile().toPath();
        List<String> command = List.of(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-Xmx512m",
            "-XX:+ExitOnOutOfMemoryError",
            "-cp", System.getProperty("java.class.path"),
            Probe.class.getName(),
            action,
            shape,
            String.valueOf(copies)
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        boolean exited = process.waitFor(180, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
        }
        String logged = Files.readString(output);
        assertThat(logged, exited, is(true));
        assertThat(logged, process.exitValue(), is(0));
        return logged;
    }

    public static class Probe {
        static final String LOAD = "load";
        static final String ANSWER = "answer";
        static final String REJECTED = "rejected: ";
        static final String LOADED = "loaded";
        static final String ANSWERED = "answered ";

        public static void main(String[] arguments) throws Exception {
            String spec = spec(arguments[1], Integer.parseInt(arguments[2]));
            MockServerLogger logger = new MockServerLogger(Probe.class);
            if (arguments[0].equals(ANSWER)) {
                HttpState httpState = new HttpState(configuration(), logger, new Scheduler(configuration(), logger, true));
                String body = new ObjectMapper().writeValueAsString(Map.of("specUrlOrPayload", spec));
                CapturingResponseWriter responseWriter = new CapturingResponseWriter();
                httpState.handle(request("/mockserver/openapi").withMethod("PUT").withBody(body), responseWriter, false);
                if (responseWriter.written.await(60, TimeUnit.SECONDS)) {
                    System.out.println(ANSWERED + responseWriter.response.getStatusCode() + " " + responseWriter.response.getBodyAsString());
                }
                httpState.stop();
                System.exit(0);
            }
            try {
                OpenAPIParser.loadOpenAPI(spec, logger, configuration());
                System.out.println(LOADED);
            } catch (IllegalArgumentException exception) {
                System.out.println(REJECTED + exception.getMessage());
            }
        }
    }

    private static class CapturingResponseWriter extends ResponseWriter {
        private final CountDownLatch written = new CountDownLatch(1);
        private volatile HttpResponse response;

        CapturingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(HttpRequest request, HttpResponse response) {
            this.response = response;
            written.countDown();
        }
    }
}
