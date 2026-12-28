package org.mockserver.validator.jsonschema;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.testing.AllocationMeasurement;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.DEFAULT_MAX_ERROR_CHARACTERS;

/**
 * The limit on the error text one JSON Schema validation formats ({@code maxJsonSchemaErrorCharacters}).
 * Mutates system properties, so it runs in the sequential phase.
 */
public class JsonSchemaValidatorErrorLimitTest {

    private static final String KEY = "mockserver.maxJsonSchemaErrorCharacters";
    private static final String RAISE = "raise maxJsonSchemaErrorCharacters (mockserver.maxJsonSchemaErrorCharacters or MOCKSERVER_MAX_JSON_SCHEMA_ERROR_CHARACTERS) above ";
    private static final String TO_SHOW_MORE = " to show more";

    private static final String PADDING = "xxxxxxxxxx";

    private final MockServerLogger mockServerLogger = new MockServerLogger();

    @Before
    @After
    public void resetProperty() throws Exception {
        System.clearProperty(KEY);
        clearCacheEntry(KEY);
        clearProgrammaticallySetKey(KEY);
    }

    @Test
    public void shouldListEveryErrorWhenTheTextIsUnderTheLimit() {
        String result = new JsonSchemaValidator(mockServerLogger, schemaWithAllowedValues(3, "")).isValid(listOf(3), false);

        assertThat(result, is("3 errors:" + NEW_LINE +
            " - $[0]: does not have a value in the enumeration [\"e0\", \"e1\", \"e2\"]" + NEW_LINE +
            " - $[1]: does not have a value in the enumeration [\"e0\", \"e1\", \"e2\"]" + NEW_LINE +
            " - $[2]: does not have a value in the enumeration [\"e0\", \"e1\", \"e2\"]"));
    }

    @Test
    public void shouldStopFormattingErrorsOnceTheirTextReachesTheDefaultLimit() {
        JsonSchemaValidator validator = new JsonSchemaValidator(mockServerLogger, schemaWithAllowedValues(1_000, PADDING));
        String payload = listOf(1_000);
        validator.isValid(payload, false);

        long before = AllocationMeasurement.allocatedBytes();
        String result = validator.isValid(payload, false);
        long allocated = AllocationMeasurement.allocatedBytes() - before;

        assertThat((long) result.length(), lessThan(DEFAULT_MAX_ERROR_CHARACTERS + 50_000));
        assertThat(allocated, lessThan(40_000_000L));
        assertThat(head(result), startsWith("1000 errors:" + NEW_LINE + " - $[0]: does not have a value in the enumeration [\"e0" + PADDING + "\", "));
        assertThat(tail(result), endsWith(" more errors not shown, " + RAISE + DEFAULT_MAX_ERROR_CHARACTERS + TO_SHOW_MORE));
    }

    @Test
    public void shouldBoundTheReportOfManyErrors() {
        String result = new JsonSchemaValidator(mockServerLogger, schemaWithAllowedValues(1_000, PADDING)).isValid(listOf(10_000), false);

        assertThat((long) result.length(), lessThan(DEFAULT_MAX_ERROR_CHARACTERS + 50_000));
        assertThat(head(result), startsWith("10000 errors:" + NEW_LINE + " - $[0]: "));
        assertThat(tail(result), containsString(" more errors not shown"));
    }

    @Test
    public void shouldHonourAConfiguredLimitAndStillFail() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(1);

        String result = new JsonSchemaValidator(mockServerLogger, schemaWithAllowedValues(3, "")).isValid(listOf(3), true);

        assertThat(result, is("3 errors:" + NEW_LINE +
            " - $[0]: does not have a value in the enumeration [\"e0\", \"e1\", \"e2\"]" + NEW_LINE +
            " - 2 more errors not shown, " + RAISE + "1" + TO_SHOW_MORE + NEW_LINE +
            NEW_LINE +
            JsonSchemaValidator.OPEN_API_SPECIFICATION_URL));
    }

    @Test
    public void shouldNameASingleOmittedError() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(1);

        String result = new JsonSchemaValidator(mockServerLogger, schemaWithAllowedValues(3, "")).isValid(listOf(2), false);

        assertThat(result, is("2 errors:" + NEW_LINE +
            " - $[0]: does not have a value in the enumeration [\"e0\", \"e1\", \"e2\"]" + NEW_LINE +
            " - 1 more error not shown, " + RAISE + "1" + TO_SHOW_MORE));
    }

    @Test
    public void shouldCountEveryErrorWhenOnlySomeAreKept() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(32_000);
        String result = new JsonSchemaValidator(mockServerLogger, "{\"type\":\"array\",\"items\":{\"type\":\"string\"}}").isValid(numbers(5_000), false);

        assertThat(head(result), startsWith("5000 errors:" + NEW_LINE + " - $[0]: integer found, string expected"));
        assertThat(tail(result), endsWith(" more errors not shown, " + RAISE + "32000" + TO_SHOW_MORE));
        assertThat(result.split(NEW_LINE).length, lessThan(CappedErrorsExecutionContext.keptErrors(32_000) + 2));
        assertThat(result, not(containsString("error not kept")));
    }

    @Test
    public void shouldKeepABoundedNumberOfErrorObjects() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(32_000);
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7).getSchema("{\"type\":\"array\",\"items\":{\"type\":\"string\"}}", InputFormat.JSON);

        List<Error> errors = schema.validate(JsonSchemaValidator.executionContext(schema), numbers(5_000), InputFormat.JSON);

        assertThat(errors.size(), is(5_000));
        assertThat(errors.stream().filter(error -> error != CappedErrorsExecutionContext.NOT_KEPT).count(), is((long) CappedErrorsExecutionContext.keptErrors(32_000)));
    }

    @Test
    public void shouldKeepABoundedNumberOfErrorObjectsAcrossEveryBranch() {
        ConfigurationProperties.maxJsonSchemaErrorCharacters(32_000);
        StringBuilder branches = new StringBuilder("{\"anyOf\":[");
        for (int i = 0; i < 8; i++) {
            branches.append(i == 0 ? "" : ",").append("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"minLength\":").append(i).append("}}");
        }
        String anyOf = branches.append("]}").toString();
        Schema schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7).getSchema(anyOf, InputFormat.JSON);

        List<Error> plain = schema.validate(numbers(5_000), InputFormat.JSON);
        List<Error> errors = schema.validate(JsonSchemaValidator.executionContext(schema), numbers(5_000), InputFormat.JSON);
        String result = new JsonSchemaValidator(mockServerLogger, anyOf).isValid(numbers(5_000), false);

        assertThat(errors.size(), is(plain.size()));
        assertThat(errors.size(), is(40_000));
        assertThat(errors.stream().filter(error -> error != CappedErrorsExecutionContext.NOT_KEPT).count(), is((long) CappedErrorsExecutionContext.keptErrors(32_000)));
        assertThat(head(result), startsWith("40000 errors:" + NEW_LINE + " - $[0]: integer found, string expected"));
        assertThat(tail(result), endsWith(" more errors not shown, " + RAISE + "32000" + TO_SHOW_MORE));
    }

    @Test
    public void shouldReadAnInvalidLimitAsTheDefault() throws Exception {
        assertThat(ConfigurationProperties.maxJsonSchemaErrorCharacters(), is(DEFAULT_MAX_ERROR_CHARACTERS));

        System.setProperty(KEY, "0");
        clearCacheEntry(KEY);
        assertThat(ConfigurationProperties.maxJsonSchemaErrorCharacters(), is(DEFAULT_MAX_ERROR_CHARACTERS));

        System.setProperty(KEY, "not a number");
        clearCacheEntry(KEY);
        assertThat(ConfigurationProperties.maxJsonSchemaErrorCharacters(), is(DEFAULT_MAX_ERROR_CHARACTERS));

        System.setProperty(KEY, " 25 ");
        clearCacheEntry(KEY);
        assertThat(ConfigurationProperties.maxJsonSchemaErrorCharacters(), is(25L));
    }

    private static String schemaWithAllowedValues(int enumValues, String padding) {
        StringBuilder schema = new StringBuilder("{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[");
        for (int i = 0; i < enumValues; i++) {
            schema.append(i == 0 ? "" : ",").append("\"e").append(i).append(padding).append('"');
        }
        return schema.append("]}}").toString();
    }

    private static String listOf(int items) {
        StringBuilder payload = new StringBuilder("[");
        for (int i = 0; i < items; i++) {
            payload.append(i == 0 ? "" : ",").append("\"z\"");
        }
        return payload.append(']').toString();
    }

    private static String numbers(int count) {
        StringBuilder numbers = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            numbers.append(i == 0 ? "" : ",").append(i);
        }
        return numbers.append(']').toString();
    }

    // failure messages quote the actual value, so assert on its ends rather than on all of it
    private static String head(String text) {
        return text.substring(0, Math.min(200, text.length()));
    }

    private static String tail(String text) {
        return text.substring(Math.max(0, text.length() - 400));
    }

    @SuppressWarnings("unchecked")
    private static void clearCacheEntry(String key) throws Exception {
        Field cacheField = ConfigurationProperties.class.getDeclaredField("propertyCache");
        cacheField.setAccessible(true);
        Object cache = cacheField.get(null);
        if (cache instanceof Map) {
            ((Map<String, String>) cache).remove(key);
        }
    }

    @SuppressWarnings("unchecked")
    private static void clearProgrammaticallySetKey(String key) throws Exception {
        Field keysField = ConfigurationProperties.class.getDeclaredField("programmaticallySetKeys");
        keysField.setAccessible(true);
        Object keys = keysField.get(null);
        if (keys instanceof Set) {
            ((Set<String>) keys).remove(key);
        }
    }
}
