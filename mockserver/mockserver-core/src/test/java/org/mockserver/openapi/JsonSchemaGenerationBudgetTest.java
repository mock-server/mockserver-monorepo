package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import org.apache.commons.lang3.StringUtils;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.load.LoadScenario;
import org.mockserver.load.LoadScenarioFromOpenAPI;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.ExampleBuilder;
import org.mockserver.openapi.examples.GeneratedExampleTooLargeException;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.openapi.examples.GenerationOptions;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.openapi.examples.models.Example;
import org.mockserver.openapi.examples.models.StringExample;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.slf4j.event.Level;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.model.HttpResponse.response;

/**
 * Schemas whose example would exhaust the heap are rejected while generating, quickly and with
 * bounded allocation; ordinary schemas generate exactly what they did before the budget existed.
 */
@SuppressWarnings("rawtypes")
public class JsonSchemaGenerationBudgetTest {

    // generous: a rejected run allocates a few MB at most, an unbounded one would allocate gigabytes
    private static final long MAX_ALLOCATED_BYTES = 256L * 1024 * 1024;

    private static final MockServerLogger LOGGER = new MockServerLogger(JsonSchemaGenerationBudgetTest.class);
    private static final ObjectWriter EXAMPLE_WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writer();

    private static final String TOO_LARGE_PATTERN = "{\"type\":\"string\",\"pattern\":\"^a{5000000}$\"}";
    private static final String TEN_THOUSAND_CHARACTERS = "\"" + "y".repeat(10_000) + "\"";
    private static final String BIG_COMPONENTS ="{\"schemas\":{\"Big\":{\"type\":\"string\",\"pattern\":\"a{900000}\"}}}";

    private final JsonSchemaResponseSynthesizer synthesizer = new JsonSchemaResponseSynthesizer(LOGGER);

    @Test(timeout = 30_000)
    public void shouldRejectArraysNestedTenDeep() {
        StringBuilder schema = new StringBuilder("{\"type\":\"integer\"}");
        for (int i = 0; i < 10; i++) {
            schema.insert(0, "{\"type\":\"array\",\"minItems\":5,\"items\":").append("}");
        }

        assertRejectedAsTooLarge(schema.toString(), "100000 values");
    }

    @Test(timeout = 30_000)
    public void shouldRejectArraysOfStringsNestedTenDeep() {
        StringBuilder schema = new StringBuilder("{\"type\":\"string\"}");
        for (int i = 0; i < 10; i++) {
            schema.insert(0, "{\"type\":\"array\",\"minItems\":5,\"items\":").append("}");
        }

        // each "some_string_value" costs 17 characters, so the character limit is reached first
        assertRejectedAsTooLarge(schema.toString(), "1000000 characters");
    }

    @Test(timeout = 30_000)
    public void shouldRejectFreeFormObjectsNestedSixDeep() {
        StringBuilder schema = new StringBuilder("{\"type\":\"integer\"}");
        for (int i = 0; i < 6; i++) {
            schema.insert(0, "{\"type\":\"object\",\"minProperties\":10,\"additionalProperties\":").append("}");
        }

        // the "additionalPropN" keys reach the character limit before the values reach the value limit
        assertRejectedAsTooLarge(schema.toString(), "1000000 characters");
    }

    @Test(timeout = 30_000)
    public void shouldRejectPatternWithLargeQuantifier() {
        assertRejectedAsTooLarge("{\"type\":\"string\",\"pattern\":\"^a{5000000}$\"}", "up to 5000000 characters");
    }

    @Test(timeout = 30_000)
    public void shouldRejectPatternWithNestedQuantifiers() {
        assertRejectedAsTooLarge("{\"type\":\"string\",\"pattern\":\"^((a{999}){999}){999}$\"}", "characters");
    }

    @Test(timeout = 30_000)
    public void shouldRejectPatternWithRepeatedBackReferences() {
        StringBuilder pattern = new StringBuilder("^(a{50000})");
        for (int i = 0; i < 25; i++) {
            pattern.append("\\\\1");
        }
        pattern.append("$");

        assertRejectedAsTooLarge("{\"type\":\"string\",\"pattern\":\"" + pattern + "\"}", "up to 1300000 characters");
    }

    @Test(timeout = 30_000)
    public void shouldRejectLongPropertyNamesUnderNestedArrays() {
        // just under Jackson's default 50000-character limit on a JSON name
        String longName = "n".repeat(45_000);
        String schema = "{\"type\":\"array\",\"minItems\":5,\"items\":{\"type\":\"array\",\"minItems\":5,\"items\":" +
            "{\"type\":\"array\",\"minItems\":5,\"items\":{\"type\":\"object\",\"properties\":{\"" + longName + "\":{\"type\":\"integer\"}}}}}}";

        assertRejectedAsTooLarge(schema, "1000000 characters");
    }

    @Test(timeout = 30_000)
    public void shouldNeverBuildAStringLongerThanTheBudgetForAHugeMaxLength() throws Exception {
        // realistic values: the length is drawn from [minLength, maxLength], clamped to the budget first
        long allocatedBefore = allocatedBytes();
        String generated = realistic("{\"type\":\"string\",\"maxLength\":2000000000}");
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(generated.length(), lessThanOrEqualTo(1_000_000 + 2));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 30_000)
    public void shouldRejectAMinLengthAboveTheBudgetWithoutBuildingIt() {
        long allocatedBefore = allocatedBytes();
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> realistic("{\"type\":\"string\",\"minLength\":2000000000}"));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(tooLarge.getMessage(), containsString("minLength of 2000000000"));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveAnOversizedOperationExampleUnsetAndImportTheOtherOperations() {
        String spec = openApi(
            operation("big", "application/json", "{\"type\":\"string\",\"pattern\":\"^a{5000000}$\"}") + "," +
                operation("small", "application/json", "{\"type\":\"integer\",\"minimum\":3,\"maximum\":3}"),
            "{}");

        List<Expectation> expectations = new OpenAPIConverter(LOGGER).buildExpectations(spec, null);

        assertThat(expectations.size(), is(2));
        assertThat(expectations.get(0).getHttpResponse().getBody(), nullValue());
        assertThat(expectations.get(1).getHttpResponse().getBodyAsString(), is("3"));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveAnXmlExampleUnsetWhenALongNameIsRepeatedAcrossNestedArrays() {
        // one 40000-character name becomes the start and end tag of each of the 15625 leaves
        assertXmlExampleLeftUnset("{\"type\":\"object\",\"properties\":{\"" + "n".repeat(40_000) + "\":" + nestedArrays(6, "{\"type\":\"integer\"}") + "}}");
    }

    @Test(timeout = 30_000)
    public void shouldLeaveAnXmlExampleUnsetWhenALongXmlNameIsRepeatedAcrossNestedArrays() {
        assertXmlExampleLeftUnset(nestedArrays(6, "{\"type\":\"integer\",\"xml\":{\"name\":\"" + "n".repeat(40_000) + "\"}}"));
    }

    @Test(timeout = 60_000)
    public void shouldFailAnImportWhoseExamplesTogetherExceedTheImportTotal() {
        // each example is within its own limit, but 400 of them would total 360000000 characters
        String spec = openApi(bigOperations(400), BIG_COMPONENTS);

        long allocatedBefore = allocatedBytes();
        // an IllegalArgumentException, so PUT /mockserver/openapi answers 400 with the message
        IllegalArgumentException tooLarge = assertThrows(IllegalArgumentException.class, () -> new OpenAPIConverter(LOGGER).buildExpectations(spec, null));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(tooLarge, instanceOf(GeneratedExampleTooLargeException.class));
        assertThat(((GeneratedExampleTooLargeException) tooLarge).isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("together they exceed the limit of 20000000 characters for one request or initializer file"));
        // the 22 examples built before the total is reached are themselves about 20000000 characters
        assertThat(allocated, lessThan(4 * MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 60_000)
    public void shouldImportOperationsWhoseExamplesTogetherStayWithinTheImportTotal() {
        // 22 x 900000 = 19800000 characters, just within the 20000000-character total
        List<Expectation> expectations = new OpenAPIConverter(LOGGER).buildExpectations(openApi(bigOperations(22), BIG_COMPONENTS), null);

        assertThat(expectations.size(), is(22));
        for (Expectation expectation : expectations) {
            // the JSON string value plus its two quotes
            assertThat(expectation.getHttpResponse().getBodyAsString().length(), is(900_002));
        }
    }

    @Test(timeout = 30_000)
    public void shouldGenerateTheSameStaticExampleAsBeforeTheBudget() {
        String schema = "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"format\":\"uuid\"},\"note\":{\"type\":\"string\",\"minLength\":12,\"maxLength\":40}," +
            "\"tags\":{\"type\":\"array\",\"minItems\":3,\"items\":{\"type\":\"string\",\"maxLength\":10}},\"count\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50}}}";

        // the tags are cut to their maxLength of 10, which the placeholder broke before the budget
        assertThat(synthesizer.synthesizeResponse(schema), is(
            "{\"id\":\"3fa85f64-5717-4562-b3fc-2c963f66afa6\",\"note\":\"some_string_value\",\"tags\":[\"some_strin\",\"some_strin\",\"some_strin\"],\"count\":1}"
        ));
    }

    @Test(timeout = 30_000)
    public void shouldGenerateTheSameRealisticExamplesAsBeforeTheBudget() throws Exception {
        assertThat(realistic(
            "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"format\":\"uuid\"},\"code\":{\"type\":\"string\",\"pattern\":\"^[A-Z]{3}-\\\\d{4}$\"}," +
                "\"note\":{\"type\":\"string\",\"minLength\":12,\"maxLength\":40},\"tags\":{\"type\":\"array\",\"minItems\":3,\"items\":{\"type\":\"string\",\"maxLength\":10}}," +
                "\"count\":{\"type\":\"integer\",\"minimum\":1,\"maximum\":50}}}"
        ), is(
            "{\"id\":\"bb0f1798-a377-4418-bfc9-945a02770b39\",\"code\":\"IAS-9040\",\"note\":\"labore eligendi dolore reiciendis\",\"tags\":[\"cupiditate\",\"cumque odi\",\"sequi\"],\"count\":2}"
        ));
        assertThat(realistic(
            "{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\",\"pattern\":\"(ab|cd){2,4}\"},\"minProperties\":4}"
        ), is(
            "{\"additionalProp1\":\"cdcdab\",\"additionalProp2\":\"abcdcd\",\"additionalProp3\":\"cdab\",\"additionalProp4\":\"abab\"}"
        ));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveAnOversizedParameterExampleUnset() {
        Parameter parameter = new Parameter().in("query").name("q").schema(new StringSchema().pattern("^a{5000000}$"));

        assertThat(OpenApiParameterExamples.getParameterExampleValue(parameter, null), nullValue());
        // a required parameter falls back to the placeholder used when no value can be derived
        assertThat(OpenApiParameterExamples.getParameterExampleValue(parameter.required(true), null), is("example"));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveAnOversizedLoadStepBodyUnsetAndGenerateTheOtherSteps() {
        String spec = openApi(postOperation("big", TOO_LARGE_PATTERN) + "," + postOperation("small", "{\"type\":\"integer\",\"minimum\":3,\"maximum\":3}"), "{}");

        LoadScenario scenario = LoadScenarioFromOpenAPI.generate("budget", spec, null, null, LOGGER);

        assertThat(scenario.getSteps().size(), is(2));
        assertThat(scenario.getSteps().get(0).getRequest().getBody(), nullValue());
        assertThat(scenario.getSteps().get(1).getRequest().getBodyAsString(), is("3"));
    }

    @Test(timeout = 60_000)
    public void shouldFailALoadScenarioWhoseBodiesTogetherExceedTheTotal() {
        String spec = openApi(IntStream.range(0, 30)
            .mapToObj(i -> postOperation("op" + i, "{\"$ref\":\"#/components/schemas/Big\"}"))
            .collect(Collectors.joining(",")), BIG_COMPONENTS);

        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> LoadScenarioFromOpenAPI.generate("budget", spec, null, null, LOGGER));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
    }

    @Test(timeout = 30_000)
    public void shouldSendAContractTestRequestWithoutAnAuthorExampleWhoseFormattedJsonIsTooLarge() {
        // 600 levels of nesting above 4000 keys: 40 KB of spec, but every key line is indented by 1200 spaces
        String example = "{\"a\":".repeat(600) +
            IntStream.range(0, 4000).mapToObj(i -> "\"k" + i + "\":0").collect(Collectors.joining(",", "{", "}")) +
            "}".repeat(600);
        String spec = openApi("\"/p\":{\"post\":{\"operationId\":\"op\"," +
            "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\"},\"example\":" + example + "}}}," +
            "\"responses\":{\"200\":{\"description\":\"ok\"}}}}", "{}");
        List<HttpRequest> sent = new java.util.ArrayList<>();

        long allocatedBefore = allocatedBytes();
        new OpenApiContractTest(LOGGER).runContractTests(spec, "http://localhost", null, request -> {
            sent.add(request);
            return response().withStatusCode(200);
        });
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(sent.size(), is(1));
        assertThat(sent.get(0).getBody(), nullValue());
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 30_000)
    public void shouldSendAContractTestRequestWithoutAnOversizedBody() {
        List<HttpRequest> sent = new java.util.ArrayList<>();

        new OpenApiContractTest(LOGGER).runContractTests(openApi(postOperation("big", TOO_LARGE_PATTERN), "{}"), "http://localhost", null, request -> {
            sent.add(request);
            return response().withStatusCode(200);
        });

        assertThat(sent.size(), is(1));
        assertThat(sent.get(0).getBody(), nullValue());
    }

    @Test(timeout = 30_000)
    public void shouldSkipAResiliencyMutationThatWouldBeLargerThanTheBudget() {
        // the maxLength+1 mutation would need a 2000000001-character string
        String spec = openApi(postOperation("op", "{\"type\":\"object\",\"properties\":{\"s\":{\"type\":\"string\",\"maxLength\":2000000000}}}"), "{}");

        long allocatedBefore = allocatedBytes();
        OpenApiResiliencyTest.ResiliencyTestReport report = new OpenApiResiliencyTest(LOGGER)
            .runResiliencyTests(spec, "http://localhost", null, request -> response().withStatusCode(400));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(report.getResults().stream().noneMatch(result -> result.getMutationType() == OpenApiResiliencyTest.MutationType.STRING_LENGTH_BOUNDARY_VIOLATION), is(true));
        assertThat(report.getResults().stream().anyMatch(result -> result.getMutationType() == OpenApiResiliencyTest.MutationType.TYPE_VIOLATION), is(true));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 60_000)
    public void shouldFailAnImportWhosePrettyPrintedExamplesTogetherExceedTheSerialisedTotal() {
        // 300 nested one-property objects are only ~600 values, but indentation makes each body ~180000 characters
        String spec = openApi(IntStream.range(0, 200)
            .mapToObj(i -> operation("op" + i, "application/json", "{\"$ref\":\"#/components/schemas/C0\"}"))
            .collect(Collectors.joining(",")), deepChainComponents(300));

        long allocatedBefore = allocatedBytes();
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> new OpenAPIConverter(LOGGER).buildExpectations(spec, null));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("limit of 20000000 serialised characters for one request or initializer file"));
        // the total stops the import after about 110 of the 200 bodies; depth is kept low for small test-thread stacks
        assertThat(allocated, lessThan(4 * MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 60_000)
    public void shouldShareOneImportTotalBetweenTheSpecsOfOneRequest() {
        GenerationBudget importTotal = GenerationBudget.newImportTotal(null);
        OpenAPIConverter converter = new OpenAPIConverter(LOGGER);

        // each spec keeps 12 x 900002 characters, within the total alone but not together
        assertThat(converter.buildExpectations(openApi(bigOperations(12), BIG_COMPONENTS), null, null, importTotal).size(), is(12));
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class,
            () -> converter.buildExpectations(openApi(bigOperations(12), BIG_COMPONENTS), null, null, importTotal));
        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(converter.buildExpectations(openApi(bigOperations(12), BIG_COMPONENTS), null, null, null).size(), is(12));
    }

    @Test(timeout = 60_000)
    public void shouldChargeAnAuthorExampleCopiedIntoEveryOperation() {
        // one 100000-character components/examples entry referenced by 300 operations is 30000000 kept characters
        String paths = IntStream.range(0, 300)
            .mapToObj(i -> "\"/op" + i + "\":{\"get\":{\"operationId\":\"op" + i + "\",\"responses\":{\"200\":{\"description\":\"ok\"," +
                "\"content\":{\"application/json\":{\"schema\":{\"type\":\"string\"},\"examples\":{\"big\":{\"$ref\":\"#/components/examples/Big\"}}}}}}}}")
            .collect(Collectors.joining(","));
        String spec = openApi(paths, "{\"examples\":{\"Big\":{\"value\":\"" + "x".repeat(100_000) + "\"}}}");

        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> new OpenAPIConverter(LOGGER).buildExpectations(spec, null));

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(tooLarge.getMessage(), containsString("serialised characters for one request or initializer file"));
    }

    @Test(timeout = 30_000)
    public void shouldStillExpandAuthorExampleRefsThatStayWithinTheBudget() {
        assertThat(onlyResponse(mediaTypeExampleSpec(2)).getBodyAsString(), is("[ [ \"x\", \"x\" ], [ \"x\", \"x\" ] ]"));
        assertThat(onlyResponse(schemaExampleSpec(2)).getBodyAsString(), is("[ [ [ \"x\", \"x\" ], [ \"x\", \"x\" ] ] ]"));
        assertThat(onlyResponse(headerExampleSpec(2)).getFirstHeader("X-Big"), is("[[[\"x\",\"x\"],[\"x\",\"x\"]]]"));
        assertThat(onlyResponse(reusedSchemaSpec(2)).getBodyAsString(), is("{\n  \"a\" : {\n    \"a\" : \"x\",\n    \"b\" : \"x\"\n  },\n  \"b\" : {\n    \"a\" : \"x\",\n    \"b\" : \"x\"\n  }\n}"));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetAMediaTypeExampleWhoseRefsDoubleAtEveryLevel() {
        // under 3 KB of spec that would expand to 2^26 copies
        assertBodyLeftUnset(mediaTypeExampleSpec(26));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetASchemaExampleWhoseRefsDoubleAtEveryLevel() {
        assertBodyLeftUnset(schemaExampleSpec(26));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetAHeaderExampleWhoseRefsDoubleAtEveryLevel() {
        long allocatedBefore = allocatedBytes();
        HttpResponse response = onlyResponse(headerExampleSpec(26));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(response.containsHeader("X-Big"), is(false));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetASchemaExampleWhoseSchemasAreReusedTwiceAtEveryLevel() {
        assertBodyLeftUnset(reusedSchemaSpec(26));
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetATextBodyExampleThatRepeatsALargeSharedString() {
        // 16384 references to one 10000-character string: 11 KB of spec, 160 MB of body
        assertLeftUnsetWithWarning(openApi(response200("\"content\":{\"text/plain\":{\"examples\":{\"a\":{\"$ref\":\"#/components/examples/e0\"}}}}"), doublingExamples(14, TEN_THOUSAND_CHARACTERS)), false);
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetAJsonBodyExampleThatRepeatsALargeSharedString() {
        // one example over its own limit is skipped, it does not fail the import
        assertLeftUnsetWithWarning(openApi(response200("\"content\":{\"application/json\":{\"examples\":{\"a\":{\"$ref\":\"#/components/examples/e0\"}}}}"), doublingExamples(14, TEN_THOUSAND_CHARACTERS)), false);
    }

    @Test(timeout = 30_000)
    public void shouldLeaveUnsetAHeaderExampleThatRepeatsALargeSharedString() {
        assertLeftUnsetWithWarning(openApi(response200("\"headers\":{\"X-Big\":{\"schema\":{\"type\":\"string\"},\"examples\":{\"a\":{\"value\":[{\"$ref\":\"#/components/examples/e0\"}]}}}}"), doublingExamples(14, TEN_THOUSAND_CHARACTERS)), true);
    }

    @Test(timeout = 30_000)
    public void shouldKeepTheTextOfAnAuthorExampleUnchanged() {
        String spec = openApi(response200("\"headers\":{\"X-Small\":{\"schema\":{\"type\":\"string\"},\"examples\":{\"a\":{\"value\":{\"k\":[1,\"two\",null]}}}}}," +
            "\"content\":{\"text/plain\":{\"examples\":{\"a\":{\"value\":{\"k\":[1,\"two\",null]}}}}}"), "{}");

        HttpResponse response = onlyResponse(spec);

        assertThat(response.getFirstHeader("X-Small"), is("{\"k\":[1,\"two\",null]}"));
        assertThat(response.getBodyAsString(), is("{\"k\":[1,\"two\",null]}"));
    }

    @Test(timeout = 60_000)
    public void shouldLeaveUnsetAnAuthorExampleWhosePrettyPrintedFormIsTooLargeAndImportTheOtherOperations() {
        // 5 KB of spec: 270 levels of nesting, so every line of the pretty-printed body is indented by over 540 spaces
        StringBuilder examples = new StringBuilder("{\"examples\":{");
        for (int i = 0; i < 30; i++) {
            String next = i < 29 ? "c" + (i + 1) : "e0";
            examples.append("\"c").append(i).append("\":{\"value\":");
            for (int level = 1; level <= 9; level++) {
                examples.append("{\"l").append(level).append("\":");
            }
            examples.append("{\"$ref\":\"#/components/examples/").append(next).append("\"}").append("}".repeat(9)).append("},");
        }
        // then 8192 leaves under objects that each hold two references to the next
        for (int i = 0; i < 13; i++) {
            String next = "{\"$ref\":\"#/components/examples/e" + (i + 1) + "\"}";
            examples.append("\"e").append(i).append("\":{\"value\":{\"a\":").append(next).append(",\"b\":").append(next).append("}},");
        }
        String components = examples.append("\"e13\":{\"value\":\"x\"}}}").toString();
        String paths = "\"/p\":{\"get\":{\"operationId\":\"op\",\"responses\":{\"200\":{\"description\":\"ok\"," +
            "\"content\":{\"application/json\":{\"examples\":{\"a\":{\"$ref\":\"#/components/examples/c0\"}}}}}}}}," +
            "\"/q\":{\"get\":{\"operationId\":\"other\",\"responses\":{\"200\":{\"description\":\"ok\"," +
            "\"content\":{\"application/json\":{\"example\":{\"ok\":true}}}}}}}";

        long allocatedBefore = allocatedBytes();
        List<Expectation> expectations = buildExpectingWarning(openApi(paths, components), "the specification's example would be too large, its serialised form exceeds the limit of 4000000 characters");
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(expectations.size(), is(2));
        assertThat(expectations.get(0).getHttpResponse().getBody(), nullValue());
        assertThat(expectations.get(1).getHttpResponse().getBodyAsString(), containsString("\"ok\" : true"));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 60_000)
    public void shouldServeALargeAuthorExampleThatIsNotRepeated() {
        // the spec's own examples are not counted, only what their $refs or reused schemas copy
        String array = IntStream.range(0, 150_000).mapToObj(String::valueOf).collect(Collectors.joining(",", "[", "]"));
        String text = "x".repeat(1_200_000);

        HttpResponse mediaTypeExample = onlyResponse(openApi(response200("\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},\"example\":" + array + "}}"), "{}"));
        HttpResponse schemaExample = onlyResponse(openApi(response200("\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"},\"example\":" + array + "}}}"), "{}"));
        HttpResponse textExample = onlyResponse(openApi(response200("\"content\":{\"text/plain\":{\"schema\":{\"type\":\"string\"},\"example\":\"" + text + "\"}}"), "{}"));
        HttpResponse generatedAroundExample = onlyResponse(openApi(response200("\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{" +
            "\"big\":{\"type\":\"string\",\"example\":\"" + text + "\"},\"n\":{\"type\":\"integer\"}}}}}"), "{}"));

        assertThat(StringUtils.countMatches(mediaTypeExample.getBodyAsString(), ","), is(149_999));
        assertThat(StringUtils.countMatches(schemaExample.getBodyAsString(), ","), is(149_999));
        assertThat(textExample.getBodyAsString(), is(text));
        assertThat(generatedAroundExample.getBodyAsString(), containsString("\"big\" : \"" + text + "\""));
    }

    @Test(timeout = 60_000)
    public void shouldFailAnImportWhoseExpandedAuthorExamplesTogetherExceedTheTotal() {
        // each operation's example expands to about 65000 values, within the limit for one example
        String paths = IntStream.range(0, 40)
            .mapToObj(i -> "\"/op" + i + "\":{\"get\":{\"operationId\":\"op" + i + "\",\"responses\":{\"200\":{\"description\":\"ok\"," +
                "\"content\":{\"application/json\":{\"examples\":{\"a\":{\"$ref\":\"#/components/examples/e0\"}}}}}}}}")
            .collect(Collectors.joining(","));
        String spec = openApi(paths, doublingExamples(14));

        long allocatedBefore = allocatedBytes();
        GeneratedExampleTooLargeException tooLarge = assertThrows(GeneratedExampleTooLargeException.class, () -> new OpenAPIConverter(LOGGER).buildExpectations(spec, null));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(tooLarge.isImportTotalExceeded(), is(true));
        assertThat(allocated, lessThan(4 * MAX_ALLOCATED_BYTES));
    }

    @Test(timeout = 60_000)
    public void shouldReportTheSharedTotalOnceForAnExpectationArray() {
        String entry = "{\"specUrlOrPayload\":" + openApi(bigOperations(12), BIG_COMPONENTS) + "}";

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
            () -> new ExpectationSerializer(LOGGER).deserializeArray("[" + entry + "," + entry + "," + entry + "]", false));

        assertThat(StringUtils.countMatches(failure.getMessage(), "generated examples would be too large"), is(1));
    }

    private static void assertLeftUnsetWithWarning(String spec, boolean header) {
        long allocatedBefore = allocatedBytes();
        List<Expectation> expectations = buildExpectingWarning(spec, "the specification's example expands too far through its references, past the limit of 1000000 characters");
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(expectations.size(), is(1));
        HttpResponse response = expectations.get(0).getHttpResponse();
        if (header) {
            assertThat(response.containsHeader("X-Big"), is(false));
        } else {
            assertThat(response.getBody(), nullValue());
        }
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    private static List<Expectation> buildExpectingWarning(String spec, String expectedReason) {
        MockServerLogger logger = mock(MockServerLogger.class);
        when(logger.isEnabledForInstance(any())).thenReturn(true);

        List<Expectation> expectations = new OpenAPIConverter(logger).buildExpectations(spec, null);

        ArgumentCaptor<LogEntry> logEntries = ArgumentCaptor.forClass(LogEntry.class);
        verify(logger, atLeastOnce()).logEvent(logEntries.capture());
        assertThat(logEntries.getAllValues().stream()
            .filter(entry -> entry.getLogLevel() == Level.WARN && entry.getMessageFormat().startsWith("leaving example"))
            .anyMatch(entry -> String.valueOf(entry.getArguments()[1]).contains(expectedReason)), is(true));
        return expectations;
    }

    private void assertBodyLeftUnset(String spec) {
        long allocatedBefore = allocatedBytes();
        HttpResponse response = onlyResponse(spec);
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(response.getBody(), nullValue());
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    private static HttpResponse onlyResponse(String spec) {
        List<Expectation> expectations = new OpenAPIConverter(LOGGER).buildExpectations(spec, null);
        assertThat(expectations.size(), is(1));
        return expectations.get(0).getHttpResponse();
    }

    private static String mediaTypeExampleSpec(int depth) {
        return openApi(response200("\"content\":{\"application/json\":{\"examples\":{\"a\":{\"$ref\":\"#/components/examples/e0\"}}}}"), doublingExamples(depth));
    }

    private static String schemaExampleSpec(int depth) {
        return openApi(response200("\"content\":{\"application/json\":{\"schema\":{\"type\":\"array\",\"example\":[{\"$ref\":\"#/components/examples/e0\"}]}}}"), doublingExamples(depth));
    }

    private static String headerExampleSpec(int depth) {
        return openApi(response200("\"headers\":{\"X-Big\":{\"schema\":{\"type\":\"string\"},\"examples\":{\"a\":{\"value\":[{\"$ref\":\"#/components/examples/e0\"}]}}}}"), doublingExamples(depth));
    }

    // the parser inlines every $ref, so S0 has two properties that are both S1, and so on down to "x"
    private static String reusedSchemaSpec(int depth) {
        StringBuilder schemas = new StringBuilder("{\"schemas\":{");
        for (int i = 0; i < depth; i++) {
            String next = "{\"$ref\":\"#/components/schemas/S" + (i + 1) + "\"}";
            schemas.append("\"S").append(i).append("\":{\"type\":\"object\",\"properties\":{\"a\":").append(next).append(",\"b\":").append(next).append("}},");
        }
        schemas.append("\"S").append(depth).append("\":{\"type\":\"string\",\"example\":\"x\"}}}");
        return openApi(operation("op", "application/json", "{\"$ref\":\"#/components/schemas/S0\"}"), schemas.toString());
    }

    private static String response200(String content) {
        return "\"/p\":{\"get\":{\"operationId\":\"op\",\"responses\":{\"200\":{\"description\":\"ok\"," + content + "}}}}";
    }

    // e0 holds two references to e1, which holds two references to e2, and so on down to "x"
    private static String doublingExamples(int depth) {
        return doublingExamples(depth, "\"x\"");
    }

    private static String doublingExamples(int depth, String leaf) {
        StringBuilder examples = new StringBuilder("{\"examples\":{");
        for (int i = 0; i < depth; i++) {
            String next = "{\"$ref\":\"#/components/examples/e" + (i + 1) + "\"}";
            examples.append("\"e").append(i).append("\":{\"value\":[").append(next).append(",").append(next).append("]},");
        }
        return examples.append("\"e").append(depth).append("\":{\"value\":").append(leaf).append("}}}").toString();
    }

    private static String deepChainComponents(int depth) {
        StringBuilder schemas = new StringBuilder("{\"schemas\":{");
        for (int i = 0; i < depth; i++) {
            schemas.append("\"C").append(i).append("\":{\"type\":\"object\",\"properties\":{\"p\":{\"$ref\":\"#/components/schemas/C").append(i + 1).append("\"}}},");
        }
        return schemas.append("\"C").append(depth).append("\":{\"type\":\"integer\"}}}").toString();
    }

    private void assertXmlExampleLeftUnset(String schema) {
        long allocatedBefore = allocatedBytes();
        List<Expectation> expectations = new OpenAPIConverter(LOGGER).buildExpectations(openApi(operation("a", "application/xml", schema), "{}"), null);
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(expectations.size(), is(1));
        assertThat(expectations.get(0).getHttpResponse().getBody(), nullValue());
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    private static String nestedArrays(int depth, String items) {
        StringBuilder schema = new StringBuilder(items);
        for (int i = 0; i < depth; i++) {
            schema.insert(0, "{\"type\":\"array\",\"minItems\":5,\"items\":").append("}");
        }
        return schema.toString();
    }

    private static String bigOperations(int count) {
        return IntStream.range(0, count)
            .mapToObj(i -> operation("op" + i, "application/json", "{\"$ref\":\"#/components/schemas/Big\"}"))
            .collect(Collectors.joining(","));
    }

    private static String operation(String operationId, String contentType, String schema) {
        return "\"/" + operationId + "\":{\"get\":{\"operationId\":\"" + operationId + "\",\"responses\":{\"200\":{\"description\":\"ok\"," +
            "\"content\":{\"" + contentType + "\":{\"schema\":" + schema + "}}}}}}";
    }

    private static String postOperation(String operationId, String requestBodySchema) {
        return "\"/" + operationId + "\":{\"post\":{\"operationId\":\"" + operationId + "\"," +
            "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":" + requestBodySchema + "}}}," +
            "\"responses\":{\"200\":{\"description\":\"ok\"}}}}";
    }

    private static String openApi(String paths, String components) {
        return "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{" + paths + "},\"components\":" + components + "}";
    }

    private void assertRejectedAsTooLarge(String schema, String expectedMessage) {
        long allocatedBefore = allocatedBytes();
        JsonSchemaResponseSynthesisException exception = assertThrows(JsonSchemaResponseSynthesisException.class, () -> synthesizer.synthesizeResponse(schema));
        long allocated = allocatedBytes() - allocatedBefore;

        assertThat(exception.getMessage(), containsString("would be too large"));
        assertThat(exception.getCause(), instanceOf(GeneratedExampleTooLargeException.class));
        assertThat(exception.getCause().getMessage(), containsString(expectedMessage));
        assertThat(allocated, lessThan(MAX_ALLOCATED_BYTES));
    }

    private static String realistic(String jsonSchema) throws Exception {
        OpenAPI openAPI = OpenAPIParser.buildOpenAPIForInlineJsonSchema(JsonSchemaResponseSynthesizer.wrapInOpenAPIDocument(jsonSchema), LOGGER, null);
        Map<String, Schema> schemas = openAPI.getComponents().getSchemas();
        Example example = ExampleBuilder.fromSchema(schemas.get(JsonSchemaResponseSynthesizer.ROOT_SCHEMA_NAME), schemas, new GenerationOptions(7L, null, true), ExampleBuilder.Direction.RESPONSE);
        return example instanceof StringExample stringExample ? stringExample.getValue() : EXAMPLE_WRITER.writeValueAsString(example);
    }

    private static long allocatedBytes() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getCurrentThreadAllocatedBytes();
    }
}
