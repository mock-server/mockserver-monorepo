package org.mockserver.openapi;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.cache.LRUCache;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.test.RetainedHeap;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;

/**
 * The cached spec parses and compiled schemas are weighed by the heap they hold, and those used within the TTL are kept
 * whatever they weigh together, with a WARN once for each key added while over the budget. Measured in a fresh JVM with
 * a small heap, as the budgets are shares of the heap and this JVM's is large and shared with other tests.
 */
public class ParsedSchemaCacheBudgetTest {

    private static final int SPECS = 4;
    private static final int SCHEMAS = 40;
    private static final String WARNING = "openAPICacheHeapPercentage allows";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldWeighACachedSpecParseAtAboutTheHeapItHolds() throws Exception {
        // when
        Measured measured = measuredWithinASmallHeap("weigh", "-Xmx256m");

        // then: the cache weighs a parse at about the heap it holds, many times its text
        long perSpec = measured.get("measured");
        RetainedHeap.assertEstimateCovers("a cached spec parse", measured.get("estimate"), perSpec, 0.8);
        assertThat(measured.get("estimate"), lessThan(2 * perSpec));
        assertThat(perSpec, greaterThan(500L * measured.get("characters")));
    }

    @Test
    public void shouldKeepSpecsInUseCachedWhenTogetherTheyAreOverTheBudgetAndWarnOnceForEach() throws Exception {
        // when: specs that together are over an eighth of the heap are loaded, then used again
        Measured measured = measuredWithinASmallHeap("specs", "-Xmx256m");

        // then: every one stays cached and none is parsed again
        assertThat(measured.get("weight"), greaterThan(measured.get("maxMemory") / 8));
        assertThat(measured.get("entries"), is((long) SPECS));
        assertThat(measured.get("reparsed"), is(0L));
        // and one WARN names the property: the second spec added over the budget within five minutes logs none, nor does using or adding again a spec warned of
        assertThat(measured.logged, measured.warningsBefore("used"), is(1));
        assertThat(measured.logged, measured.warningsAfter("used"), is(0));
        assertThat(measured.logged, measured.logged, containsString("raise the maximum heap (a spec the size of GitHub's REST API needs about 1 GB) or openAPICacheHeapPercentage"));
    }

    @Test
    public void shouldKeepCompiledSchemasInUseCachedWhenTogetherTheyAreOverTheBudget() throws Exception {
        // when
        Measured measured = measuredWithinASmallHeap("schemas", "-Xmx256m");

        // then
        assertThat(SCHEMAS * measured.get("measured"), greaterThan(3 * measured.get("maxMemory") / 32));
        assertThat(measured.get("weight"), greaterThan(measured.get("maxMemory") / 32));
        assertThat(measured.get("entries"), is((long) SCHEMAS));
        assertThat(measured.logged, measured.warningsBefore("used"), greaterThan(0));
    }

    @Test
    public void shouldKeepASpecParseCachedWhenItAloneIsOverTheBudget() throws Exception {
        // when: a heap so small that one parse is over an eighth of it
        Measured measured = measuredWithinASmallHeap("heavySpec", "-Xmx96m");

        // then: it is still cached, alongside the spec before it, so it is not parsed again for each use
        assertThat(measured.get("weight"), greaterThan(measured.get("maxMemory") / 8));
        assertThat(measured.get("cached"), is(1L));
        assertThat(measured.get("entries"), is(2L));
    }

    @Test
    public void shouldKeepACompiledSchemaCachedWhenItAloneIsOverTheBudget() throws Exception {
        // when: a heap so small that one compiled schema is over a thirty-second of it
        Measured measured = measuredWithinASmallHeap("heavySchema", "-Xmx96m");

        // then
        assertThat(measured.get("weight"), greaterThan(measured.get("maxMemory") / 32));
        assertThat(measured.get("entries"), is(1L));
    }

    /**
     * A 3.0 YAML spec whose one schema of {@code properties} properties is aliased {@code aliases} times, titled
     * {@code index} so each is distinct.
     */
    static String aliasedSpec(int index, int aliases, int properties) {
        StringBuilder yaml = new StringBuilder("openapi: 3.0.3\ninfo: {title: t").append(index).append(", version: '1'}\npaths:\n  /x:\n    post:\n      operationId: x\n")
            .append("      requestBody: {content: {application/json: {schema: {$ref: '#/components/schemas/A0'}}}}\n      responses: {'200': {description: ok}}\n")
            .append("components:\n  schemas:\n    A0: &a\n      type: object\n      properties:\n");
        for (int property = 0; property < properties; property++) {
            yaml.append("        prop").append(property).append(": {type: string, description: d").append(property).append("}\n");
        }
        for (int alias = 1; alias < aliases; alias++) {
            yaml.append("    A").append(alias).append(": *a\n");
        }
        return yaml.toString();
    }

    /**
     * A schema of {@code subschemas} empty subschemas, which compiles to many times its text, described by {@code index}.
     */
    static String emptySubschemas(int index, int subschemas) {
        StringBuilder schema = new StringBuilder("{\"description\":\"").append(index).append("\",\"anyOf\":[");
        for (int subschema = 0; subschema < subschemas; subschema++) {
            schema.append(subschema > 0 ? "," : "").append("{}");
        }
        return schema.append("]}").toString();
    }

    private static final class Measured {
        private final Map<String, Long> values;
        private final String logged;

        private Measured(Map<String, Long> values, String logged) {
            this.values = values;
            this.logged = logged;
        }

        private long get(String name) {
            assertThat(logged, values.containsKey(name), is(true));
            return values.get(name);
        }

        private int warningsBefore(String phase) {
            return count(logged.substring(0, phaseStart(phase)));
        }

        private int warningsAfter(String phase) {
            return count(logged.substring(phaseStart(phase)));
        }

        private int phaseStart(String phase) {
            int start = logged.indexOf(Probe.PHASE + phase);
            assertThat(logged, start, greaterThan(-1));
            return start;
        }

        private static int count(String text) {
            int count = 0;
            for (int index = text.indexOf(WARNING); index >= 0; index = text.indexOf(WARNING, index + 1)) {
                count++;
            }
            return count;
        }
    }

    private Measured measuredWithinASmallHeap(String what, String maxHeap) throws Exception {
        Path output = temporaryFolder.newFile().toPath();
        ProcessBuilder processBuilder = new ProcessBuilder(List.of(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            maxHeap,
            "-XX:+ExitOnOutOfMemoryError",
            "-Dmockserver.logLevel=WARN",
            "-cp", System.getProperty("java.class.path"),
            Probe.class.getName(),
            what
        )).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        boolean exited = process.waitFor(240, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
        }
        String logged = Files.readString(output);
        assertThat(logged, exited, is(true));
        assertThat(logged, process.exitValue(), is(0));
        Map<String, Long> measured = new HashMap<>();
        for (String line : logged.split("\\R")) {
            if (line.startsWith(Probe.MEASURED)) {
                String[] keyAndValue = line.substring(Probe.MEASURED.length()).split("=");
                measured.put(keyAndValue[0], Long.parseLong(keyAndValue[1]));
            }
        }
        return new Measured(measured, logged);
    }

    public static class Probe {
        static final String MEASURED = "measured: ";
        static final String PHASE = "phase: ";
        private static final MockServerLogger LOGGER = new MockServerLogger(Probe.class);

        public static void main(String[] arguments) {
            print("maxMemory", Runtime.getRuntime().maxMemory());
            switch (arguments[0]) {
                case "weigh" -> measureWeight();
                case "specs" -> measureSpecs();
                case "heavySpec" -> measureHeavySpec();
                case "heavySchema" -> measureHeavySchema();
                default -> measureSchemas();
            }
        }

        private static void measureWeight() {
            print("characters", aliasedSpec(0, 120, 200).length());
            print("measured", RetainedHeap.measurePerInstance(index -> {
                String spec = aliasedSpec(index, 120, 200);
                OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, LOGGER, null);
                OpenAPIParser.clearCache(spec);
                return loaded;
            }, 4));
            LRUCache.clearAllCaches();
            OpenAPIParser.loadOpenAPI(aliasedSpec(-1, 120, 200), LOGGER, null);
            print("estimate", OpenAPIParser.specCacheBytes());
        }

        private static void measureSpecs() {
            List<String> specs = new ArrayList<>();
            List<OpenAPIParser.LoadedSpec> loaded = new ArrayList<>();
            for (int index = 0; index < SPECS; index++) {
                specs.add(aliasedSpec(index, 120, 200));
                loaded.add(OpenAPIParser.loadOpenAPI(specs.get(index), LOGGER, null));
            }
            phase("used");
            int reparsed = 0;
            for (int index = 0; index < SPECS; index++) {
                reparsed += OpenAPIParser.loadOpenAPI(specs.get(index), LOGGER, null) == loaded.get(index) ? 0 : 1;
            }
            // the last spec, already warned of, added again while still over the budget
            OpenAPIParser.clearCache(specs.get(SPECS - 1));
            OpenAPIParser.loadOpenAPI(specs.get(SPECS - 1), LOGGER, null);
            print("reparsed", reparsed);
            print("weight", OpenAPIParser.specCacheBytes());
            print("entries", OpenAPIParser.specCacheEntries());
        }

        private static void measureHeavySpec() {
            OpenAPIParser.loadOpenAPI(aliasedSpec(0, 60, 200), LOGGER, null);
            String heavy = aliasedSpec(1, 120, 200);
            OpenAPIParser.loadOpenAPI(heavy, LOGGER, null);
            print("weight", OpenAPIParser.specCacheBytes());
            print("cached", OpenAPIParser.isCached(heavy) ? 1 : 0);
            print("entries", OpenAPIParser.specCacheEntries());
        }

        private static void measureSchemas() {
            print("measured", RetainedHeap.measurePerInstance(index -> {
                JsonSchemaValidator validator = new JsonSchemaValidator(LOGGER, emptySubschemas(index, 5_000));
                validator.isValid("{}", false);
                return validator;
            }, 4));
            LRUCache.clearAllCaches();
            for (int index = 0; index < SCHEMAS; index++) {
                JsonSchemaValidator.cachedJsonSchemaValidator(LOGGER, emptySubschemas(1_000 + index, 5_000)).isValid("{}", false);
            }
            phase("used");
            print("weight", JsonSchemaValidator.compiledSchemaCacheBytes());
            print("entries", JsonSchemaValidator.compiledSchemaCacheEntries());
        }

        private static void measureHeavySchema() {
            JsonSchemaValidator.cachedJsonSchemaValidator(LOGGER, emptySubschemas(0, 50_000)).isValid("{}", false);
            print("weight", JsonSchemaValidator.compiledSchemaCacheBytes());
            print("entries", JsonSchemaValidator.compiledSchemaCacheEntries());
        }

        private static void phase(String name) {
            System.out.println(PHASE + name);
        }

        private static void print(String name, long value) {
            System.out.println(MEASURED + name + "=" + value);
        }
    }
}
