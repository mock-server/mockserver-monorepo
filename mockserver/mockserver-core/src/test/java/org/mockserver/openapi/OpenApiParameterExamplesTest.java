package org.mockserver.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.parameters.Parameter;
import org.junit.Test;
import org.mockserver.model.HttpRequest;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.model.HttpRequest.request;

public class OpenApiParameterExamplesTest {

    private final OpenAPI openAPI = new OpenAPI();

    @Test
    public void shouldUseExplicitExampleOnParameter() {
        Parameter param = new Parameter().name("limit").in("query").example("25").schema(new IntegerSchema());
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("25"));
    }

    @Test
    public void shouldUseSchemaDefaultWhenNoExample() {
        Parameter param = new Parameter().name("limit").in("query")
            .schema(new IntegerSchema()._default(10));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("10"));
    }

    @Test
    public void shouldUseFirstEnumValueWhenNoExampleOrDefault() {
        StringSchema schema = new StringSchema();
        schema.setEnum(Arrays.asList("alpha", "beta"));
        Parameter param = new Parameter().name("mode").in("query").schema(schema);
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("alpha"));
    }

    @Test
    public void shouldUseFirstNonNullEnumValue() {
        StringSchema schema = new StringSchema();
        schema.setEnum(Arrays.asList(null, "z"));
        Parameter param = new Parameter().name("mode").in("query").schema(schema);
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("z"));
    }

    @Test
    public void shouldLeaveOutParameterWhoseEnumIsOnlyNull() {
        StringSchema schema = new StringSchema();
        schema.setEnum(Collections.singletonList(null));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("mode").in("query").schema(schema), openAPI), is(nullValue()));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("mode").in("query").required(true).schema(schema), openAPI), is(nullValue()));
    }

    @Test
    public void shouldGiveEnumValueAsWrittenForDatesTimesAndBytes() throws Exception {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd");
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        DateSchema date = new DateSchema();
        date.setEnum(Collections.singletonList(format.parse("2020-01-02")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("d").in("query").schema(date), openAPI), is("2020-01-02"));

        DateTimeSchema dateTime = new DateTimeSchema();
        dateTime.setEnum(Collections.singletonList(OffsetDateTime.parse("2020-01-01T00:00:00Z")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("t").in("query").schema(dateTime), openAPI), is("2020-01-01T00:00:00Z"));

        ByteArraySchema bytes = new ByteArraySchema();
        bytes.setEnum(Collections.singletonList("hello".getBytes(StandardCharsets.UTF_8)));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("b").in("header").schema(bytes), openAPI), is("aGVsbG8="));

        BinarySchema binary = new BinarySchema();
        binary.setEnum(Collections.singletonList("abc".getBytes(StandardCharsets.UTF_8)));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("b").in("header").schema(binary), openAPI), is("abc"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void shouldGiveObjectEnumValueAsJson() throws Exception {
        // OpenAPI 3.1 can hold an object member as a Map; OpenAPI 3.0 holds it as a JSON node
        Schema mapMember = new Schema<>().type("object");
        mapMember.setEnum(Collections.singletonList(new LinkedHashMap<>(Map.of("a", "x"))));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("h").in("header").schema(mapMember), openAPI), is("{\"a\":\"x\"}"));

        ObjectSchema nodeMember = new ObjectSchema();
        nodeMember.setEnum(Collections.singletonList(new ObjectMapper().readTree("{\"a\":\"x\",\"b\":2}")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("h").in("header").schema(nodeMember), openAPI), is("{\"a\":\"x\",\"b\":2}"));
    }

    @Test
    public void shouldGiveAListExampleAsJsonNotAsJavaText() {
        Parameter param = new Parameter().name("ids").in("query").example(Arrays.asList(3, 4)).schema(new ArraySchema().items(new IntegerSchema()));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("[3,4]"));
    }

    @Test
    public void shouldApplyAListExampleWithTheParameterStyle() {
        Operation operation = new Operation().parameters(Collections.singletonList(
            new Parameter().name("ids").in("header").required(true).example(Arrays.asList(3, 4)).schema(new ArraySchema().items(new IntegerSchema()))
        ));
        HttpRequest httpRequest = request().withMethod("GET").withPath("/items");
        OpenApiParameterExamples.applyExampleParameters(httpRequest, operation, openAPI, null);
        assertThat(httpRequest.getFirstHeader("ids"), is("3,4"));
    }

    @Test
    public void shouldGiveScalarEnumValuesAsWritten() throws Exception {
        IntegerSchema integer = new IntegerSchema();
        integer.setEnum(Arrays.asList(3000000000L, 1L));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("n").in("query").schema(integer), openAPI), is("3000000000"));
        NumberSchema number = new NumberSchema();
        number.setEnum(Collections.singletonList(new java.math.BigDecimal("1.50")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("d").in("query").schema(number), openAPI), is("1.50"));
        BooleanSchema bool = new BooleanSchema();
        bool.setEnum(Collections.singletonList(false));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("f").in("query").schema(bool), openAPI), is("false"));
        UUIDSchema uuid = new UUIDSchema();
        uuid.setEnum(Collections.singletonList(java.util.UUID.fromString("3fa85f64-5717-4562-b3fc-2c963f66afa6")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("u").in("query").schema(uuid), openAPI), is("3fa85f64-5717-4562-b3fc-2c963f66afa6"));
        // a string member held as a JSON text node is its text, not quoted JSON
        Schema<Object> untyped = new Schema<>();
        untyped.setEnum(Collections.singletonList(new ObjectMapper().readTree("\"x\"")));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("t").in("query").schema(untyped), openAPI), is("x"));
    }

    @Test
    public void shouldUseConstBeforeDefaultAndEnum() {
        StringSchema schema = new StringSchema();
        schema._const("fixed");
        schema.setDefault("other");
        schema.setEnum(Arrays.asList("a", "fixed"));
        assertThat(OpenApiParameterExamples.getParameterExampleValue(new Parameter().name("c").in("query").schema(schema), openAPI), is("fixed"));
    }

    @Test
    public void shouldGenerateFromSchemaTypeWhenNoExampleDefaultOrEnum() {
        Parameter param = new Parameter().name("name").in("query").schema(new StringSchema());
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is(notNullValue()));
    }

    @Test
    public void shouldReturnNullForOptionalParameterWithNoDerivableValue() {
        Parameter param = new Parameter().name("opt").in("query").required(false);
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is(nullValue()));
    }

    @Test
    public void shouldReturnFallbackForRequiredParameterWithNoDerivableValue() {
        Parameter param = new Parameter().name("req").in("query").required(true);
        assertThat(OpenApiParameterExamples.getParameterExampleValue(param, openAPI), is("example"));
    }

    @Test
    public void shouldResolvePathParameterIntoTemplate() {
        Operation operation = new Operation().parameters(Collections.singletonList(
            new Parameter().name("id").in("path").required(true).example("99").schema(new StringSchema())
        ));
        assertThat(OpenApiParameterExamples.resolvePath("/items/{id}", operation, openAPI), is("/items/99"));
    }

    @Test
    public void shouldReplaceUnresolvedPathPlaceholderWithExampleLiteral() {
        // operation declares no parameters, so the {id} placeholder has no value
        Operation operation = new Operation();
        assertThat(OpenApiParameterExamples.resolvePath("/items/{id}", operation, openAPI), is("/items/example"));
    }

    @Test
    public void shouldApplyQueryHeaderAndCookieParameters() {
        Operation operation = new Operation().parameters(Arrays.asList(
            new Parameter().name("filter").in("query").required(true).example("active").schema(new StringSchema()),
            new Parameter().name("X-Trace").in("header").required(true).example("trace-1").schema(new StringSchema()),
            new Parameter().name("session").in("cookie").required(true).example("s1").schema(new StringSchema())
        ));
        HttpRequest httpRequest = request().withMethod("GET").withPath("/items");
        OpenApiParameterExamples.applyExampleParameters(httpRequest, operation, openAPI, null);

        assertThat(httpRequest.getFirstQueryStringParameter("filter"), is("active"));
        assertThat(httpRequest.getFirstHeader("X-Trace"), is("trace-1"));
        assertThat(httpRequest.getCookieList().stream().anyMatch(c -> "session".equals(c.getName().getValue()) && "s1".equals(c.getValue().getValue())), is(true));
    }

    @Test
    public void shouldNotApplyAbsentOptionalParameters() {
        Operation operation = new Operation().parameters(Collections.singletonList(
            new Parameter().name("opt").in("query").required(false)
        ));
        HttpRequest httpRequest = request().withMethod("GET").withPath("/items");
        OpenApiParameterExamples.applyExampleParameters(httpRequest, operation, openAPI, null);
        assertThat(httpRequest.getQueryStringParameterList() == null || httpRequest.getQueryStringParameterList().isEmpty(), is(true));
    }
}
