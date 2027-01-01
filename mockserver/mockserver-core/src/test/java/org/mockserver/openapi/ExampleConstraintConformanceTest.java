package org.mockserver.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.ExampleWorkCounts;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Generates the response example of a schema with each constraint the example generators must honour, in an
 * OpenAPI 3.0 and a 3.1 spec (whose schemas take different paths through {@code ExampleBuilder}), with and
 * without realistic values, and checks it with {@link OpenAPIResponseValidator} against the same spec.
 */
public class ExampleConstraintConformanceTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final MockServerLogger QUIET_LOGGER = new MockServerLogger(Configuration.configuration(), ExampleConstraintConformanceTest.class) {
        @Override
        public void logEvent(LogEntry logEntry) {
        }
    };

    private static final String EMOJI = "\uD83D\uDE00";
    private static final Map<String, String> SCHEMAS = new LinkedHashMap<>();

    static {
        SCHEMAS.put("stringMinLength", "{\"type\":\"string\",\"minLength\":40}");
        SCHEMAS.put("stringMaxLength", "{\"type\":\"string\",\"maxLength\":3}");
        SCHEMAS.put("stringMaxLengthZero", "{\"type\":\"string\",\"maxLength\":0}");
        SCHEMAS.put("passwordMaxLength", "{\"type\":\"string\",\"format\":\"password\",\"maxLength\":4}");
        SCHEMAS.put("emailMaxLength", "{\"type\":\"string\",\"format\":\"email\",\"maxLength\":10}");
        SCHEMAS.put("emailMinLength", "{\"type\":\"string\",\"format\":\"email\",\"minLength\":90}");
        // a pattern-made value whose length fit falls next to an emoji, which counts as one character
        SCHEMAS.put("emailPatternEmojiMaxLength", "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"^abc" + EMOJI + "x\",\"maxLength\":10}");
        SCHEMAS.put("emailPatternEmojiMinLength", "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"^abc" + EMOJI + "\",\"minLength\":90}");
        SCHEMAS.put("ipv4", "{\"type\":\"string\",\"format\":\"ipv4\"}");
        SCHEMAS.put("ipv6", "{\"type\":\"string\",\"format\":\"ipv6\"}");
        SCHEMAS.put("uri", "{\"type\":\"string\",\"format\":\"uri\"}");
        SCHEMAS.put("uriMaxLength", "{\"type\":\"string\",\"format\":\"uri\",\"maxLength\":8}");
        SCHEMAS.put("uriMinLength", "{\"type\":\"string\",\"format\":\"uri\",\"minLength\":60}");
        SCHEMAS.put("hostname", "{\"type\":\"string\",\"format\":\"hostname\"}");
        SCHEMAS.put("hostnameMaxLength", "{\"type\":\"string\",\"format\":\"hostname\",\"maxLength\":5}");
        SCHEMAS.put("hostnameMinLength", "{\"type\":\"string\",\"format\":\"hostname\",\"minLength\":100}");
        SCHEMAS.put("dateTimePattern", "{\"type\":\"string\",\"format\":\"date-time\",\"pattern\":\"^2030-\"}");
        SCHEMAS.put("datePattern", "{\"type\":\"string\",\"format\":\"date\",\"pattern\":\"^2031-0[1-9]\"}");
        SCHEMAS.put("dateTimePatternMatchingSample", "{\"type\":\"string\",\"format\":\"date-time\",\"pattern\":\"T\"}");
        SCHEMAS.put("emailPattern", "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"^user\"}");
        SCHEMAS.put("decimalPatternMinLength", "{\"type\":\"string\",\"pattern\":\"^-?\\\\d+(\\\\.\\\\d+)?$\",\"minLength\":250}");
        SCHEMAS.put("decimalPatternMaxLength", "{\"type\":\"string\",\"pattern\":\"^-?\\\\d+(\\\\.\\\\d+)?$\",\"maxLength\":2}");
        SCHEMAS.put("slugPatternMinLength", "{\"type\":\"string\",\"pattern\":\"^[a-z0-9]+(-[a-z0-9]+)*$\",\"minLength\":10300}");
        SCHEMAS.put("slugPatternMaxLength", "{\"type\":\"string\",\"pattern\":\"^[a-z0-9]+(-[a-z0-9]+)*$\",\"maxLength\":3}");
        SCHEMAS.put("digitsPatternMinLength", "{\"type\":\"string\",\"pattern\":\"^[0-9]+$\",\"minLength\":150}");
        SCHEMAS.put("emailPatternMinLength", "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"^[a-z]{1,10}(\\\\.[a-z]{1,10})?@[a-z]{1,10}\\\\.(com|org)$\",\"minLength\":30}");
        SCHEMAS.put("integerNegativeMaximum", "{\"type\":\"integer\",\"maximum\":-5}");
        SCHEMAS.put("int64NegativeMaximum", "{\"type\":\"integer\",\"format\":\"int64\",\"maximum\":-5}");
        SCHEMAS.put("numberNegativeMaximum", "{\"type\":\"number\",\"maximum\":-0.5}");
        SCHEMAS.put("doubleNegativeMaximum", "{\"type\":\"number\",\"format\":\"double\",\"maximum\":-3}");
        SCHEMAS.put("integerMultipleOf", "{\"type\":\"integer\",\"multipleOf\":7}");
        SCHEMAS.put("integerMultipleOfWithMinimum", "{\"type\":\"integer\",\"multipleOf\":7,\"minimum\":10,\"maximum\":20}");
        SCHEMAS.put("integerMultipleOfFraction", "{\"type\":\"integer\",\"multipleOf\":1.5,\"minimum\":1}");
        SCHEMAS.put("int32MultipleOf", "{\"type\":\"integer\",\"format\":\"int32\",\"multipleOf\":5,\"minimum\":1}");
        SCHEMAS.put("numberMultipleOf", "{\"type\":\"number\",\"multipleOf\":0.25}");
        SCHEMAS.put("doubleMultipleOf", "{\"type\":\"number\",\"format\":\"double\",\"multipleOf\":0.4}");
        SCHEMAS.put("floatMultipleOf", "{\"type\":\"number\",\"format\":\"float\",\"multipleOf\":0.5}");
        SCHEMAS.put("uniqueIntegers", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"integer\"}}");
        SCHEMAS.put("uniqueBoundedIntegers", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":2}}");
        SCHEMAS.put("uniqueNumbers", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"number\",\"minimum\":1,\"maximum\":1.5}}");
        SCHEMAS.put("uniqueStrings", "{\"type\":\"array\",\"minItems\":12,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"maxLength\":4}}");
        SCHEMAS.put("uniqueEnum", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"enum\":[\"a\",\"b\",\"c\"]}}");
        SCHEMAS.put("uniqueUuids", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"uuid\"}}");
        SCHEMAS.put("uniqueDates", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"date\"}}");
        SCHEMAS.put("uniqueDateTimes", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"date-time\"}}");
        SCHEMAS.put("uniqueEmails", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"email\"}}");
        SCHEMAS.put("uniqueIpv4", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"ipv4\"}}");
        SCHEMAS.put("uniqueBooleans", "{\"type\":\"array\",\"minItems\":2,\"uniqueItems\":true,\"items\":{\"type\":\"boolean\"}}");
        SCHEMAS.put("minItemsSeven", "{\"type\":\"array\",\"minItems\":7,\"items\":{\"type\":\"string\"}}");
        SCHEMAS.put("minItemsThousand", "{\"type\":\"array\",\"minItems\":1000,\"items\":{\"type\":\"integer\"}}");
        SCHEMAS.put("minItemsAboveMaxItems", "{\"type\":\"array\",\"minItems\":7,\"maxItems\":9,\"items\":{\"type\":\"string\"}}");
        SCHEMAS.put("uniqueHostnames", "{\"type\":\"array\",\"minItems\":5,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"hostname\"}}");
        SCHEMAS.put("uniqueUris", "{\"type\":\"array\",\"minItems\":5,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"uri\"}}");
        SCHEMAS.put("uniqueIpv6", "{\"type\":\"array\",\"minItems\":5,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"ipv6\"}}");
        SCHEMAS.put("uniqueIpv4Past255", "{\"type\":\"array\",\"minItems\":300,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"ipv4\"}}");
        SCHEMAS.put("uniqueEmailsMaxLength", "{\"type\":\"array\",\"minItems\":20,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"email\",\"maxLength\":10}}");
        SCHEMAS.put("uniqueEmojiLength", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"pattern\":\"^a" + EMOJI + "\",\"minLength\":3,\"maxLength\":3}}");
        SCHEMAS.put("uniqueMaxLengthOne", "{\"type\":\"array\",\"minItems\":40,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"maxLength\":1}}");
        SCHEMAS.put("uniqueDateTimesWithPattern", "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"date-time\",\"pattern\":\"^2030-\"}}");
        SCHEMAS.put("maxProperties", "{\"type\":\"object\",\"maxProperties\":1,\"properties\":{\"a\":{\"type\":\"string\"},\"b\":{\"type\":\"string\"},\"c\":{\"type\":\"string\"}}}");
        SCHEMAS.put("maxPropertiesKeepsRequired", "{\"type\":\"object\",\"maxProperties\":2,\"required\":[\"c\"],\"properties\":{\"a\":{\"type\":\"string\"},\"b\":{\"type\":\"string\"},\"c\":{\"type\":\"string\"}}}");
        SCHEMAS.put("maxPropertiesWithAdditional", "{\"type\":\"object\",\"maxProperties\":2,\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":{\"type\":\"integer\"}}");
    }

    @Test
    public void everyConstrainedExampleIsValidAgainstItsSchema() throws Exception {
        List<String> failures = new ArrayList<>();
        for (String version : List.of("3.0.3", "3.1.0")) {
            for (boolean realistic : List.of(false, true)) {
                Configuration configuration = Configuration.configuration().generateRealisticExampleValues(realistic);
                String spec = spec(version);
                Map<String, HttpResponse> responses = responses(spec, configuration);
                for (String operationId : SCHEMAS.keySet()) {
                    String where = "OpenAPI " + version + (realistic ? " realistic " : " default ") + operationId;
                    HttpResponse response = responses.get(operationId);
                    if (response == null || response.getBodyAsString() == null || response.getBodyAsString().isBlank()) {
                        failures.add(where + ": no example body");
                        continue;
                    }
                    List<String> errors = OpenAPIResponseValidator.validate(spec, operationId, response, QUIET_LOGGER, configuration);
                    if (!errors.isEmpty()) {
                        failures.add(where + ": " + response.getBodyAsString().replaceAll("\\s+", "") + " " + String.join("; ", errors).replaceAll("\\s+", " "));
                    }
                }
            }
        }
        assertThat(String.join("\n", failures), failures, empty());
    }

    @Test
    public void shouldGiveTheSameExamplesForTheSameSeed() throws Exception {
        for (String version : List.of("3.0.3", "3.1.0")) {
            for (boolean realistic : List.of(false, true)) {
                Configuration configuration = Configuration.configuration().generateRealisticExampleValues(realistic);
                String spec = spec(version);
                Map<String, String> first = bodies(responses(spec, configuration));
                Map<String, String> second = bodies(responses(spec, configuration));
                assertThat(second, is(first));
            }
        }
    }

    @Test
    public void shouldKeepRequiredPropertiesAndDeclarationOrderUnderMaxProperties() throws Exception {
        JsonNode body = JSON.readTree(responses(spec("3.0.3"), Configuration.configuration()).get("maxPropertiesKeepsRequired").getBodyAsString());
        List<String> names = new ArrayList<>();
        body.fieldNames().forEachRemaining(names::add);
        assertThat(names, contains("a", "c"));
    }

    @Test
    public void shouldHonourAMinItemsAboveTheOldCapOfFive() throws Exception {
        JsonNode body = JSON.readTree(responses(spec("3.0.3"), Configuration.configuration()).get("minItemsThousand").getBodyAsString());
        assertThat(body.size(), is(1000));
    }

    @Test
    public void shouldMakeDuplicateItemsDistinctInDefaultMode() throws Exception {
        JsonNode body = JSON.readTree(responses(spec("3.0.3"), Configuration.configuration()).get("uniqueIntegers").getBodyAsString());
        Set<String> items = new HashSet<>();
        body.forEach(item -> items.add(item.toString()));
        assertThat(body.toString(), items, hasSize(3));
        assertThat(body.toString(), is("[0,1,-1]"));
    }

    @Test
    public void shouldKeepTheConstraintsOfAnAllOfMemberInUniqueItems() throws Exception {
        // OpenAPI 3.0 gives no example for these items at all, so only 3.1 is checked
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"get\":{\"operationId\":\"x\",\"responses\":{\"200\":{\"description\":\"ok\","
            + "\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"allOf\":[{\"$ref\":\"#/components/schemas/Str5\"}]}}}}}}}}},"
            + "\"components\":{\"schemas\":{\"Str5\":{\"type\":\"string\",\"maxLength\":5}}}}";
        for (boolean realistic : List.of(false, true)) {
            Configuration configuration = Configuration.configuration().generateRealisticExampleValues(realistic);
            HttpResponse response = responses(spec, configuration).get("x");
            assertThat(response.getBodyAsString(), JSON.readTree(response.getBodyAsString()).size(), is(3));
            assertThat(response.getBodyAsString(), OpenAPIResponseValidator.validate(spec, "x", response, QUIET_LOGGER, configuration), empty());
        }
    }

    // nested repeats of an empty group: the pattern check refuses to run it, and RgxGen visits about a million nodes to generate it
    private static final String JUST_UNDER_ONE_CHECK = "{\"type\":\"string\",\"pattern\":\"(?:(?:){1000}){998}z$\",\"minLength\":2000}";
    // steps without reading just under one check, so the check may run it, but not at each of its 2001 starting places
    private static final String LOOPS_JUST_UNDER_ONE_CHECK = "{\"type\":\"string\",\"pattern\":\"(?:){999990}z$\",\"minLength\":2000}";

    @Test(timeout = 30_000)
    public void shouldImportManyOperationsWhosePatternsLoopWithoutReading() throws Exception {
        StringBuilder paths = new StringBuilder();
        for (int operation = 0; operation < 40; operation++) {
            paths.append(operation > 0 ? "," : "").append("\"/x").append(operation).append("\":{\"get\":{\"operationId\":\"x").append(operation)
                .append("\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":").append(LOOPS_JUST_UNDER_ONE_CHECK).append("}}}}}}");
        }
        String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{" + paths + "}}";
        long refusedBefore = ExampleWorkCounts.patternChecksRefusedUpFront();
        long runBefore = ExampleWorkCounts.patternChecksRun();
        assertThat(new OpenAPIConverter(QUIET_LOGGER, Configuration.configuration()).buildExpectations(spec, null), hasSize(40));
        // java.util.regex loops a million times at each starting place before it reads, so each check is charged in full and never run
        assertThat(ExampleWorkCounts.patternChecksRun() - runBefore, is(0L));
        assertThat(ExampleWorkCounts.patternChecksRefusedUpFront() - refusedBefore, greaterThanOrEqualTo(40L));
    }

    // 980 characters outside Latin-1, each its own item when java.util.regex matches a code point against the class
    private static final String LARGE_CLASS = java.util.stream.IntStream.range(0x4e00, 0x4e00 + 980)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();

    // a billion RgxGen steps that generate nothing, too few for the time limits below to catch, so it is counted
    private static final String PAST_THE_GENERATION_CAP = "{\"type\":\"string\",\"pattern\":\"(?:(?:(?:){1000}){1000}){1000}y\",\"minLength\":10}";

    private static final List<String> BACKTRACKING_SCHEMAS = List.of(
        "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"pattern\":\"^([A-Za-z]+ ?){1,50}$\",\"default\":\"Lorem ipsum dolor sit amet consectetur adip\"}}",
        "{\"type\":\"string\",\"pattern\":\"^([a-z]+ ?){1,40}\\\\.$\",\"minLength\":5000}",
        PAST_THE_GENERATION_CAP,
        "{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"format\":\"email\",\"default\":\"a@" + "b.".repeat(50_000) + "c d\"}}",
        JUST_UNDER_ONE_CHECK,
        "{\"type\":\"array\",\"minItems\":5,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"pattern\":\"(?:(?:){1000}){998}z$\",\"default\":\"aaaaz\"}}",
        "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"(?x)(?:(?:(?:) {1000}) {1000}) {1000}y\"}",
        "{\"type\":\"string\",\"pattern\":\"[\\\\Q[\\\\E]?(?:(?:(?:){1000}){1000}){100}z]\",\"minLength\":10}",
        "{\"type\":\"string\",\"pattern\":\"\\\\c[?(?:(?:(?:){1000}){1000}){100}z\",\"minLength\":10}",
        "{\"type\":\"object\",\"properties\":{" + java.util.stream.IntStream.rangeClosed(1, 12)
            .mapToObj(property -> "\"p" + property + "\":{\"type\":\"string\",\"pattern\":\"(?:a(?:(?:){25}){27})*z$\",\"minLength\":1400}")
            .collect(java.util.stream.Collectors.joining(",")) + "}}",
        "{\"type\":\"string\",\"pattern\":\"" + "(?:)?".repeat(40) + "\\\\z\",\"minLength\":10}",
        "{\"type\":\"string\",\"pattern\":\"" + "(|)".repeat(40) + "\\\\z\",\"minLength\":10}",
        "{\"type\":\"string\",\"pattern\":\"" + "()??".repeat(40) + "\\\\z\",\"minLength\":10}",
        "{\"type\":\"array\",\"minItems\":5,\"uniqueItems\":true,\"items\":{\"type\":\"string\",\"pattern\":\"" + "(?:)?".repeat(40) + "\\\\z\",\"default\":\"a\"}}",
        "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"(?:[b" + LARGE_CLASS + "]?){2000}42\",\"minLength\":40}",
        "{\"type\":\"string\",\"format\":\"email\",\"pattern\":\"(?:[b" + LARGE_CLASS + "]?){200}42\",\"minLength\":40}"
    );

    private static long timeLimitMillis(String schema) {
        // the 100 KB email default is checked by a linear scan, so it has a tighter limit than the regex cases
        return schema.contains("\"format\":\"email\"") ? 1_000L : 5_000L;
    }

    // these schemas each reach a different bound, so no one count covers them; CPU time, unlike wall time, is not inflated by a busy machine
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private static long cpuMillisSince(long startNanos) {
        return (THREADS.getCurrentThreadCpuTime() - startNanos) / 1_000_000;
    }

    @Test(timeout = 30_000)
    public void shouldImportSchemasWhosePatternsBacktrackExponentially() throws Exception {
        assertThat(THREADS.isCurrentThreadCpuTimeSupported(), is(true));
        for (String schema : BACKTRACKING_SCHEMAS) {
            for (boolean realistic : List.of(false, true)) {
                long start = THREADS.getCurrentThreadCpuTime();
                String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"get\":{\"operationId\":\"x\",\"responses\":{\"200\":{\"description\":\"ok\","
                    + "\"content\":{\"application/json\":{\"schema\":" + schema + "}}}}}}}}";
                List<Expectation> expectations = new OpenAPIConverter(QUIET_LOGGER, Configuration.configuration().generateRealisticExampleValues(realistic)).buildExpectations(spec, null);
                assertThat(expectations, hasSize(1));
                assertThat(expectations.get(0).getHttpResponse().getBodyAsString(), not(emptyOrNullString()));
                assertThat(schema, cpuMillisSince(start), lessThan(timeLimitMillis(schema)));
            }
        }
    }

    @Test(timeout = 30_000)
    public void shouldSynthesizeSchemasWhosePatternsBacktrackExponentially() {
        assertThat(THREADS.isCurrentThreadCpuTimeSupported(), is(true));
        for (String schema : BACKTRACKING_SCHEMAS) {
            for (boolean realistic : List.of(false, true)) {
                long start = THREADS.getCurrentThreadCpuTime();
                String body = new JsonSchemaResponseSynthesizer(QUIET_LOGGER, Configuration.configuration().generateRealisticExampleValues(realistic)).synthesizeResponse(schema);
                assertThat(body, not(emptyOrNullString()));
                assertThat(schema, cpuMillisSince(start), lessThan(timeLimitMillis(schema)));
            }
        }
    }

    @Test(timeout = 30_000)
    public void shouldRefuseToGenerateAPatternWhoseRepeatsLoopPastTheCap() throws Exception {
        String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"get\":{\"operationId\":\"x\",\"responses\":{\"200\":{\"description\":\"ok\","
            + "\"content\":{\"application/json\":{\"schema\":" + PAST_THE_GENERATION_CAP + "}}}}}}}}";
        for (boolean realistic : List.of(false, true)) {
            Configuration configuration = Configuration.configuration().generateRealisticExampleValues(realistic);
            long refusedBefore = ExampleWorkCounts.patternGenerationsRefused();
            assertThat(new OpenAPIConverter(QUIET_LOGGER, configuration).buildExpectations(spec, null), hasSize(1));
            assertThat(ExampleWorkCounts.patternGenerationsRefused() - refusedBefore, greaterThanOrEqualTo(1L));
            refusedBefore = ExampleWorkCounts.patternGenerationsRefused();
            assertThat(new JsonSchemaResponseSynthesizer(QUIET_LOGGER, configuration).synthesizeResponse(PAST_THE_GENERATION_CAP), not(emptyOrNullString()));
            assertThat(ExampleWorkCounts.patternGenerationsRefused() - refusedBefore, greaterThanOrEqualTo(1L));
        }
    }

    @Test(timeout = 60_000)
    public void shouldImportManyItemsSharingAPatternWhoseLengthFitIsRefused() throws Exception {
        // 190 classes, so a fit is charged more than one check, and items that can never reach their minLength
        String classes = java.util.stream.IntStream.range(0, 190).mapToObj(index -> "[" + (char) (0x5000 + index) + "x]")
            .collect(java.util.stream.Collectors.joining("|"));
        StringBuilder paths = new StringBuilder();
        for (int operation = 0; operation < 20; operation++) {
            paths.append(operation > 0 ? "," : "").append("\"/x").append(operation).append("\":{\"get\":{\"operationId\":\"x").append(operation)
                .append("\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/L\"}}}}}}}");
        }
        String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{" + paths + "},\"components\":{\"schemas\":{\"L\":"
            + "{\"type\":\"array\",\"minItems\":90000,\"items\":{\"type\":\"string\",\"pattern\":\"^(?:(?:" + classes + ")y?){1,2}$\",\"minLength\":200}}}}}";
        long parsedBefore = ExampleWorkCounts.lengthFitPatternsParsed();
        long compiledBefore = ExampleWorkCounts.lengthFitPatternsCompiled();
        List<Expectation> expectations = new OpenAPIConverter(QUIET_LOGGER, Configuration.configuration()).buildExpectations(spec, null);
        assertThat(expectations, hasSize(20));
        assertThat(JSON.readTree(expectations.get(0).getHttpResponse().getBodyAsString()).size(), is(90000));
        // 1,800,000 refused fits of one pattern, which must not parse it again for each item; a test on another
        // thread that clears the shared pattern cache can make it parse again, but only once per clear
        assertThat(ExampleWorkCounts.lengthFitPatternsParsed() - parsedBefore, lessThan(1_000L));
        assertThat(ExampleWorkCounts.lengthFitPatternsCompiled() - compiledBefore, is(0L));
    }

    @Test
    public void shouldImportWhenAUniqueItemsPatternOverflowsTheStack() throws Exception {
        String items = "{\"type\":\"string\",\"pattern\":\"^([a-z0-9]|-)+$\",\"default\":\"" + "a".repeat(1200) + "\"}";
        String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/x\":{\"get\":{\"operationId\":\"x\",\"responses\":{\"200\":{\"description\":\"ok\","
            + "\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\",\"minItems\":3,\"uniqueItems\":true,\"items\":" + items + "}}}}}}}}}";
        List<Expectation> expectations = new ArrayList<>();
        Throwable[] failure = {null};
        // a small stack, so the regex overflows on the 1200-character variants as it does under -Xss1m
        Thread importer = new Thread(null, () -> {
            try {
                expectations.addAll(new OpenAPIConverter(QUIET_LOGGER, Configuration.configuration()).buildExpectations(spec, null));
            } catch (Throwable throwable) {
                failure[0] = throwable;
            }
        }, "small-stack-import", 256 * 1024);
        importer.start();
        importer.join();
        assertThat(String.valueOf(failure[0]), failure[0], nullValue());
        assertThat(expectations, hasSize(1));
        assertThat(JSON.readTree(expectations.get(0).getHttpResponse().getBodyAsString()).size(), is(3));
    }

    private static Map<String, HttpResponse> responses(String spec, Configuration configuration) {
        Map<String, HttpResponse> responses = new LinkedHashMap<>();
        for (Expectation expectation : new OpenAPIConverter(QUIET_LOGGER, configuration).buildExpectations(spec, null)) {
            responses.put(((org.mockserver.model.OpenAPIDefinition) expectation.getHttpRequest()).getOperationId(), expectation.getHttpResponse());
        }
        return responses;
    }

    private static Map<String, String> bodies(Map<String, HttpResponse> responses) {
        Map<String, String> bodies = new LinkedHashMap<>();
        responses.forEach((operationId, response) -> bodies.put(operationId, response.getBodyAsString()));
        return bodies;
    }

    private static String spec(String version) throws Exception {
        StringBuilder paths = new StringBuilder();
        for (Map.Entry<String, String> schema : SCHEMAS.entrySet()) {
            if (paths.length() > 0) {
                paths.append(',');
            }
            paths.append('"').append('/').append(schema.getKey()).append("\":{\"get\":{\"operationId\":\"").append(schema.getKey())
                .append("\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":").append(schema.getValue()).append("}}}}}}");
        }
        String spec = "{\"openapi\":\"" + version + "\",\"info\":{\"title\":\"constraints\",\"version\":\"1\"},\"paths\":{" + paths + "}}";
        // fail here, not in the converter, on a typo in a schema above
        JSON.readTree(spec);
        return spec;
    }
}
