package org.mockserver.openapi.examples;

import io.swagger.v3.oas.models.media.*;
import org.junit.Test;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.openapi.OpenAPIConverter;
import org.mockserver.openapi.examples.models.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Regression tests for example generation from {@code allOf}/{@code anyOf}/{@code oneOf}
 * ({@link io.swagger.v3.oas.models.media.ComposedSchema}).
 *
 * <p>Guards against #2357: a property whose schema is {@code allOf: [ $ref to a scalar ]}
 * must generate the scalar value (e.g. a string), not an object/array wrapper.
 */
public class ComposedSchemaExampleBuilderTest {

    private static Map<String, Schema> definitionsWithStringBar() {
        StringSchema bar = new StringSchema();
        bar.setExample("hello");
        Map<String, Schema> definitions = new HashMap<>();
        definitions.put("bar", bar);
        return definitions;
    }

    private static Schema<?> refTo(String name) {
        Schema<?> ref = new Schema<>();
        ref.set$ref("#/components/schemas/" + name);
        return ref;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void shouldGenerateStringForAllOfWithSingleScalarRef() {
        // given - baz: { allOf: [ $ref bar ] } where bar is a string with example "hello"
        ComposedSchema baz = new ComposedSchema();
        baz.addAllOfItem(refTo("bar"));

        ObjectSchema foo = new ObjectSchema();
        foo.addProperty("baz", baz);

        // when
        Example example = ExampleBuilder.fromSchema(foo, definitionsWithStringBar());

        // then - { "baz": "hello" }, NOT { "baz": ["hello"] } or { "baz": {} }
        assertThat(example, is(instanceOf(ObjectExample.class)));
        Object bazExample = ((ObjectExample) example).get("baz");
        assertThat("allOf with a single string $ref must resolve to a string, not a wrapper",
            bazExample, is(instanceOf(StringExample.class)));
        assertThat(((StringExample) bazExample).getValue(), is("hello"));
    }

    @Test
    public void shouldGenerateStringForTopLevelAllOfWithSingleScalarRef() {
        // given - top-level schema is allOf: [ $ref bar ]
        ComposedSchema schema = new ComposedSchema();
        schema.addAllOfItem(refTo("bar"));

        // when
        Example example = ExampleBuilder.fromSchema(schema, definitionsWithStringBar());

        // then
        assertThat(example, is(instanceOf(StringExample.class)));
        assertThat(((StringExample) example).getValue(), is("hello"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void shouldStillMergeObjectAllOfMembers() {
        // given - allOf of two object schemas must still merge into one object
        ObjectSchema a = new ObjectSchema();
        a.addProperty("x", new StringSchema());
        ObjectSchema b = new ObjectSchema();
        b.addProperty("y", new IntegerSchema());

        ComposedSchema composed = new ComposedSchema();
        composed.addAllOfItem(a);
        composed.addAllOfItem(b);

        // when
        Example example = ExampleBuilder.fromSchema(composed, new HashMap<>());

        // then - merged object with both properties
        assertThat(example, is(instanceOf(ObjectExample.class)));
        ObjectExample object = (ObjectExample) example;
        assertThat(object.keySet(), hasItems("x", "y"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void shouldMergeObjectAllOfMembersAlongsideOwnProperties() {
        // given - allOf of an object plus the composed schema's own properties
        ObjectSchema a = new ObjectSchema();
        a.addProperty("x", new StringSchema());

        ComposedSchema composed = new ComposedSchema();
        composed.addAllOfItem(a);
        composed.addProperty("z", new StringSchema());

        // when
        Example example = ExampleBuilder.fromSchema(composed, new HashMap<>());

        // then
        assertThat(example, is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) example).keySet(), hasItems("x", "z"));
    }

    @Test
    public void shouldGenerateStringBodyForAllOfScalarRefEndToEnd() {
        // given - the minimal spec from issue #2357 (foo.baz is allOf a single string $ref)
        String spec = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_allof_scalar_ref.yaml"
        );

        // when - the full OpenAPI -> expectation conversion runs
        List<Expectation> expectations = new OpenAPIConverter(new MockServerLogger(ComposedSchemaExampleBuilderTest.class))
            .buildExpectations(spec, null);

        // then - the generated response body must be { "baz": "hello" }, not { "baz": ["hello"] }
        String body = bodyForOperation(expectations, "getFoo");
        assertThat("baz must be the string \"hello\", not an array or object wrapper",
            body, containsString("\"baz\" : \"hello\""));
        assertThat("baz must not be wrapped in an array", body, not(containsString("[")));
    }

    @Test
    public void shouldGenerateStringBodyForTopLevelAllOfScalarRefEndToEnd() {
        // given - a response whose schema is directly allOf: [ $ref to a string ]
        String spec = FileReader.readFileFromClassPathOrPath(
            "org/mockserver/openapi/openapi_allof_scalar_ref.yaml"
        );

        // when
        List<Expectation> expectations = new OpenAPIConverter(new MockServerLogger(ComposedSchemaExampleBuilderTest.class))
            .buildExpectations(spec, null);

        // then - body is the JSON string "hello" (quoted scalar), not the array ["hello"]
        assertThat(bodyForOperation(expectations, "getBaz"), is("\"hello\""));
    }

    @Test
    public void shouldGenerateTheRequiredPropertiesOfTheFirstOneOfMemberThatOnlyNamesRequiredProperties() {
        // given - an object whose oneOf members only say which of its own properties are required
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("id", new StringSchema());
        schema.addProperty("byName", new StringSchema());
        schema.addProperty("byNumber", new IntegerSchema());
        schema.setRequired(List.of("id"));
        schema.addOneOfItem(new Schema<>().required(List.of("byName")));
        schema.addOneOfItem(new Schema<>().required(List.of("byNumber")));

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then - every property would satisfy both members, which a oneOf forbids
        assertThat(example, is(instanceOf(ObjectExample.class)));
        assertThat(((ObjectExample) example).keySet(), contains("id", "byName"));
    }

    @Test
    public void shouldGenerateTheRequiredPropertiesOfTheFirstAnyOfMemberThatOnlyNamesRequiredProperties() {
        // given
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("first", new StringSchema());
        schema.addProperty("second", new StringSchema());
        schema.addAnyOfItem(new Schema<>().required(List.of("second")));

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then
        assertThat(((ObjectExample) example).keySet(), contains("second"));
    }

    @Test
    public void shouldSkipAOneOfMemberWhoseExampleWouldAlsoSatisfyAnotherMember() {
        // given - with the object's required a, the first member's example {a, b} also satisfies the second member
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("a", new StringSchema());
        schema.addProperty("b", new StringSchema());
        schema.setRequired(List.of("a"));
        schema.addOneOfItem(new Schema<>().required(List.of("b")));
        schema.addOneOfItem(new Schema<>().required(List.of("a")));

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then
        assertThat(((ObjectExample) example).keySet(), contains("a"));
    }

    @Test
    public void shouldSkipAOneOfMemberWhoseRequiredPropertyTheDirectionLeavesOut() {
        // given - a request example leaves out the readOnly property the first member requires
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("id", new StringSchema().readOnly(true));
        schema.addProperty("name", new StringSchema());
        schema.addOneOfItem(new Schema<>().required(List.of("id")));
        schema.addOneOfItem(new Schema<>().required(List.of("name")));

        // when
        Example request = ExampleBuilder.fromSchema(schema, new HashMap<>(), null, ExampleBuilder.Direction.REQUEST);
        Example response = ExampleBuilder.fromSchema(schema, new HashMap<>(), null, ExampleBuilder.Direction.RESPONSE);

        // then
        assertThat(((ObjectExample) request).keySet(), contains("name"));
        assertThat(((ObjectExample) response).keySet(), contains("id"));
    }

    @Test
    public void shouldLeaveTheExampleUnsetWhenNoOneOfMemberIsUsable() {
        // given - each member's example would satisfy the other one too
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("a", new StringSchema());
        schema.addProperty("b", new StringSchema());
        schema.setRequired(List.of("a", "b"));
        schema.addOneOfItem(new Schema<>().required(List.of("a")));
        schema.addOneOfItem(new Schema<>().required(List.of("b")));

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then - as before the fallback existed
        assertThat(example, is(nullValue()));
    }

    @Test
    public void shouldLeaveTheExampleUnsetWhenAOneOfMemberIsNotRequiredOnly() {
        // given - {a} would match both the first member and the free-form object member
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("a", new StringSchema());
        schema.addProperty("b", new StringSchema());
        schema.addOneOfItem(new Schema<>().required(List.of("a")));
        schema.addOneOfItem(new Schema<>().required(List.of("b")));
        schema.addOneOfItem(new ObjectSchema());

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then - as before the fallback existed
        assertThat(example, is(nullValue()));
    }

    @Test
    public void shouldNotCountAMemberWithAnotherKeywordAsRequiredOnly() {
        // given - the first member also has not, the second minProperties, so neither is only a required list
        ComposedSchema withNot = new ComposedSchema();
        withNot.addProperty("a", new StringSchema());
        withNot.addProperty("b", new StringSchema());
        withNot.addAnyOfItem(new Schema<>().required(List.of("a")).not(new Schema<>().required(List.of("b"))));
        withNot.addAnyOfItem(new Schema<>().required(List.of("b")));
        ComposedSchema withMinProperties = new ComposedSchema();
        withMinProperties.addProperty("a", new StringSchema());
        withMinProperties.addOneOfItem(new Schema<>().required(List.of("a")).minProperties(2));

        // when
        Example notExample = ExampleBuilder.fromSchema(withNot, new HashMap<>());
        Example minPropertiesExample = ExampleBuilder.fromSchema(withMinProperties, new HashMap<>());

        // then - anyOf skips the member with not; oneOf with a member that is not required-only is left alone
        assertThat(((ObjectExample) notExample).keySet(), contains("b"));
        assertThat(minPropertiesExample, is(nullValue()));
    }

    @Test
    public void shouldSkipAOneOfMemberWhoseRequiredPropertyGeneratesNothing() {
        // given - a bare object property generates no example, so {} would match no member
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("a", new ObjectSchema());
        schema.addProperty("b", new StringSchema());
        schema.addOneOfItem(new Schema<>().required(List.of("a")));
        schema.addOneOfItem(new Schema<>().required(List.of("b")));

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then
        assertThat(((ObjectExample) example).keySet(), contains("b"));
    }

    @Test
    public void shouldKeepTheFirstOneOfMemberThatGeneratesAnExample() {
        // given - a oneOf member with its own type still wins over a members-only-name-required fallback
        ComposedSchema schema = new ComposedSchema();
        schema.addProperty("byName", new StringSchema());
        schema.addOneOfItem(new Schema<>().required(List.of("byName")));
        schema.addOneOfItem(new IntegerSchema());

        // when
        Example example = ExampleBuilder.fromSchema(schema, new HashMap<>());

        // then
        assertThat(example, is(instanceOf(IntegerExample.class)));
    }

    /**
     * Selects the response body of the expectation generated for a given operationId. The expectation's
     * request is an {@link OpenAPIDefinition}, so match on its operationId rather than on
     * {@code toString()} (which embeds the whole spec and therefore mentions every operationId).
     */
    private static String bodyForOperation(List<Expectation> expectations, String operationId) {
        return expectations.stream()
            .filter(expectation -> expectation.getHttpRequest() instanceof OpenAPIDefinition openAPIDefinition
                && operationId.equals(openAPIDefinition.getOperationId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError(operationId + " expectation not found"))
            .getHttpResponse()
            .getBodyAsString();
    }
}
