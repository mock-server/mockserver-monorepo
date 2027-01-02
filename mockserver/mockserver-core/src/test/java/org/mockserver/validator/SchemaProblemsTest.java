package org.mockserver.validator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.validator.jsonschema.JsonSchemaValidator;

import java.util.function.UnaryOperator;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.fail;

public class SchemaProblemsTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Test
    public void shouldSayWhereADocumentEndsTooEarly() {
        SchemaProblem problem = SchemaProblems.notJson(parseFailure("{\"id\": 1, \"name\""), SchemaProblems.SHOW_VALUES);

        assertThat(problem.getKind(), is(SchemaProblem.Kind.NOT_JSON));
        assertThat(problem.line(), is("not valid JSON at line 1, column 17: it ends before it is complete"));
    }

    @Test
    public void shouldSayWhatTextIsNotJsonWithoutJacksonJargon() {
        SchemaProblem problem = SchemaProblems.notJson(parseFailure("hello"), SchemaProblems.SHOW_VALUES);

        assertThat(problem.line(), is("not valid JSON at line 1, column 1: found an unquoted word of 5 characters where a JSON value was expected; put a string in double quotes"));
        assertThat(problem.line(), not(containsString("StreamReadFeature")));
        assertThat(problem.line(), not(containsString("Exception")));
    }

    @Test
    public void shouldDescribeEveryParseFailureInItsOwnWordsWithoutTheParsersText() {
        String[][] cases = {
            {"{\"id\" 1}", "not valid JSON at line 1, column 7: found an unexpected character where a colon was expected after a field name"},
            {"{\"id\": 1,}", "not valid JSON at line 1, column 10: found '}' where a field name in double quotes was expected"},
            {"{\"id\": 1 \"name\": 2}", "not valid JSON at line 1, column 10: found '\"' where a comma or the end of the object was expected"},
            {"[1 2]", "not valid JSON at line 1, column 4: found an unexpected character where a comma or the end of the array was expected"},
            {"[1,,2]", "not valid JSON at line 1, column 4: found ',' where a JSON value was expected"},
            {"[1}", "not valid JSON at line 1, column 3: found a closing '}' where ']' was expected"},
            {"\"a\u0001b\"", "not valid JSON at line 1, column 3: found a control character (code 1) in a string; write it as an escape, such as \\n or \\u0000"},
            {"\"a\\qb\"", "not valid JSON at line 1, column 4: found a backslash escape JSON does not have in a string; a backslash starts one of \\\\ \\\" \\/ \\b \\f \\n \\r \\t \\uXXXX"},
            {"[01]", "not valid JSON at line 1, column 3: found a number JSON does not allow"},
            {"[1ex]", "not valid JSON at line 1, column 3: found an unexpected character in a number"}
        };
        java.util.List<String> expected = new java.util.ArrayList<>();
        java.util.List<String> actual = new java.util.ArrayList<>();
        for (String[] aCase : cases) {
            String line = SchemaProblems.notJson(parseFailure(aCase[0]), SchemaProblems.SHOW_VALUES).line();
            expected.add(aCase[1]);
            actual.add(line);
            assertThat(aCase[0], line, not(containsString("was expecting")));
            assertThat(aCase[0], line, not(containsString("Source")));
            assertThat(aCase[0], line, not(containsString("code 1)) ")));
        }
        assertThat(String.join("\n", actual), is(String.join("\n", expected)));
    }

    @Test
    public void shouldNotQuoteALetterThatStoppedTheParser() {
        SchemaProblem problem = SchemaProblems.notJson(parseFailure("{\"token\" s3cr3t}"), SchemaProblems.SHOW_VALUES);

        assertThat(problem.line(), is("not valid JSON at line 1, column 10: found an unexpected character where a colon was expected after a field name"));
        assertThat(problem.line(), not(containsString("'s'")));
    }

    @Test
    public void shouldGiveOnlyWhereTextIsNotJsonWhenItsValueIsHidden() {
        SchemaProblem problem = SchemaProblems.notJson(parseFailure("s3cr3tToken"), SchemaProblems.HIDE_VALUES);

        assertThat(problem.line(), is("not valid JSON at line 1, column 1"));
    }

    @Test
    public void shouldExplainADanglingRefInWords() {
        SchemaProblem problem = undecided("{\"$ref\":\"#/definitions/missing\"}");

        assertThat(problem.getKind(), is(SchemaProblem.Kind.UNDECIDED));
        assertThat(problem.line(), is("the schema cannot be checked, because its $ref \"#/definitions/missing\" does not resolve to anything in the schema, " +
            "so it never matches, even when negated; correct the $ref or add what it refers to"));
    }

    @Test
    public void shouldNameTheSettingForABlockedRemoteRef() {
        SchemaProblem problem = undecided("{\"$ref\":\"http://example.com/schema.json\"}");

        assertThat(problem.line(), is("the schema cannot be checked, because its $ref \"http://example.com/schema.json\" is remote, and remote $refs are not loaded, " +
            "so it never matches, even when negated; include the referenced schema in the schema, or set mockserver.jsonSchemaAllowRemoteRefs=true"));
    }

    @Test
    public void shouldExplainAnInvalidPattern() {
        SchemaProblem problem = undecided("{\"pattern\":\"([a-z\"}");

        assertThat(problem.line(), is("the schema cannot be checked, because its pattern \"([a-z\" is not a valid regular expression (unclosed character class at position 4), " +
            "so it never matches, even when negated; correct the pattern"));
    }

    @Test
    public void shouldNotNameAJavaClassForAnyOtherFailure() {
        assertThat(SchemaProblems.undecided(new IllegalStateException(new IllegalArgumentException("the schema is broken"))).line(),
            is("the schema cannot be checked, because the check stopped: the schema is broken, so it never matches, even when negated; correct the schema"));
        assertThat(SchemaProblems.undecided(new NullPointerException()).line(),
            is("the schema cannot be checked, because the check stopped with an error, so it never matches, even when negated; correct the schema"));
        assertThat(SchemaProblems.undecided(new StackOverflowError()).line(),
            is("the schema cannot be checked, because it is nested too deeply, or refers to itself without end, so it never matches, even when negated; simplify the schema"));
    }

    @Test
    public void shouldShowShortValuesQuotedAndLongOrRedactedValuesWithoutTheirContent() {
        UnaryOperator<String> show = SchemaProblems.SHOW_VALUES;

        assertThat(SchemaProblems.showString("abc", show), is("\"abc\""));
        assertThat(SchemaProblems.showString("a\"b\nc", show), is("\"a\\\"b\\nc\""));
        assertThat(SchemaProblems.showString("x".repeat(80), show), is("\"" + "x".repeat(80) + "\""));
        assertThat(SchemaProblems.showString("x".repeat(81), show), is("a string of 81 characters"));
        assertThat(SchemaProblems.showString("Bearer s3cr3t", SchemaProblems.HIDE_VALUES), is("a redacted value"));
        assertThat(SchemaProblems.showString("x".repeat(81), SchemaProblems.HIDE_VALUES), is("a redacted value"));
        assertThat(SchemaProblems.showScalar("1".repeat(81), SchemaProblems.HIDE_VALUES), is("a redacted value"));
        assertThat(SchemaProblems.showScalar("12", show), is("12"));
        assertThat(SchemaProblems.showScalar("12", SchemaProblems.HIDE_VALUES), is("a redacted value"));
    }

    @Test
    public void shouldEscapeBidirectionalAndC1ControlCharactersWhenQuoting() {
        String value = "a" + (char) 0x202E + "b" + (char) 0x2066 + "c" + (char) 0x200F + "d" + (char) 0x85 + "e" + (char) 0x9B + "f" + (char) 0x7F + "g\u00e9";

        assertThat(SchemaProblems.quote(value), is("\"a\\u202eb\\u2066c\\u200fd\\u0085e\\u009bf\\u007fg\u00e9\""));
        assertThat(SchemaProblems.showString(value, SchemaProblems.SHOW_VALUES), is(SchemaProblems.quote(value)));
    }

    @Test
    public void shouldHideTheValuesOfCredentialKeysOnly() {
        assertThat(SchemaProblems.redactorFor("Authorization").apply("Basic abc"), is((String) null));
        assertThat(SchemaProblems.redactorFor("x-api-key").apply("k"), is((String) null));
        assertThat(SchemaProblems.redactorFor("access_token").apply("t"), is((String) null));
        assertThat(SchemaProblems.redactorFor("X-Count").apply("zero"), is("zero"));
        assertThat(SchemaProblems.redactorFor(null).apply("zero"), is("zero"));
    }

    @Test
    public void shouldAbbreviateARepeatedSchema() {
        String schema = "{\"type\":\"object\",\"description\":\"" + "d".repeat(300) + "\"}";

        assertThat(SchemaProblems.abbreviateSchema("{\"type\":\"string\"}"), is("{\"type\":\"string\"}"));
        assertThat(SchemaProblems.abbreviateSchema(schema), is(schema.substring(0, 200) + "... (" + schema.length() + " characters)"));
    }

    private static SchemaProblem undecided(String schema) {
        try {
            new JsonSchemaValidator(new MockServerLogger(), schema).validate("{}", false);
            fail("expected the validation to be undecided");
            return null;
        } catch (RuntimeException undecided) {
            return SchemaProblems.undecided(undecided);
        }
    }

    private static JsonProcessingException parseFailure(String json) {
        try {
            OBJECT_MAPPER.readTree(json);
            fail("expected " + json + " not to parse");
            return null;
        } catch (JsonProcessingException notJson) {
            return notJson;
        }
    }
}
