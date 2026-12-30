package org.mockserver.matchers;

import io.swagger.v3.oas.models.OpenAPI;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.OpenAPIDefinition;
import org.mockserver.openapi.OpenAPIParser;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.JsonBody.json;

/**
 * A response body found to be a plain object must not change how the spec resolves, such as by making the response
 * unequal to an identical request body, which swagger-parser's OpenAPI 3.1 resolution then copies and loses
 * {@code required} names that are not in {@code properties}.
 */
public class OpenAPIPlainObjectResponseRequestMatchingTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenAPIPlainObjectResponseRequestMatchingTest.class);
    private static final String SCHEMA = "{type: object, properties: {a: {type: string}}, required: [a, z]}";
    private static final String CONTENT = "{content: {application/json: {schema: " + SCHEMA + "}}}";

    @Test
    public void shouldStillRequireARequestBodyPropertyWhenAnEarlierResponseHasTheSameSchema() {
        for (String version : List.of("3.0.3", "3.1.0")) {
            String spec = "openapi: " + version + "\ninfo: {title: shared, version: '1'}\npaths:\n"
                + "  /q:\n    get:\n      operationId: getOp\n      responses:\n        '200': {description: ok, content: {application/json: {schema: " + SCHEMA + "}}}\n"
                + "  /p:\n    post:\n      operationId: postOp\n      requestBody: " + CONTENT + "\n      responses:\n        '204': {description: none}\n";

            OpenAPI openAPI = OpenAPIParser.loadOpenAPI(spec, LOGGER, null).openAPI();

            assertThat(version, openAPI.getPaths().get("/q").getGet().getResponses().get("200").getContent().get("application/json").getSchema().getRequired(), is(List.of("a", "z")));
            assertThat(version, openAPI.getPaths().get("/p").getPost().getRequestBody().getContent().get("application/json").getSchema().getRequired(), is(List.of("a", "z")));
            assertMatchesOnlyWithZ(version, spec);
        }
    }

    @Test
    public void shouldStillRequireARequestAndResponseBodyPropertyWhenTheyHaveTheSameSchema() {
        for (String version : List.of("3.0.3", "3.1.0")) {
            String spec = "openapi: " + version + "\ninfo: {title: shared, version: '1'}\npaths:\n"
                + "  /p:\n    post:\n      operationId: postOp\n      requestBody: " + CONTENT + "\n"
                + "      responses:\n        '200': {description: ok, content: {application/json: {schema: " + SCHEMA + "}}}\n";

            OpenAPI openAPI = OpenAPIParser.loadOpenAPI(spec, LOGGER, null).openAPI();

            assertThat(version, openAPI.getPaths().get("/p").getPost().getRequestBody().getContent().get("application/json").getSchema().getRequired(), is(List.of("a", "z")));
            assertThat(version, openAPI.getPaths().get("/p").getPost().getResponses().get("200").getContent().get("application/json").getSchema().getRequired(), is(List.of("a", "z")));
            assertMatchesOnlyWithZ(version, spec);
        }
    }

    private static void assertMatchesOnlyWithZ(String version, String spec) {
        HttpRequestsPropertiesMatcher matcher = new HttpRequestsPropertiesMatcher(configuration(), LOGGER);
        matcher.update(new Expectation(new OpenAPIDefinition().withSpecUrlOrPayload(spec).withOperationId("postOp")));

        assertThat(version, matcher.matches(request().withMethod("POST").withPath("/p").withHeader("content-type", "application/json").withBody(json("{\"a\":\"x\"}"))), is(false));
        assertThat(version, matcher.matches(request().withMethod("POST").withPath("/p").withHeader("content-type", "application/json").withBody(json("{\"a\":\"x\",\"z\":\"y\"}"))), is(true));
    }
}
