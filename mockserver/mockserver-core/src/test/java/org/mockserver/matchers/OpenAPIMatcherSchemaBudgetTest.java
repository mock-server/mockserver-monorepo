package org.mockserver.matchers;

import com.fasterxml.jackson.databind.ObjectWriter;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.openapi.examples.JsonNodeExampleSerializer;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.OpenAPIDefinition.openAPI;

public class OpenAPIMatcherSchemaBudgetTest {

    private static final String TOO_LARGE = "Unable to load API spec, its request matchers would write out more than ";
    private static final ObjectWriter WRITER = ObjectMapperFactory.createObjectMapper(new JsonNodeExampleSerializer()).writerWithDefaultPrettyPrinter();

    private final Configuration configuration = configuration();
    private final MockServerLogger mockServerLogger = new MockServerLogger(OpenAPIMatcherSchemaBudgetTest.class);

    static String reusedAtEveryLevel(int levels, int parameters, int contentTypes) {
        String schemas = IntStream.rangeClosed(0, levels)
            .mapToObj(level -> "\"L" + level + "\":{\"type\":\"object\",\"properties\":" + (level < levels
                ? "{\"a\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\"},\"b\":{\"$ref\":\"#/components/schemas/L" + (level + 1) + "\"}}"
                : "{\"leaf\":{\"type\":\"string\"}}") + "}")
            .collect(Collectors.joining(","));
        String queryParameters = IntStream.range(0, parameters)
            .mapToObj(parameter -> "{\"name\":\"q" + parameter + "\",\"in\":\"query\",\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}")
            .collect(Collectors.joining(","));
        String content = IntStream.range(0, contentTypes)
            .mapToObj(contentType -> "\"application/x" + contentType + "+json\":{\"schema\":{\"$ref\":\"#/components/schemas/L0\"}}")
            .collect(Collectors.joining(","));
        return "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"reuse\",\"version\":\"1\"},\"paths\":{\"/reuse\":{\"post\":{\"operationId\":\"reuse\"," +
            "\"parameters\":[" + queryParameters + "],\"requestBody\":{\"required\":true,\"content\":{" + content + "}}," +
            "\"responses\":{\"200\":{\"description\":\"ok\"}}}}},\"components\":{\"schemas\":{" + schemas + "}}}";
    }

    private HttpRequestsPropertiesMatcher buildMatcher(String spec) {
        return (HttpRequestsPropertiesMatcher) new MatcherBuilder(configuration, mockServerLogger).transformsToMatcher(new Expectation(openAPI(spec)));
    }

    @Test
    public void shouldRejectSpecWhoseSchemasExpandExponentially() {
        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> buildMatcher(reusedAtEveryLevel(40, 1, 1)));

        // then
        assertThat(exception.getMessage(), startsWith(TOO_LARGE + "2000000 characters"));
    }

    @Test
    public void shouldRejectSpecWhoseParametersAreWrittenForManyContentTypes() {
        // when
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> buildMatcher(reusedAtEveryLevel(6, 200, 200)));

        // then
        assertThat(exception.getMessage(), startsWith(TOO_LARGE));
    }

    @Test
    public void shouldKeepServingThePreviousMatcherWhenAnUpdateIsTooLarge() {
        // given
        HttpRequestsPropertiesMatcher matcher = buildMatcher(reusedAtEveryLevel(2, 0, 1));
        List<HttpRequestPropertiesMatcher> previousMatchers = matcher.getHttpRequestPropertiesMatchers();
        List<HttpRequest> previousRequests = matcher.getHttpRequests();
        HttpRequest matching = request("/reuse").withMethod("POST").withHeader("Content-Type", "application/x0+json").withBody("{}");
        assertThat(matcher.matches(null, matching), is(true));

        // when
        assertThrows(IllegalArgumentException.class, () -> matcher.apply(openAPI(reusedAtEveryLevel(40, 1, 1))));

        // then
        assertThat(matcher.getHttpRequestPropertiesMatchers(), is(sameInstance(previousMatchers)));
        assertThat(matcher.getHttpRequests(), is(sameInstance(previousRequests)));
        assertThat(matcher.matches(null, matching), is(true));
    }

    @Test
    public void shouldBuildNoRequestMatchersWhenTooLarge() {
        // given
        HttpRequestsPropertiesMatcher matcher = new HttpRequestsPropertiesMatcher(configuration, mockServerLogger);

        // when
        assertThrows(IllegalArgumentException.class, () -> matcher.apply(openAPI(reusedAtEveryLevel(40, 1, 1))));

        // then
        assertThat(matcher.getHttpRequests(), anyOf(nullValue(), empty()));
        assertThat(matcher.matches(null, request("/reuse").withMethod("POST").withHeader("Content-Type", "application/x0+json").withBody("{}")), is(false));
    }

    @Test
    public void shouldBuildSpecThatReusesSchemasModerately() {
        // when
        HttpRequestsPropertiesMatcher matcher = buildMatcher(reusedAtEveryLevel(8, 2, 2));

        // then
        assertThat(matcher.getHttpRequestPropertiesMatchers(), hasSize(2));
        assertThat(matcher.matches(null, request("/reuse").withMethod("POST").withHeader("Content-Type", "application/x1+json").withBody("{\"a\":{\"b\":{}}}")), is(true));
        assertThat(matcher.matches(null, request("/reuse").withMethod("POST").withHeader("Content-Type", "application/x1+json").withBody("{\"a\":{\"b\":\"not an object\"}}")), is(false));
    }

    @Test
    public void shouldBuildSpecsInTheRepository() {
        for (String spec : new String[]{
            "org/mockserver/openapi/openapi_petstore_example.json",
            "org/mockserver/openapi/openapi_circular_reference_example.json",
            "org/mockserver/openapi/openapi_31_features.yaml",
            "org/mockserver/openapi/mock-server-openapi-embedded-model.yaml"
        }) {
            assertThat(spec, buildMatcher(FileReader.readFileFromClassPathOrPath(spec)).getHttpRequestPropertiesMatchers(), not(empty()));
        }
    }

    @Test
    public void shouldCountWhatItWrites() throws Exception {
        // given
        Schema<?> shared = new StringSchema().description("shared");
        Schema<?> parent = new ObjectSchema().addProperty("a", shared).addProperty("b", shared);
        OpenAPIMatcherSchemaBudget budget = new OpenAPIMatcherSchemaBudget(10_000);

        // when
        String first = budget.write(WRITER, parent);
        String second = budget.write(WRITER, shared);

        // then
        assertThat(first, is(WRITER.writeValueAsString(parent)));
        assertThat(budget.getCharacters(), is((long) first.length() + second.length()));
    }

    @Test
    public void shouldStopWritingAtItsLimit() throws Exception {
        // given
        Schema<?> schema = new StringSchema().description("x".repeat(500));
        OpenAPIMatcherSchemaBudget budget = new OpenAPIMatcherSchemaBudget(1_000);
        budget.write(WRITER, schema);

        // when
        OpenAPIMatcherSchemaBudget.OpenAPIMatcherTooLargeException exception = assertThrows(OpenAPIMatcherSchemaBudget.OpenAPIMatcherTooLargeException.class, () -> budget.write(WRITER, schema));

        // then
        assertThat(exception.getMessage(), is("the request matcher for this specification would write more than 1000 characters of schema text, raise maxOpenAPISchemaGrowth or minOpenAPIGrowthCharacters to load it"));
    }

    @Test
    public void shouldAllowTwiceTheCheckedLimit() {
        assertThat(OpenAPIMatcherSchemaBudget.forLimit(1_000).getMaxCharacters(), is(2_000L));
        assertThat(OpenAPIMatcherSchemaBudget.forLimit(Long.MAX_VALUE - 1).getMaxCharacters(), is(Long.MAX_VALUE));
    }
}
