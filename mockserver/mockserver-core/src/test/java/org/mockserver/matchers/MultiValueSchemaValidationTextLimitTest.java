package org.mockserver.matchers;

import org.junit.Test;
import org.mockserver.codec.ExpandedParameterDecoder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.Cookie;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.Parameter;
import org.mockserver.model.RequestDefinition;
import org.mockserver.testing.AllocationMeasurement;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.NottableSchemaString.schemaString;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.OpenAPIDefinition.openAPI;
import static org.mockserver.model.ParameterBody.params;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS;

/**
 * A serving scan's contexts keep at most about {@code maxJsonSchemaErrorCharacters} of validation text between them
 * however many values of a request fail a schema-valued header, query parameter, form parameter or OpenAPI
 * parameter, and a header or cookie value is only validated when its key matches. Reads only the default limit, so it is parallel-safe.
 */
public class MultiValueSchemaValidationTextLimitTest {

    private static final int VALUES = 2_000;
    // a form body with more values than this is not matched at all, so it is never validated
    private static final int FORM_VALUES = ExpandedParameterDecoder.MAX_FORM_PARAMETERS;
    private static final String SCHEMA = enumSchema(1_000);
    private static final String ALLOWED_VALUE = allowed(7);
    private static final Configuration CONFIGURATION = Configuration.configuration();
    private static final MockServerLogger LOGGER = new MockServerLogger();

    @Test
    public void shouldKeepTheValidationTextOfManyHeaderValuesWithinTheLimit() {
        assertWithinTheLimit(
            request("/p").withHeader(Header.header(string("x-h"), schemaString(SCHEMA))),
            request("/p").withHeader(Header.header("x-h", values("z", VALUES))),
            request("/p").withHeader(Header.header("x-h", values(ALLOWED_VALUE, VALUES))),
            VALUES,
            true
        );
    }

    @Test
    public void shouldKeepTheValidationTextOfManyQueryParameterValuesWithinTheLimit() {
        assertWithinTheLimit(
            request("/p").withQueryStringParameter(Parameter.param(string("x-h"), schemaString(SCHEMA))),
            request("/p").withQueryStringParameter(Parameter.param("x-h", values("z", VALUES))),
            request("/p").withQueryStringParameter(Parameter.param("x-h", values(ALLOWED_VALUE, VALUES))),
            VALUES,
            true
        );
    }

    @Test
    public void shouldKeepTheValidationTextOfManyFormParameterValuesWithinTheLimit() {
        assertWithinTheLimit(
            request("/p").withBody(params(Parameter.param(string("x-h"), schemaString(SCHEMA)))),
            request("/p").withBody(params(Parameter.param("x-h", values("z", FORM_VALUES)))),
            request("/p").withBody(params(Parameter.param("x-h", values(ALLOWED_VALUE, FORM_VALUES)))),
            FORM_VALUES,
            true
        );
    }

    @Test
    public void shouldKeepTheValidationTextOfManyOpenApiHeaderValuesWithinTheLimit() {
        String spec = "{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{\"/p\":{\"get\":{\"operationId\":\"get\","
            + "\"parameters\":[{\"name\":\"x-h\",\"in\":\"header\",\"required\":true,\"schema\":" + SCHEMA + "}],"
            + "\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        assertWithinTheLimit(
            openAPI(spec),
            request("/p").withMethod("GET").withHeader(Header.header("x-h", values("z", VALUES))),
            request("/p").withMethod("GET").withHeader(Header.header("x-h", ALLOWED_VALUE)),
            VALUES,
            false
        );
    }

    @Test
    public void shouldOnlyValidateTheValuesOfMatchingKeys() {
        HttpRequestMatcher headers = matcher(request("/p").withHeader(Header.header(string("x-h"), schemaString(SCHEMA))));
        HttpRequestMatcher cookies = matcher(request("/p").withCookie(Cookie.cookie(string("x-h"), schemaString(SCHEMA))));
        List<Header> otherHeaders = new ArrayList<>();
        List<Cookie> otherCookies = new ArrayList<>();
        for (int i = 0; i < 10 * VALUES; i++) {
            otherHeaders.add(Header.header("h" + i, "z"));
            otherCookies.add(Cookie.cookie("c" + i, "z"));
        }
        HttpRequest manyHeaders = request("/p").withHeaders(otherHeaders);
        HttpRequest manyCookies = request("/p").withCookies(otherCookies);
        headers.matches(scanContext(manyHeaders), manyHeaders);
        cookies.matches(scanContext(manyCookies), manyCookies);

        long before = AllocationMeasurement.allocatedBytes();
        MatchDifference headerContext = scanContext(manyHeaders);
        boolean headersMatch = headers.matches(headerContext, manyHeaders);
        MatchDifference cookieContext = scanContext(manyCookies);
        boolean cookiesMatch = cookies.matches(cookieContext, manyCookies);
        long allocated = AllocationMeasurement.allocatedBytes() - before;

        assertThat(headersMatch, is(false));
        assertThat(cookiesMatch, is(false));
        assertThat(allText(headerContext), not(containsString("schema match failed")));
        assertThat(allText(cookieContext), not(containsString("schema match failed")));
        AllocationMeasurement.assumeHttpRequestIsNotInstrumented();
        // the bound is far below validating every value against the 1,000-value enum
        assertThat(allocated, lessThan(200_000_000L));
    }

    /**
     * @param valueCount the number of values in {@code failing}
     * @param everyValueValidated whether the matcher validates every value rather than stopping at the first that fails
     */
    private static void assertWithinTheLimit(RequestDefinition expected, HttpRequest failing, HttpRequest passing, int valueCount, boolean everyValueValidated) {
        HttpRequestMatcher matcher = matcher(expected);
        MatchDifference context = scanContext(failing);

        assertThat(matcher.matches(context, failing), is(false));
        assertThat(matcher.matches(null, failing), is(false));
        assertThat(matcher.matches(scanContext(passing), passing), is(true));
        long characters = characters(context);
        // each failing value would record the schema and a report listing its enumeration
        assertThat(characters, lessThan(DEFAULT_MAX_ERROR_CHARACTERS + 4L * SCHEMA.length() + 100L * valueCount));
        assertThat(allText(context), containsString("expected one of "));
        if (everyValueValidated) {
            assertThat(characters, greaterThan((long) DEFAULT_MAX_ERROR_CHARACTERS / 2));
            assertThat(allText(context), containsString("1 error not shown, raise maxJsonSchemaErrorCharacters"));
        }
    }

    private static HttpRequestMatcher matcher(RequestDefinition expected) {
        return new MatcherBuilder(CONFIGURATION, LOGGER).transformsToMatcher(expected);
    }

    private static MatchDifference scanContext(HttpRequest request) {
        return new MatchDifference(true, request).withNotMatchedLogBudget(NotMatchedLogBudget.forScan(-1));
    }

    private static long characters(MatchDifference context) {
        return allText(context).length();
    }

    private static String allText(MatchDifference context) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<MatchDifference.Field, List<String>> differences : context.getAllDifferences().entrySet()) {
            for (String difference : differences.getValue()) {
                text.append(difference);
            }
        }
        return text.toString();
    }

    private static List<String> values(String value, int count) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add(value);
        }
        return values;
    }

    // long enough that a report listing the first allowed values keeps each failure's text near 1,000 characters
    private static String allowed(int i) {
        return "value" + i + "-" + "x".repeat(66);
    }

    private static String enumSchema(int allowedValues) {
        StringBuilder schema = new StringBuilder("{\"type\":\"string\",\"enum\":[");
        for (int i = 0; i < allowedValues; i++) {
            schema.append(i == 0 ? "" : ",").append('"').append(allowed(i)).append('"');
        }
        return schema.append("]}").toString();
    }
}
