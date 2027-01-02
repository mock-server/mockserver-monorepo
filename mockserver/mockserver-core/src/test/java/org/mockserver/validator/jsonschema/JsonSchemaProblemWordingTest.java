package org.mockserver.validator.jsonschema;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.character.Character.NEW_LINE;

/**
 * The exact line the real validator gives for each JSON Schema error class, so a library upgrade that changes what
 * the problems are built from shows up here as wording drift.
 */
public class JsonSchemaProblemWordingTest {

    private static final MockServerLogger LOGGER = new MockServerLogger();

    @Test
    public void shouldWordEachKeyword() {
        assertReport("{\"properties\":{\"id\":{\"type\":\"integer\"}}}", "{\"id\":\"abc\"}", "$.id: expected an integer, found \"abc\"");
        assertReport("{\"type\":[\"integer\",\"null\"]}", "\"abc\"", "$: expected an integer or null, found \"abc\"");
        assertReport("{\"type\":[\"string\",\"integer\",\"null\"]}", "true", "$: expected a string, an integer or null, found true");
        assertReport("{\"type\":\"string\"}", "{\"a\":1}", "$: expected a string, found an object");
        assertReport("{\"type\":\"string\"}", "[1,2]", "$: expected a string, found an array of 2 items");
        assertReport("{\"properties\":{\"address\":{\"required\":[\"zip\"]}}}", "{\"address\":{}}", "$.address.zip: required field is missing");
        assertReport("{\"properties\":{\"status\":{\"enum\":[\"ACTIVE\",\"INACTIVE\"]}}}", "{\"status\":\"DELETED\"}", "$.status: expected one of \"ACTIVE\", \"INACTIVE\", found \"DELETED\"");
        assertReport("{\"type\":\"string\",\"maxLength\":3}", "\"abcdef\"", "$: must be at most 3 characters, found 6");
        assertReport("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}", "{\"password\":\"s3cr3t\"}", "$.password: field is not allowed, the schema does not allow additional properties");
        assertReport("{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{\"a\":{}},\"unevaluatedProperties\":false}", "{\"a\":1,\"b\":2}", "$.b: field is not allowed, the schema does not allow unevaluated properties");
        assertReport("{\"type\":\"string\",\"format\":\"email\"}", "\"not-an-email\"", "$: is not a valid email address, found \"not-an-email\"");
        assertReport("{\"type\":\"string\",\"format\":\"ipv4\"}", "\"1.2.3\"", "$: is not a valid IPv4 address, found \"1.2.3\"");
        assertReport("{\"const\":\"abc\"}", "\"abd\"", "$: expected \"abc\", found \"abd\"");
        assertReport("{\"minimum\":10}", "5", "$: must be at least 10, found 5");
        assertReport("{\"exclusiveMinimum\":10}", "10", "$: must be greater than 10, found 10");
        assertReport("{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"maximum\":5,\"exclusiveMaximum\":true}", "5", "$: must be less than 5, found 5");
        assertReport("{\"not\":{\"type\":\"string\"}}", "\"a\"", "$: must not match the schema {\"type\":\"string\"}");
        assertReport("{\"properties\":{\"a\":false}}", "{\"a\":1}", "$.a: is not allowed, its schema is false");
        assertReport("{\"properties\":{\"a b\":{\"properties\":{\"x.y\":{\"type\":\"string\"}}}}}", "{\"a b\":{\"x.y\":1}}", "$['a b']['x.y']: expected a string, found 1");
        assertReport("{\"type\":\"objectt\"}", "{}", "$: cannot be checked, because the schema's type \"objectt\" is not a JSON Schema type (string, number, integer, boolean, object, array or null)");
        // keywords without their own wording keep the library's message
        assertReport("{\"uniqueItems\":true}", "[1,1]", "$: must have only unique items in the array");
    }

    @Test
    public void shouldListSeveralProblemsByLocation() {
        assertReport("{\"type\":\"string\",\"minLength\":3,\"pattern\":\"^[a-z]+$\"}", "\"B1\"",
            "$: does not match the pattern ^[a-z]+$, found \"B1\"",
            "$: must be at least 3 characters, found 2");
        assertReport("{\"multipleOf\":2,\"maximum\":5}", "7",
            "$: must be a multiple of 2, found 7",
            "$: must be at most 5, found 7");
        assertReport("{\"properties\":{\"tags\":{\"type\":\"array\",\"maxItems\":1,\"items\":{\"type\":\"string\"}}}}", "{\"tags\":[\"a\",2]}",
            "$.tags: must have at most 1 item, found 2",
            "$.tags[1]: expected a string, found 2");
        assertReport("{\"type\":\"object\",\"required\":[\"id\",\"name\"]}", "{}",
            "$.id: required field is missing",
            "$.name: required field is missing");
    }

    @Test
    public void shouldSayWhichAlternativeOfAOneOfOrAnyOfEachProblemIsIn() {
        assertReport("{\"oneOf\":[{\"required\":[\"card\"]},{\"required\":[\"iban\"]}]}", "{}",
            "$: must match exactly one of 2 alternatives, matched none",
            "$.card: required field is missing (alternative 1 of 2)",
            "$.iban: required field is missing (alternative 2 of 2)");
        assertReport("{\"oneOf\":[{\"type\":\"string\"},{\"type\":\"string\"}]}", "\"a\"",
            "$: must match exactly one of 2 alternatives, matched 2");
        assertReport("{\"anyOf\":[{\"type\":\"string\"},{\"minimum\":10}]}", "5",
            "$: must match at least one of 2 alternatives, matched none",
            "$: expected a string, found 5 (alternative 1 of 2)",
            "$: must be at least 10, found 5 (alternative 2 of 2)");
        assertReport("{\"properties\":{\"pay\":{\"anyOf\":[{\"properties\":{\"card\":{\"pattern\":\"^[0-9]{16}$\"}}},{\"required\":[\"iban\"]}]}}}", "{\"pay\":{\"card\":\"x\"}}",
            "$.pay: must match at least one of 2 alternatives, matched none",
            "$.pay.card: does not match the pattern ^[0-9]{16}$, found \"x\" (alternative 1 of 2)",
            "$.pay.iban: required field is missing (alternative 2 of 2)");
        // every allOf member must hold, so its problems are listed without alternatives
        assertReport("{\"allOf\":[{\"type\":\"string\"},{\"minimum\":10}]}", "5",
            "$: expected a string, found 5",
            "$: must be at least 10, found 5");
    }

    @Test
    public void shouldExplainADocumentThatIsNotJson() {
        assertReport("{\"type\":\"object\"}", "{\"id\": 1, \"name\"", "not valid JSON at line 1, column 17: it ends before it is complete");
        assertReport("{\"type\":\"object\"}", "hello", "not valid JSON at line 1, column 1: found an unquoted word of 5 characters where a JSON value was expected; put a string in double quotes");
    }

    @Test
    public void shouldExplainAnUndecidedValidationWithoutAClassName() {
        String report = new JsonSchemaValidator(LOGGER, "{\"$ref\":\"#/definitions/missing\"}").isValid("{}", false);

        assertThat(report, is("1 error:" + NEW_LINE + " - the schema cannot be checked, because its $ref \"#/definitions/missing\" does not resolve to anything in the schema, "
            + "so it never matches, even when negated; correct the $ref or add what it refers to"));
        assertThat(report, not(containsString("Exception")));
        assertThat(report, not(containsString("does not match the expected JSON schema")));
    }

    @Test
    public void shouldCapTheValuesAnEnumProblemLists() {
        StringBuilder schema = new StringBuilder("{\"enum\":[");
        for (int i = 0; i < 10_000; i++) {
            schema.append(i == 0 ? "" : ",").append("\"v").append(i).append('"');
        }

        assertReport(schema.append("]}").toString(), "\"z\"",
            "$: expected one of \"v0\", \"v1\", \"v2\", \"v3\", \"v4\", \"v5\", \"v6\", \"v7\", \"v8\", \"v9\" and 9990 more, found \"z\"");
    }

    @Test
    public void shouldDescribeALongValueByItsLengthRatherThanShowingPartOfIt() {
        String longValue = "s3cr3t".repeat(20);

        assertReport("{\"type\":\"string\",\"maxLength\":3}", "\"" + "x".repeat(5000) + "\"", "$: must be at most 3 characters, found 5000");
        assertReport("{\"type\":\"integer\"}", "\"" + longValue + "\"", "$: expected an integer, found a string of 120 characters");
    }

    @Test
    public void shouldNotShowAValueItsRedactorHides() {
        SchemaProblemReport report = new JsonSchemaValidator(LOGGER, "{\"type\":\"string\",\"pattern\":\"^Bearer [a-z]+$\"}").report("\"Basic s3cr3t-token\"", SchemaProblems.HIDE_VALUES);

        assertThat(report.text(), is("1 error:" + NEW_LINE + " - $: does not match the pattern ^Bearer [a-z]+$, found a redacted value"));
        assertThat(report.getProblems().get(0).getFound(), is("a redacted value"));
    }

    @Test
    public void shouldGiveEachProblemItsStructuredFields() {
        SchemaProblemReport report = new JsonSchemaValidator(LOGGER, "{\"properties\":{\"tags\":{\"items\":{\"type\":\"string\"}}}}").report("{\"tags\":[\"a\",2]}", SchemaProblems.SHOW_VALUES);
        SchemaProblem problem = report.getProblems().get(0);

        assertThat(problem.getKind(), is(SchemaProblem.Kind.TYPE));
        assertThat(problem.getKeyword(), is("type"));
        assertThat(problem.getLocation(), is("$.tags[1]"));
        assertThat(problem.getPointer(), is("/tags/1"));
        assertThat(problem.getExpected(), is("string"));
        assertThat(problem.getFound(), is("2"));
        assertThat(problem.getMessage(), is("expected a string, found 2"));
    }

    @Test
    public void shouldNameALongPropertyInLinearTime() {
        JsonSchemaValidator validator = new JsonSchemaValidator(LOGGER, "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{}}");
        validator.isValid("{\"x\":1}", false);

        assertThat(validator.isValid("{\"" + "$".repeat(49_000) + "\":1}", false), is("1 error:" + NEW_LINE + " - $['" + "$".repeat(80) + "...']: field is not allowed, the schema does not allow additional properties"));
        // ten times the name costs about ten times as much, where a regex over the message cost about a hundred times
        long shorter = fastestNanos(validator, 4_900);
        long longer = fastestNanos(validator, 49_000);
        assertThat(longer, lessThan(30 * shorter + TimeUnit.MILLISECONDS.toNanos(200)));
    }

    @Test
    public void shouldNameTheCombinatorOfANestedAlternative() {
        String report = new JsonSchemaValidator(LOGGER, "{\"oneOf\":[{\"anyOf\":[{\"type\":\"string\"},{\"type\":\"integer\"}]},{\"type\":\"boolean\"}]}").isValid("null", false);

        assertThat(report, containsString(" - $: expected a string, found null (anyOf alternative 1 of 2)"));
        assertThat(report, containsString(" - $: expected an integer, found null (anyOf alternative 2 of 2)"));
        assertThat(report, containsString(" - $: expected a boolean, found null (alternative 2 of 2)"));
    }

    private static long fastestNanos(JsonSchemaValidator validator, int nameLength) {
        String document = "{\"" + "$".repeat(nameLength) + "\":1}";
        long fastest = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            long start = System.nanoTime();
            validator.isValid(document, false);
            fastest = Math.min(fastest, System.nanoTime() - start);
        }
        return fastest;
    }

    @Test
    public void shouldListAtMostTheDisplayLimitOfManyProblems() {
        StringBuilder numbers = new StringBuilder("[");
        for (int i = 0; i < 100_000; i++) {
            numbers.append(i == 0 ? "" : ",").append(i);
        }
        String report = new JsonSchemaValidator(LOGGER, "{\"type\":\"array\",\"items\":{\"type\":\"string\"}}").isValid(numbers.append(']').toString(), false);

        assertThat(report, startsWith("100000 errors:" + NEW_LINE + " - $[0]: expected a string, found 0" + NEW_LINE));
        assertThat(report.split(NEW_LINE).length, is(SchemaProblemReport.MAX_PROBLEMS_SHOWN + 2));
        assertThat(report, containsString(NEW_LINE + " - $[1]: expected a string, found 1" + NEW_LINE + " - $[2]: expected a string, found 2" + NEW_LINE));
        assertThat(report, containsString(NEW_LINE + " - $[24]: expected a string, found 24" + NEW_LINE + " - 99975 more errors not shown"));
    }

    private static void assertReport(String schema, String json, String... lines) {
        StringBuilder expected = new StringBuilder().append(lines.length).append(lines.length > 1 ? " errors:" : " error:");
        for (String line : lines) {
            expected.append(NEW_LINE).append(" - ").append(line);
        }
        assertThat("schema " + schema + " for " + json, new JsonSchemaValidator(LOGGER, schema).isValid(json, false), is(expected.toString()));
    }
}
