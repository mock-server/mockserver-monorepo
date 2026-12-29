package org.mockserver.openapi;

import com.google.common.collect.ImmutableMap;
import org.junit.Test;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpResponse;
import org.mockserver.openapi.examples.GenerationBudget;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.core.Is.is;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * Correctness tests for OpenAPI -> expectation example resolution and operationId synthesis,
 * covering the defects fixed in {@link OpenAPIConverter} and {@link OpenAPIParser}:
 * <ol>
 *   <li>silent wrong selection when a requested status code / example name is absent (falls back, not empty 200);</li>
 *   <li>an object where only some properties carry an inline example still generates a COMPLETE example;</li>
 *   <li>an unresolvable internal {@code $ref} inside an example must not leak {@code {"$ref": ...}};</li>
 *   <li>colliding operationIds (author vs synthesized, path vs webhook) must stay distinct.</li>
 * </ol>
 */
public class OpenAPIConverterCorrectnessTest {

    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenAPIConverterCorrectnessTest.class);

    private Expectation expectationFor(List<Expectation> expectations, String operationId) {
        Optional<Expectation> match = expectations.stream()
            .filter(e -> operationId.equals(((org.mockserver.model.OpenAPIDefinition) e.getHttpRequest()).getOperationId()))
            .findFirst();
        assertThat("expected an expectation for operationId " + operationId, match.isPresent(), is(true));
        return match.get();
    }

    // --- Fix 1: absent statusCode falls back to a defined response, not an empty 200 ---

    @Test
    public void shouldFallBackToDefinedResponseWhenRequestedStatusCodeAbsent() {
        // given - showPetById defines 200, 500, default but NOT 418
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_petstore_example_with_examples.yaml"
        );

        // when - pinning an undefined status code
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            ImmutableMap.<String, Object>of("showPetById", "418")
        );

        // then - falls back to the first defined response (200 with a body), NOT an empty 200
        HttpResponse response = expectations.get(0).getHttpResponse();
        assertThat(response.getStatusCode(), is(200));
        assertThat("should fall back to a defined response with a body, not an empty 200",
            response.getBodyAsString(), is(notNullValue()));
        assertThat(response.getBodyAsString(), containsString("name"));
    }

    // --- Fix 1: absent exampleName falls back without silently substituting a different named example ---

    @Test
    public void shouldFallBackWhenRequestedExampleNameAbsent() {
        // given - showPetById 200 has named examples Crumble and Boots but not "Nonexistent"
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_petstore_example_with_examples.yaml"
        );

        // when - request a present status code but an absent example name
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            ImmutableMap.<String, Object>of(
                "showPetById", ImmutableMap.of("statusCode", "200", "exampleName", "Nonexistent")
            )
        );

        // then - still produces a body (falls back to the first defined example) and a 200
        HttpResponse response = expectations.get(0).getHttpResponse();
        assertThat(response.getStatusCode(), is(200));
        assertThat(response.getBodyAsString(), is(notNullValue()));
        // the fallback is the first defined example (Crumble), reached deliberately via the WARN path
        assertThat(response.getBodyAsString(), containsString("Crumble"));
    }

    // --- Regression #2370: a `format: date`/`date-time` property with an inline string example must be
    //     rendered as the ISO string the author wrote, not as Jackson epoch-millis for the parsed Date. ---

    @Test
    public void shouldRenderFormatDateExampleAsIsoStringNotEpochMillis() {
        // given - a spec with a `type: string, format: date` property carrying an explicit example
        String spec = "openapi: 3.0.3\n" +
            "info: { title: Date repro, version: '1.0' }\n" +
            "paths:\n" +
            "  /thing:\n" +
            "    get:\n" +
            "      operationId: getThing\n" +
            "      responses:\n" +
            "        '200':\n" +
            "          description: ok\n" +
            "          content:\n" +
            "            application/json:\n" +
            "              schema: { $ref: '#/components/schemas/Thing' }\n" +
            "components:\n" +
            "  schemas:\n" +
            "    Thing:\n" +
            "      type: object\n" +
            "      required: [paymentDate]\n" +
            "      properties:\n" +
            "        paymentDate:\n" +
            "          type: string\n" +
            "          format: date\n" +
            "          example: '2021-01-30'\n";

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        // then - the body keeps the ISO date string, not the epoch-millis number 1611964800000
        HttpResponse response = expectationFor(expectations, "getThing").getHttpResponse();
        assertThat(response.getBodyAsString(), containsString("\"2021-01-30\""));
        assertThat(response.getBodyAsString(), not(containsString("1611964800000")));
    }

    @Test
    public void shouldUseRequestedExampleNameWhenPresent() {
        // given
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_petstore_example_with_examples.yaml"
        );

        // when - request the second defined example explicitly
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            ImmutableMap.<String, Object>of(
                "showPetById", ImmutableMap.of("statusCode", "200", "exampleName", "Boots")
            )
        );

        // then - the requested example is used unchanged
        HttpResponse response = expectations.get(0).getHttpResponse();
        assertThat(response.getBodyAsString(), containsString("Boots"));
        assertThat(response.getBodyAsString(), not(containsString("Crumble")));
    }

    // --- An object where only some properties carry an inline example must still generate a COMPLETE
    //     example: properties with an example keep it, properties without one get a generated sample.
    //     (resolveSchemaExample returns null for the whole object so ExampleBuilder.fromSchema fills in
    //     the rest — keeping a partial object instead would silently drop the sample-only properties.) ---

    @Test
    public void shouldGenerateCompleteExampleWhenSomePropertiesLackExample() {
        // given - Widget has id and name with examples, colour with none
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_partial_property_example.yaml"
        );

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            null
        );

        // then - id and name keep their explicit examples AND colour (no example) is still present with a
        // generated sample value (the body must NOT silently drop the sample-only property)
        HttpResponse response = expectations.get(0).getHttpResponse();
        String body = response.getBodyAsString();
        assertThat(body, is(notNullValue()));
        assertThat(body, containsString("\"id\""));
        assertThat(body, containsString("42"));
        assertThat(body, containsString("\"name\""));
        assertThat(body, containsString("gadget"));
        // properties without an inline example must still appear with a generated sample — a scalar, an
        // array, and the first enum value (this is the exact class that regressed: petstore array/enum
        // properties silently vanished from generated bodies)
        assertThat("a scalar property without an example must appear", body, containsString("\"colour\""));
        assertThat("an array property without an example must appear", body, containsString("\"tags\""));
        assertThat("an enum property without an example must appear with its first value",
            body, containsString("\"status\""));
        assertThat(body, containsString("available"));
    }

    // --- Fix 3: unresolvable internal $ref must not leak a literal {"$ref": ...} into the body ---

    @Test
    public void shouldNotLeakUnresolvableRefIntoBody() {
        // given - the example's "nested" property is an internal $ref to a non-existent component
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_unresolvable_ref_example.yaml"
        );

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            null
        );

        // then - the literal $ref node must NOT appear in the generated body
        HttpResponse response = expectations.get(0).getHttpResponse();
        String body = response.getBodyAsString();
        assertThat(body, is(notNullValue()));
        assertThat("unresolvable $ref must not leak into the response body",
            body, not(containsString("$ref")));
        assertThat("unresolvable $ref target must not leak into the response body",
            body, not(containsString("doesNotExist")));
        // the sibling property that did resolve is kept
        assertThat(body, containsString("\"id\""));
    }

    // --- Fix 4: colliding operationIds stay distinct and correctly targeted ---

    @Test
    public void shouldDisambiguateCollidingOperationIds() {
        // given - /foo author id "GET /bar" collides with synthesized id of GET /bar;
        //         /widget author id "POST webhook:itemEvent" collides with the webhook synthesis
        String specUrlOrPayload = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_operationid_collision.yaml"
        );

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(
            specUrlOrPayload,
            null
        );

        // then - four distinct operations -> four distinct operationIds
        long distinctIds = expectations.stream()
            .map(e -> ((org.mockserver.model.OpenAPIDefinition) e.getHttpRequest()).getOperationId())
            .distinct()
            .count();
        assertThat("expected 4 expectations", expectations.size(), is(4));
        assertThat("all operationIds must be distinct (no conflation)", distinctIds, is(4L));

        // the author-supplied id is reserved first and stays unchanged; the path synthesis is disambiguated
        Expectation foo = expectationFor(expectations, "GET /bar");
        assertThat(foo.getHttpResponse().getStatusCode(), is(200));
        assertThat(foo.getHttpResponse().getBodyAsString(), containsString("foo"));

        Expectation bar = expectationFor(expectations, "GET /bar (2)");
        assertThat(bar.getHttpResponse().getStatusCode(), is(201));
        assertThat(bar.getHttpResponse().getBodyAsString(), containsString("bar"));

        // path/webhook id collision is disambiguated too
        Expectation widget = expectationFor(expectations, "POST webhook:itemEvent");
        assertThat(widget.getHttpResponse().getStatusCode(), is(202));
        Expectation webhook = expectationFor(expectations, "POST webhook:itemEvent (2)");
        assertThat(webhook.getHttpResponse().getStatusCode(), is(200));
    }

    // --- a response whose schema is a plain object gets an empty JSON object ---

    private static final String PLAIN_OBJECT_RESPONSES = "openapi: 3.0.0\n"
        + "info: {title: plain objects, version: '1'}\n"
        + "paths:\n"
        + "  /json:\n"
        + "    get:\n"
        + "      operationId: json\n"
        + "      responses:\n"
        + "        '200': {description: ok, content: {application/json: {schema: {type: object, description: anything}}}}\n"
        + "  /required:\n"
        + "    get:\n"
        + "      operationId: required\n"
        + "      responses:\n"
        + "        '200': {description: ok, content: {application/json: {schema: {$ref: '#/components/schemas/Named'}}}}\n"
        + "  /xml:\n"
        + "    get:\n"
        + "      operationId: xml\n"
        + "      responses:\n"
        + "        '200': {description: ok, content: {application/xml: {schema: {type: object}}}}\n"
        + "components:\n"
        + "  schemas:\n"
        + "    Named: {type: object, required: [name]}\n";

    @Test
    public void shouldGiveAJsonResponseWhoseSchemaIsAPlainObjectTheSmallestValidObject() {
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(PLAIN_OBJECT_RESPONSES, null);

        HttpResponse json = expectationFor(expectations, "json").getHttpResponse();
        assertThat(json.getBodyAsString(), is("{ }"));
        assertThat(OpenAPIResponseValidator.validate(PLAIN_OBJECT_RESPONSES, "json", json, mockServerLogger), is(empty()));

        HttpResponse required = expectationFor(expectations, "required").getHttpResponse();
        assertThat(required.getBodyAsString(), is("{\n  \"name\" : { }\n}"));
        assertThat(OpenAPIResponseValidator.validate(PLAIN_OBJECT_RESPONSES, "required", required, mockServerLogger), is(empty()));
    }

    /** each plain object response schema that requires a name the generator also makes, and the JSON Schema it is */
    private static final String[][] GENERATED_NAME_RESPONSES = {
        {"{type: object, required: [additionalProp1]}", "{\"type\": \"object\", \"required\": [\"additionalProp1\"]}"},
        {"{type: object, required: [additionalProp1, additionalProp2]}", "{\"type\": \"object\", \"required\": [\"additionalProp1\", \"additionalProp2\"]}"},
        {"{type: object, required: [additionalProp2], minProperties: 3}", "{\"type\": \"object\", \"required\": [\"additionalProp2\"], \"minProperties\": 3}"},
    };

    @Test
    public void shouldGiveAPlainObjectThatRequiresGeneratedNamesABodyValidAgainstItsSchema() {
        StringBuilder spec = new StringBuilder("openapi: 3.0.0\ninfo: {title: generated names, version: '1'}\npaths:\n");
        for (int i = 0; i < GENERATED_NAME_RESPONSES.length; i++) {
            spec.append("  /p").append(i).append(":\n    get:\n      operationId: op").append(i)
                .append("\n      responses:\n        '200': {description: ok, content: {application/json: {schema: ").append(GENERATED_NAME_RESPONSES[i][0]).append("}}}\n");
        }

        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec.toString(), null);

        String[] bodies = {
            "{\n  \"additionalProp1\" : { }\n}",
            "{\n  \"additionalProp1\" : { },\n  \"additionalProp2\" : { }\n}",
            "{\n  \"additionalProp2\" : { },\n  \"additionalProp1\" : { },\n  \"additionalProp3\" : { }\n}"
        };
        for (int i = 0; i < GENERATED_NAME_RESPONSES.length; i++) {
            HttpResponse response = expectationFor(expectations, "op" + i).getHttpResponse();
            assertThat(GENERATED_NAME_RESPONSES[i][0], response.getBodyAsString(), is(bodies[i]));
            assertThat(new JsonSchemaValidator(mockServerLogger, GENERATED_NAME_RESPONSES[i][1]).isValid(response.getBodyAsString(), false), is(""));
            assertThat(OpenAPIResponseValidator.validate(spec.toString(), "op" + i, response, mockServerLogger), is(empty()));
        }
    }

    @Test
    public void shouldGiveAPlainObjectThatRequiresGeneratedNamesABodyWhenItsNamesExactlyFillTheImportTotal() {
        String spec = "openapi: 3.0.0\n"
            + "info: {title: generated names, version: '1'}\n"
            + "paths:\n"
            + "  /named:\n"
            + "    get:\n"
            + "      operationId: named\n"
            + "      responses:\n"
            + "        '200': {description: ok, content: {application/json: {schema: {type: object, required: [additionalProp1, additionalProp2]}}}}\n";

        // the two names are 30 characters
        List<Expectation> exact = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null, null, GenerationBudget.newImportTotal(configuration().maxOpenAPIImportExampleCharacters(30L)));
        assertThat(expectationFor(exact, "named").getHttpResponse().getBodyAsString(), is("{\n  \"additionalProp1\" : { },\n  \"additionalProp2\" : { }\n}"));

        List<Expectation> oneShort = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null, null, GenerationBudget.newImportTotal(configuration().maxOpenAPIImportExampleCharacters(29L)));
        assertThat(expectationFor(oneShort, "named").getHttpResponse().getBodyAsString(), is(nullValue()));
    }

    @Test
    public void shouldLeaveANonJsonResponseWhoseSchemaIsAPlainObjectWithoutABody() {
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(PLAIN_OBJECT_RESPONSES, null);

        assertThat(expectationFor(expectations, "xml").getHttpResponse().getBodyAsString(), is(nullValue()));
    }

    /** each response schema as written in the spec, then as a JSON Schema that refers to #/definitions instead */
    private static final String[][] COMBINED_OBJECT_RESPONSES = {
        {"{allOf: [{type: object, required: [a]}]}", "{\"allOf\": [{\"type\": \"object\", \"required\": [\"a\"]}]}"},
        {"{allOf: [{$ref: '#/components/schemas/B'}]}", "{\"allOf\": [{\"$ref\": \"#/definitions/B\"}]}"},
        {"{allOf: [{type: object}, {required: [a]}]}", "{\"allOf\": [{\"type\": \"object\"}, {\"required\": [\"a\"]}]}"},
        {"{allOf: [{type: object}, {not: {type: object}}]}", "{\"allOf\": [{\"type\": \"object\"}, {\"not\": {\"type\": \"object\"}}]}"},
        {"{allOf: [{type: object}, {additionalProperties: false, required: [a]}]}", "{\"allOf\": [{\"type\": \"object\"}, {\"additionalProperties\": false, \"required\": [\"a\"]}]}"},
        {"{type: object, allOf: [{required: [a]}]}", "{\"type\": \"object\", \"allOf\": [{\"required\": [\"a\"]}]}"},
        {"{oneOf: [{type: object, required: [a]}]}", "{\"oneOf\": [{\"type\": \"object\", \"required\": [\"a\"]}]}"},
        {"{anyOf: [{type: object}, {required: [a]}]}", "{\"anyOf\": [{\"type\": \"object\"}, {\"required\": [\"a\"]}]}"},
        {"{type: object, oneOf: [{required: [a]}]}", "{\"type\": \"object\", \"oneOf\": [{\"required\": [\"a\"]}]}"},
        {"{$ref: '#/components/schemas/D'}", "{\"$ref\": \"#/definitions/D\"}"},
    };

    @Test
    public void shouldGiveAResponseWhoseObjectSchemaIsCombinedABodyValidAgainstTheSchemaAsWrittenOrNone() {
        StringBuilder spec = new StringBuilder("openapi: 3.0.0\ninfo: {title: combined objects, version: '1'}\npaths:\n");
        for (int i = 0; i < COMBINED_OBJECT_RESPONSES.length; i++) {
            spec.append("  /p").append(i).append(":\n    get:\n      operationId: op").append(i)
                .append("\n      responses:\n        '200': {description: ok, content: {application/json: {schema: ").append(COMBINED_OBJECT_RESPONSES[i][0]).append("}}}\n");
        }
        spec.append("components:\n  schemas:\n    B: {type: object, required: [a]}\n    C: {type: object}\n    D: {$ref: '#/components/schemas/C'}\n");
        String definitions = ", \"definitions\": {\"B\": {\"type\": \"object\", \"required\": [\"a\"]}, \"C\": {\"type\": \"object\"}, \"D\": {\"$ref\": \"#/definitions/C\"}}}";

        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec.toString(), null);

        for (int i = 0; i < COMBINED_OBJECT_RESPONSES.length; i++) {
            String body = expectationFor(expectations, "op" + i).getHttpResponse().getBodyAsString();
            String schema = COMBINED_OBJECT_RESPONSES[i][1];
            String jsonSchema = schema.substring(0, schema.length() - 1) + definitions;
            if (body != null) {
                assertThat(schema + " gave " + body, new JsonSchemaValidator(mockServerLogger, jsonSchema).isValid(body, false), is(""));
            }
        }
        // a $ref chain to a plain object still gets {}
        assertThat(expectationFor(expectations, "op" + (COMBINED_OBJECT_RESPONSES.length - 1)).getHttpResponse().getBodyAsString(), is("{ }"));
    }

    @Test
    public void shouldIgnoreAnAuthorsOwnPlainObjectBodyMark() {
        String spec = "openapi: 3.0.0\n"
            + "info: {title: author mark, version: '1'}\n"
            + "paths:\n"
            + "  /marked:\n"
            + "    get:\n"
            + "      operationId: marked\n"
            + "      responses:\n"
            + "        '200': {description: ok, content: {application/json: {x-mockserver-plain-object-body: true, schema: {allOf: [{type: object, required: [a]}]}}}}\n";

        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        assertThat(expectationFor(expectations, "marked").getHttpResponse().getBodyAsString(), is(nullValue()));
    }

    @Test
    public void shouldGiveAPlainObjectFromAComponentResponseAnEmptyObject() {
        String spec = "openapi: 3.0.0\n"
            + "info: {title: component response, version: '1'}\n"
            + "paths:\n"
            + "  /shared:\n"
            + "    get:\n"
            + "      operationId: shared\n"
            + "      responses:\n"
            + "        '200': {$ref: '#/components/responses/Anything'}\n"
            + "components:\n"
            + "  responses:\n"
            + "    Anything: {description: ok, content: {application/json: {schema: {type: object}}}}\n";

        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        assertThat(expectationFor(expectations, "shared").getHttpResponse().getBodyAsString(), is("{ }"));
    }
}
