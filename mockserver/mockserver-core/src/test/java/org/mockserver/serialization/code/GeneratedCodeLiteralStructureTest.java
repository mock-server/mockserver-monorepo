package org.mockserver.serialization.code;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.serialization.ExpectationSerializer;

import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Generated code quotes every value as a literal, checked without any toolchain: for each JSON-embedding
 * generator, the embedded literal is read back by that language's literal rules (terminator, raw-string hashes,
 * quote doubling, escapes) and must give the same expectation JSON, over the corpus of
 * {@link GeneratedCodeLiteralSafetyTest}, which runs the same output through each language where it is installed.
 */
@RunWith(Parameterized.class)
public class GeneratedCodeLiteralStructureTest {

    private static final ObjectMapper STRICT_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern PHP_CLOSING = Pattern.compile("[ \\t]*JSON(?![A-Za-z0-9_\\u0080-\\uffff]).*");

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> generators() {
        return Arrays.asList(new Object[][]{
            {"JAVASCRIPT"}, {"PYTHON"}, {"GO"}, {"CSHARP"}, {"RUBY"}, {"RUST"}, {"PHP"}
        });
    }

    private final String generator;
    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger(), true);

    public GeneratedCodeLiteralStructureTest(String generator) {
        this.generator = generator;
    }

    @Test
    public void shouldEmbedEveryValueInALiteralThatReadsBackAsTheSameJson() throws Exception {
        for (GeneratedCodeLiteralSafetyTest.Case testCase : GeneratedCodeLiteralSafetyTest.cases(GeneratedCodeLiteralSafetyTest.FIELDS)) {
            Expectation expectation = testCase.expectation();
            JsonNode expected = STRICT_JSON.readTree(expectationSerializer.serialize(expectation));
            String json;
            switch (generator) {
                case "JAVASCRIPT":
                    json = javaScript(new ExpectationToJavaScriptSerializer(expectationSerializer).serialize(List.of(expectation)), expected, testCase);
                    break;
                case "PYTHON":
                    json = python(new ExpectationToPythonSerializer(expectationSerializer).serialize(List.of(expectation)), testCase);
                    break;
                case "GO":
                    json = go(new ExpectationToGoSerializer(expectationSerializer).serialize(List.of(expectation)), testCase);
                    break;
                case "CSHARP":
                    json = cSharp(new ExpectationToCSharpSerializer(expectationSerializer).serialize(List.of(expectation)), testCase);
                    break;
                case "RUBY":
                    json = heredoc(new ExpectationToRubySerializer(expectationSerializer).serialize(List.of(expectation)),
                        "JSON.parse(<<'JSON')))\n", line -> line.equals("JSON"), "JSON", testCase);
                    break;
                case "RUST":
                    json = rust(new ExpectationToRustSerializer(expectationSerializer).serialize(List.of(expectation)), testCase);
                    break;
                case "PHP":
                    json = heredoc(new ExpectationToPhpSerializer(expectationSerializer).serialize(List.of(expectation)),
                        "$decode(<<<'JSON'\n", line -> PHP_CLOSING.matcher(line).matches(), "JSON)));", testCase);
                    break;
                default:
                    throw new IllegalArgumentException(generator);
            }
            assertThat(testCase.toString(), STRICT_JSON.readTree(json), is(expected));
        }
    }

    /**
     * An object literal, or, for JSON with a "__proto__" key, which an object literal would take as the prototype,
     * a JSON.parse of a string literal.
     */
    private static String javaScript(String code, JsonNode expected, Object testCase) throws Exception {
        String open = "mockAnyResponse(";
        String embedded = code.substring(code.indexOf(open) + open.length(), code.lastIndexOf(");\n"));
        boolean parsed = embedded.startsWith("JSON.parse(\"");
        if (hasFieldNamed(expected, "__proto__")) {
            assertThat(testCase + " routes a __proto__ key through JSON.parse", parsed, is(true));
        }
        if (parsed) {
            assertThat(testCase.toString(), embedded.endsWith("\")"), is(true));
            return STRICT_JSON.readTree(embedded.substring("JSON.parse(".length(), embedded.length() - 1)).textValue();
        }
        return embedded;
    }

    private static boolean hasFieldNamed(JsonNode node, String name) {
        for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().equals(name) || hasFieldNamed(field.getValue(), name)) {
                return true;
            }
        }
        for (JsonNode element : node) {
            if (hasFieldNamed(element, name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A raw triple-quoted string: verbatim up to the first three double quotes, which must not follow a backslash.
     */
    private static String python(String code, Object testCase) {
        String open = "json.loads(r" + "\"\"\"";
        assertThat(testCase + " opens a raw literal", code.contains(open), is(true));
        int start = code.indexOf(open) + open.length();
        int end = code.indexOf("\"\"\"", start);
        String literal = code.substring(start, end);
        assertThat(testCase + " no backslash before the closing quotes", literal.endsWith("\\"), is(false));
        assertThat(testCase + " closes after the JSON", code.startsWith("\"\"\")))\n", end), is(true));
        return literal;
    }

    /**
     * A raw string between backticks, which cannot hold a backtick or a byte order mark, or an interpreted string.
     */
    private static String go(String code, Object testCase) {
        String open = "json.Unmarshal([]byte(";
        int start = code.indexOf(open) + open.length();
        char quote = code.charAt(start);
        StringBuilder literal = new StringBuilder();
        int i = start + 1;
        if (quote == '`') {
            int end = code.indexOf('`', i);
            literal.append(code, i, end);
            i = end;
        } else {
            assertThat(testCase + " quote", quote, is('"'));
            for (; code.charAt(i) != '"'; i++) {
                char c = code.charAt(i);
                if (c == '\\') {
                    char escape = code.charAt(++i);
                    switch (escape) {
                        case 'n':
                            literal.append('\n');
                            break;
                        case 'r':
                            literal.append('\r');
                            break;
                        case 't':
                            literal.append('\t');
                            break;
                        case 'u':
                            literal.append((char) Integer.parseInt(code.substring(i + 1, i + 5), 16));
                            i += 4;
                            break;
                        default:
                            literal.append(escape);
                    }
                } else {
                    literal.append(c);
                }
            }
        }
        assertThat(testCase + " no byte order mark in the source", code.substring(start, i).indexOf(0xFEFF) < 0, is(true));
        assertThat(testCase + " no carriage return in a raw string", quote == '`' && literal.indexOf("\r") >= 0, is(false));
        assertThat(testCase + " closes after the JSON", code.startsWith("), &e)", i + 1), is(true));
        return literal.toString();
    }

    /**
     * A verbatim string: verbatim up to the first double quote that is not doubled, with each doubled quote read as one.
     */
    private static String cSharp(String code, Object testCase) {
        String open = "Deserialize<Expectation>(@\"";
        int i = code.indexOf(open) + open.length();
        StringBuilder literal = new StringBuilder();
        while (true) {
            char c = code.charAt(i++);
            if (c == '"') {
                if (code.charAt(i) == '"') {
                    literal.append('"');
                    i++;
                } else {
                    break;
                }
            } else {
                literal.append(c);
            }
        }
        assertThat(testCase + " closes after the JSON", code.startsWith(", jsonOptions));", i), is(true));
        return literal.toString();
    }

    /**
     * A raw string ended by a quote and as many hashes as it opened with, or an escaped string, which must hold no
     * text direction control as it is.
     */
    private static String rust(String code, Object testCase) {
        String open = "from_str::<Expectation>(";
        int start = code.indexOf(open) + open.length();
        String literal;
        int end;
        if (code.charAt(start) == 'r') {
            Matcher hashes = Pattern.compile("r(#*)\"").matcher(code).region(start, code.length());
            assertThat(testCase.toString(), hashes.lookingAt(), is(true));
            String terminator = "\"" + hashes.group(1);
            end = code.indexOf(terminator, hashes.end());
            literal = code.substring(hashes.end(), end);
            end += terminator.length();
        } else {
            StringBuilder escaped = new StringBuilder();
            int i = start + 1;
            for (; code.charAt(i) != '"'; i++) {
                char c = code.charAt(i);
                if (c == '\\') {
                    char escape = code.charAt(++i);
                    if (escape == 'u') {
                        int close = code.indexOf('}', i);
                        escaped.appendCodePoint(Integer.parseInt(code.substring(i + 2, close), 16));
                        i = close;
                    } else {
                        escaped.append(escape == 'n' ? '\n' : escape == 'r' ? '\r' : escape == 't' ? '\t' : escape);
                    }
                } else {
                    escaped.append(c);
                }
            }
            literal = escaped.toString();
            end = i + 1;
        }
        assertThat(testCase + " no text direction control in the source", code.substring(start, end).matches("(?s).*[\\u202a-\\u202e\\u2066-\\u2069].*"), is(false));
        assertThat(testCase + " closes after the JSON", code.startsWith(")?])?;", end), is(true));
        return literal;
    }

    /**
     * A heredoc or nowdoc: verbatim from the line after its opener to the first line that ends it, which must be
     * the terminator written by the generator.
     */
    private static String heredoc(String code, String opener, java.util.function.Predicate<String> endsIt, String terminator, Object testCase) {
        assertThat(testCase + " opens with " + opener.trim(), code.contains(opener), is(true));
        String[] lines = code.substring(code.indexOf(opener) + opener.length()).split("\n", -1);
        List<String> body = new java.util.ArrayList<>();
        for (String line : lines) {
            if (endsIt.test(line)) {
                assertThat(testCase + " ends at the terminator", line, is(terminator));
                return String.join("\n", body);
            }
            body.add(line);
        }
        throw new AssertionError(testCase + " is never terminated");
    }
}
