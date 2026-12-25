package org.mockserver.openapi;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.OpenAPIDefinition;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * The example request of an operation writes each array or object parameter with its {@code style} and
 * {@code explode}, and {@link OpenAPIRequestValidator} reads it back, through
 * {@link OpenApiStyleParameterDeserializer}, as valid against the parameter's schema.
 */
public class OpenApiParameterStyleExamplesTest {

    private static final MockServerLogger LOGGER = new MockServerLogger(OpenApiParameterStyleExamplesTest.class);
    private static final String ARRAY = "{type: array, items: {type: integer, maximum: 999}}";
    private static final String ARRAY_EXAMPLE = "[3, 4, 5]";
    private static final String OBJECT = "{type: object, properties: {R: {type: integer, maximum: 999}, G: {type: integer, maximum: 999}}}";
    private static final String OBJECT_EXAMPLE = "{R: 100, G: 200}";

    // ---- path ----

    @Test
    public void shouldWritePathArrayWithSimpleStyle() {
        assertThat(path(null, null, ARRAY, ARRAY_EXAMPLE), is("/items/3,4,5"));
        assertThat(path("simple", true, ARRAY, ARRAY_EXAMPLE), is("/items/3,4,5"));
    }

    @Test
    public void shouldWritePathObjectWithSimpleStyle() {
        assertThat(path("simple", false, OBJECT, OBJECT_EXAMPLE), is("/items/R,100,G,200"));
        assertThat(path("simple", true, OBJECT, OBJECT_EXAMPLE), is("/items/R=100,G=200"));
    }

    @Test
    public void shouldWritePathArrayAndObjectWithLabelStyle() {
        assertThat(path("label", false, ARRAY, ARRAY_EXAMPLE), is("/items/.3,4,5"));
        assertThat(path("label", true, ARRAY, ARRAY_EXAMPLE), is("/items/.3.4.5"));
        assertThat(path("label", false, OBJECT, OBJECT_EXAMPLE), is("/items/.R,100,G,200"));
        assertThat(path("label", true, OBJECT, OBJECT_EXAMPLE), is("/items/.R=100.G=200"));
    }

    @Test
    public void shouldWritePathArrayAndObjectWithMatrixStyle() {
        assertThat(path("matrix", false, ARRAY, ARRAY_EXAMPLE), is("/items/;p=3,4,5"));
        assertThat(path("matrix", true, ARRAY, ARRAY_EXAMPLE), is("/items/;p=3;p=4;p=5"));
        assertThat(path("matrix", false, OBJECT, OBJECT_EXAMPLE), is("/items/;p=R,100,G,200"));
        assertThat(path("matrix", true, OBJECT, OBJECT_EXAMPLE), is("/items/;R=100;G=200"));
    }

    // ---- query ----

    @Test
    public void shouldWriteQueryArrayWithFormStyle() {
        // form explodes by default: one parameter per item
        assertThat(exampleRequest("query", null, null, ARRAY, ARRAY_EXAMPLE).getQueryStringParameters().getValues("p"), contains("3", "4", "5"));
        assertThat(exampleRequest("query", "form", false, ARRAY, ARRAY_EXAMPLE).getQueryStringParameters().getValues("p"), contains("3,4,5"));
    }

    @Test
    public void shouldWriteQueryArrayWithSpaceAndPipeDelimitedStyles() {
        assertThat(exampleRequest("query", "spaceDelimited", false, ARRAY, ARRAY_EXAMPLE).getQueryStringParameters().getValues("p"), contains("3 4 5"));
        assertThat(exampleRequest("query", "pipeDelimited", false, ARRAY, ARRAY_EXAMPLE).getQueryStringParameters().getValues("p"), contains("3|4|5"));
        assertThat(exampleRequest("query", "pipeDelimited", true, ARRAY, ARRAY_EXAMPLE).getQueryStringParameters().getValues("p"), contains("3", "4", "5"));
    }

    @Test
    public void shouldWriteQueryObjectWithFormStyle() {
        HttpRequest exploded = exampleRequest("query", null, null, OBJECT, OBJECT_EXAMPLE);
        assertThat(exploded.getFirstQueryStringParameter("R"), is("100"));
        assertThat(exploded.getFirstQueryStringParameter("G"), is("200"));
        assertThat(exploded.getQueryStringParameters().containsEntry("p"), is(false));

        assertThat(exampleRequest("query", "form", false, OBJECT, OBJECT_EXAMPLE).getFirstQueryStringParameter("p"), is("R,100,G,200"));
    }

    @Test
    public void shouldWriteQueryObjectWithDeepObjectStyle() {
        HttpRequest request = exampleRequest("query", "deepObject", true, OBJECT, OBJECT_EXAMPLE);
        assertThat(request.getFirstQueryStringParameter("p[R]"), is("100"));
        assertThat(request.getFirstQueryStringParameter("p[G]"), is("200"));
    }

    // ---- header and cookie ----

    @Test
    public void shouldWriteHeaderArrayAndObjectWithSimpleStyle() {
        assertThat(exampleRequest("header", null, null, ARRAY, ARRAY_EXAMPLE).getFirstHeader("p"), is("3,4,5"));
        assertThat(exampleRequest("header", null, null, OBJECT, OBJECT_EXAMPLE).getFirstHeader("p"), is("R,100,G,200"));
        assertThat(exampleRequest("header", "simple", true, OBJECT, OBJECT_EXAMPLE).getFirstHeader("p"), is("R=100,G=200"));
    }

    @Test
    public void shouldWriteCookieArrayAndObjectAsOneCommaSeparatedValue() {
        assertThat(cookie(exampleRequest("cookie", null, null, ARRAY, ARRAY_EXAMPLE)), is("3,4,5"));
        assertThat(cookie(exampleRequest("cookie", "form", false, OBJECT, OBJECT_EXAMPLE)), is("R,100,G,200"));
    }

    // ---- generated values and other sources ----

    @Test
    public void shouldWriteGeneratedArraysAndObjectsWithTheirStyle() {
        assertThat(exampleRequest("query", "form", false, ARRAY, null).getFirstQueryStringParameter("p"), matchesPattern("\\d+(,\\d+)*"));
        assertThat(exampleRequest("header", null, null, ARRAY, null).getFirstHeader("p"), matchesPattern("\\d+(,\\d+)*"));
        assertThat(path("label", true, ARRAY, null), matchesPattern("/items/\\.\\d+(\\.\\d+)*"));
        HttpRequest deepObject = exampleRequest("query", "deepObject", true, OBJECT, null);
        assertThat(deepObject.getFirstQueryStringParameter("p[R]"), matchesPattern("\\d+"));
    }

    @Test
    public void shouldWriteDefaultAndEnumArraysWithTheirStyle() {
        assertThat(exampleRequest("header", null, null, "{type: array, items: {type: integer}, default: [7, 8]}", null).getFirstHeader("p"), is("7,8"));
        assertThat(exampleRequest("query", "pipeDelimited", false, "{type: array, items: {type: string}, enum: [[a, b]]}", null).getFirstQueryStringParameter("p"), is("a|b"));
    }

    @Test
    public void shouldKeepAStringExampleOfAnArrayParameterAsWritten() {
        assertThat(exampleRequest("query", "form", false, ARRAY, "'1,2'").getFirstQueryStringParameter("p"), is("1,2"));
    }

    @Test
    public void shouldKeepAParameterDescribedByContentAsJson() {
        String spec = "openapi: 3.0.3\n"
            + "info: {title: t, version: '1'}\n"
            + "paths:\n"
            + "  /items:\n"
            + "    get:\n"
            + "      operationId: op\n"
            + "      parameters:\n"
            + "        - name: p\n"
            + "          in: query\n"
            + "          required: true\n"
            + "          content:\n"
            + "            application/json:\n"
            + "              schema: " + OBJECT + "\n"
            + "          example: " + OBJECT_EXAMPLE + "\n"
            + "      responses:\n"
            + "        '204': {description: ok}\n";
        assertThat(new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op").getFirstQueryStringParameter("p"), is("{\"R\":100,\"G\":200}"));
    }

    // ---- empty arrays and objects ----

    @Test
    public void shouldLeaveOutAnOptionalParameterWhoseArrayOrObjectIsEmpty() {
        for (String in : List.of("query", "header", "cookie")) {
            for (String schema : List.of("{type: array, items: {type: integer}, default: []}", "{type: object, default: {}}")) {
                HttpRequest request = exampleRequest(in, false, null, null, schema, null, true);
                assertThat(in + " " + schema, request.getQueryStringParameterList(), is(empty()));
                assertThat(in + " " + schema, request.getHeaderList(), is(empty()));
                assertThat(in + " " + schema, request.getCookieList(), is(empty()));
            }
        }
    }

    @Test
    public void shouldWriteARequiredEmptyArrayWithTheEmptyFormOfItsStyle() {
        String emptyArray = "{type: array, items: {type: integer}, default: []}";
        assertThat(exampleRequest("path", true, "matrix", false, emptyArray, null, false).getPath().getValue(), is("/items/;p"));
        assertThat(exampleRequest("path", true, "matrix", true, emptyArray, null, false).getPath().getValue(), is("/items/;p"));
        assertThat(exampleRequest("path", true, "label", false, emptyArray, null, false).getPath().getValue(), is("/items/."));
        assertThat(exampleRequest("path", true, "label", true, emptyArray, null, false).getPath().getValue(), is("/items/."));
        assertThat(exampleRequest("path", true, "simple", false, emptyArray, null, false).getPath().getValue(), is("/items/"));
        assertThat(exampleRequest("query", true, "form", false, emptyArray, null, false).getQueryStringParameters().getValues("p"), contains(""));
        assertThat(exampleRequest("header", true, null, null, emptyArray, null, false).getFirstHeader("p"), is(""));
    }

    // ---- webhooks ----

    @Test
    public void shouldBuildAnExampleRequestForEveryOperationThatHasAnExpectationIncludingWebhooks() {
        for (String spec : List.of(
            "org/mockserver/openapi/openapi_31_webhooks_only.yaml",
            "org/mockserver/openapi/openapi_31_features.yaml",
            "org/mockserver/openapi/openapi_operationid_collision.yaml"
        )) {
            OpenAPIConverter converter = new OpenAPIConverter(LOGGER);
            Map<String, HttpRequest> requests = converter.buildExampleRequests(spec);
            List<String> operationIds = converter.buildExpectations(spec, null).stream()
                .map(Expectation::getHttpRequest)
                .map(request -> ((OpenAPIDefinition) request).getOperationId())
                .distinct()
                .collect(Collectors.toList());
            assertThat(spec, requests.keySet(), containsInAnyOrder(operationIds.toArray()));
        }
    }

    @Test
    public void shouldGiveAWebhookExampleRequestTheWebhookPathItsExpectationMatches() {
        String spec = "org/mockserver/openapi/openapi_31_webhooks_only.yaml";
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("onNewPet");
        assertThat(request.getMethod().getValue(), is("POST"));
        assertThat(request.getPath().getValue(), is("/webhook:newPet"));
        assertThat(request.getBodyAsString(), containsString("\"id\""));
        assertThat(OpenAPIRequestValidator.validate(spec, request, LOGGER), is(empty()));
    }

    // ---- helpers ----

    private static String path(String style, Boolean explode, String schema, String example) {
        return exampleRequest("path", style, explode, schema, example).getPath().getValue();
    }

    private static String cookie(HttpRequest request) {
        return request.getCookieList().stream().filter(cookie -> "p".equals(cookie.getName().getValue())).findFirst().orElseThrow().getValue().getValue();
    }

    /**
     * @return the example request of an operation with one required parameter {@code p}, after checking that
     * {@link OpenAPIRequestValidator} finds it valid
     */
    private static HttpRequest exampleRequest(String in, String style, Boolean explode, String schema, String example) {
        return exampleRequest(in, true, style, explode, schema, example, true);
    }

    private static HttpRequest exampleRequest(String in, boolean required, String style, Boolean explode, String schema, String example, boolean validate) {
        String pathTemplate = "path".equals(in) ? "/items/{p}" : "/items";
        String spec = "openapi: 3.0.3\n"
            + "info: {title: t, version: '1'}\n"
            + "paths:\n"
            + "  " + pathTemplate + ":\n"
            + "    get:\n"
            + "      operationId: op\n"
            + "      parameters:\n"
            + "        - name: p\n"
            + "          in: " + in + "\n"
            + "          required: " + required + "\n"
            + (style != null ? "          style: " + style + "\n" : "")
            + (explode != null ? "          explode: " + explode + "\n" : "")
            + "          schema: " + schema + "\n"
            + (example != null ? "          example: " + example + "\n" : "")
            + "      responses:\n"
            + "        '204': {description: ok}\n";
        HttpRequest request = new OpenAPIConverter(LOGGER).buildExampleRequests(spec).get("op");
        assertThat("example request of " + in + " " + style + " explode=" + explode + " " + schema, request, is(notNullValue()));
        if (validate) {
            assertThat("validation of " + request, OpenAPIRequestValidator.validate(spec, request, LOGGER, pathTemplate), is(empty()));
        }
        return request;
    }
}
