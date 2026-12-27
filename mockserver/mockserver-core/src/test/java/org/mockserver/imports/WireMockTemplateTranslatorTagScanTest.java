package org.mockserver.imports;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

/**
 * The tag scanner and segment normaliser must find exactly what the regular expressions they replace found, while
 * reading each character of a text a bounded number of times.
 */
public class WireMockTemplateTranslatorTagScanTest {

    // the definitions the scanner and normaliser replaced, kept as the reference for what they must find
    private static final Pattern REFERENCE_TAG = Pattern.compile("\\{\\{(\\{?)(.*?)(\\}?)\\}\\}", Pattern.DOTALL);
    private static final Pattern REFERENCE_BRACKETED_SEGMENT = Pattern.compile("\\.?\\[([^\\]]*)]");
    private static final Pattern REFERENCE_SIMPLE_JSON_PATH = Pattern.compile("\\$((?:\\.[A-Za-z_][A-Za-z0-9_-]*|\\[\\d+])+)");

    private static final List<WireMockTemplateTranslator.PathContext> PATH_CONTEXTS = List.of(
        new WireMockTemplateTranslator.PathContext(null, false),
        new WireMockTemplateTranslator.PathContext(null, true),
        new WireMockTemplateTranslator.PathContext("/users/42", false),
        new WireMockTemplateTranslator.PathContext("/a/{b}/c\"d", false)
    );

    private static final List<String> FIXTURES = List.of(
        "x".repeat(2_980) + " {{request.path}}",
        "café ☃ \"quoted\" \\ {{request.path}} {{request.query.q}}\n".repeat(40),
        "{{request.path.0}}".repeat(50),
        "hello {{request.query.name}}",
        "{\"path\":\"{{request.path}}\",\"id\":\"{{request.pathSegments.[2]}}\",\"q\":\"{{request.query.search}}\",\"second\":\"{{request.query.search.[1]}}\",\"trace\":\"{{request.headers.X-Trace}}\",\"c\":\"{{request.cookies.session}}\"}",
        "{{request.method}}",
        "user {{request.path.id}}",
        "{{now}} {{jsonPath request.body '$.id'}} {{{request.body}}}",
        "literal {{request.path}}",
        "{{request.pathSegments.[2]}}",
        "{{request.pathSegments.[99999999999]}} {{request.}}",
        "{{originalRequest.headers.X-Order-Id}}",
        "{\"id\":\"{{jsonPath originalRequest.body '$.order.id'}}\",\"method\":\"{{originalRequest.method}}\"}",
        "{{jsonPath originalRequest.body '$.items[0].name'}} {{jsonPath originalRequest.body '$..x'}}",
        "{{originalRequest.query.q}} {{originalRequest.headers.[X-Id]}}",
        "{\"api_key\":\"SECRETAPIKEY\",\"path\":\"{{request.path}}\"}",
        "{{request.path.orderId}}",
        "quote \" backslash \\ newline \n tab \t control \u0001 snowman ☃",
        "{{request.method}} {{request.path}} {{request.body}}",
        "{{request.query.a}} {{request.query.a.[1]}} {{request.headers.X-Id}} {{request.cookies.c}}",
        "{{ request.query.a }}",
        "{{request.path.0}}/{{request.path.1}}",
        "{{request.pathSegments.[1]}} and {{request.pathSegments.1}}",
        "{{request.path.99999}}",
        "{{{request.path}}} {{{request.path.0}}}",
        "{{now}} {{#if x}}y{{/if}} {{jsonPath request.body '$.a'}} {{request.}}",
        "{{request.path",
        "{{ {{request.path.0}} }} {{"
    );

    private static final List<String> EDGE_CASES = List.of(
        "", "{", "{{", "{{{", "{{{{", "}", "}}", "}}}", "{}", "{{}}", "{{{}}}", "{{{}}", "{{}}}", "{{{{}}}}", "}}{{", "{{}}{{}}",
        "{{a}}", "{{{a}}", "{{a}}}", "{{{a}}}", "{{{{a}}}}", "{{{{{a}}}}}", "{{a}}}}", "{{a} }}", "{ {a}}", "{{a}}b}}",
        "{{a {{b}} c}}", "{{a {{b}} c}} }}", "{{#each request.query.a}}{{this}}{{/each}}", "{{#if (eq request.path '/x')}}y{{else}}z{{/if}}",
        "{{!comment}}", "{{! a comment with }} inside }}", "{{!-- block comment --}}", "{{!-- {{request.path}} --}}",
        "\\{{request.path}}", "\\\\{{request.path}}", "{{request.path}}\\", "\\{{{request.path}}}",
        "{{&request.path}}", "{{> partial}}", "{{request.headers.[Content-Type]}}", "{{request.query.[a.b]}}",
        "{{request.query.[a].[1]}}", "{{request.[path}}", "{{a.[b}} c]}}", "{{request.query.[]}}", "{{request..[a]}}",
        "{{request.query.[[a]]}}", "{{request.query.a.]}}", "{{request.[query].[a]}}", "{{ request.path\n}}", "{{\n\trequest.path\r\n}}",
        "{{request.path}}{{request.path}}", "{{{request.path}}}{{request.path}}", "{{request.path.0}}}}}", "{{{{request.path}}",
        "{{☃}}", "{{request.query.☃}}", "{{\"}}", "{{\\}}", "{{request.path.\u0001}}",
        "{{originalRequest.method}}", "{{ originalRequest.headers.X }}", "{{originalRequest.headers.[X-Y]}}",
        "{{jsonPath originalRequest.body '$.a.b'}}", "{{jsonPath originalRequest.body '$[0]'}}", "{{jsonPath originalRequest.body '$.a~b'}}",
        "{{jsonPath originalRequest.body 'x'}}", "{{{jsonPath originalRequest.body '$.a'}}}", "{{originalRequest.query.q.x}}",
        "{{".repeat(20), "}}".repeat(20), "{{{a".repeat(20), "[".repeat(20), ".[".repeat(20), "{{" + "[".repeat(20) + "}}",
        "{{" + ".[a".repeat(10) + "}}", "{{" + "]".repeat(10) + "}}", "{{request.query" + ".[a]".repeat(10) + "}}"
    );

    @Test
    public void findsTheTagsTheReferenceExpressionFinds() {
        for (String text : corpus()) {
            assertThat(describe(text), tags(text), is(referenceTags(text)));
        }
    }

    @Test
    public void normalisesSegmentsAsTheReferenceExpressionDoes() {
        for (String text : corpus()) {
            assertThat(describe(text), WireMockTemplateTranslator.normalise(text), is(referenceNormalise(text)));
            Matcher tag = REFERENCE_TAG.matcher(text);
            while (tag.find()) {
                String expression = tag.group(2).trim();
                assertThat(describe(expression), WireMockTemplateTranslator.normalise(expression), is(referenceNormalise(expression)));
            }
        }
    }

    @Test
    public void translatesEachReferenceTagAsWhenItIsAlone() {
        for (String text : corpus()) {
            for (WireMockTemplateTranslator.PathContext pathContext : PATH_CONTEXTS) {
                String description = describe(text) + " with exact path " + pathContext.exactPath + " (path template " + pathContext.pathTemplate + ")";
                StringBuilder mustache = new StringBuilder();
                StringBuilder runtimeExpressions = new StringBuilder();
                List<String> mustacheUntranslatable = new ArrayList<>();
                List<String> runtimeUntranslatable = new ArrayList<>();
                long jsonLength = 0;
                int end = 0;
                Matcher tag = REFERENCE_TAG.matcher(text);
                while (tag.find()) {
                    String literal = text.substring(end, tag.start());
                    WireMockTemplateTranslator.Result alone = WireMockTemplateTranslator.toMustache(tag.group(), pathContext);
                    WireMockTemplateTranslator.Result runtimeAlone = WireMockTemplateTranslator.toRuntimeExpressions(tag.group());
                    mustache.append(literal).append(alone.text);
                    runtimeExpressions.append(literal).append(runtimeAlone.text);
                    mustacheUntranslatable.addAll(alone.untranslatable);
                    runtimeUntranslatable.addAll(runtimeAlone.untranslatable);
                    jsonLength += WireMockTemplateTranslator.jsonStringLength(literal, 0, literal.length())
                        + WireMockTemplateTranslator.mustacheJsonLength(tag.group(), pathContext, Long.MAX_VALUE);
                    end = tag.end();
                }
                String tail = text.substring(end);
                mustache.append(tail);
                runtimeExpressions.append(tail);
                jsonLength += WireMockTemplateTranslator.jsonStringLength(tail, 0, tail.length());
                boolean hasTags = REFERENCE_TAG.matcher(text).find();

                WireMockTemplateTranslator.Result toMustache = WireMockTemplateTranslator.toMustache(text, pathContext);
                assertThat(description, toMustache.text, is(mustache.toString()));
                assertThat(description, toMustache.untranslatable, is(mustacheUntranslatable));
                assertThat(description, toMustache.hasTags, is(hasTags));
                WireMockTemplateTranslator.Result toRuntimeExpressions = WireMockTemplateTranslator.toRuntimeExpressions(text);
                assertThat(description, toRuntimeExpressions.text, is(runtimeExpressions.toString()));
                assertThat(description, toRuntimeExpressions.untranslatable, is(runtimeUntranslatable));
                assertThat(description, toRuntimeExpressions.hasTags, is(hasTags));
                assertThat(description, WireMockTemplateTranslator.hasTags(text), is(hasTags));
                assertThat(description, WireMockTemplateTranslator.mustacheJsonLength(text, pathContext, Long.MAX_VALUE), is(jsonLength));
                assertThat(description, WireMockTemplateTranslator.lengthProfile(text).jsonLength(pathContext), is(jsonLength));
            }
        }
    }

    @Test
    public void readsEachCharacterOfUnclosedTagsABoundedNumberOfTimes() {
        for (String unit : List.of("{{", "{{{", "{{{a", "{{a}", "{{ request.path ", "{{\n", "x{{")) {
            String text = unit.repeat(1_048_576 / unit.length());
            CountingText counting = new CountingText(text, 4L * text.length());
            int tags = 0;
            for (WireMockTemplateTranslator.Tag tag = WireMockTemplateTranslator.nextTag(counting, 0); tag != null; tag = WireMockTemplateTranslator.nextTag(counting, tag.end)) {
                tags++;
            }
            assertThat(describe(text), tags, is(0));
            assertThat(describe(text), counting.reads, lessThanOrEqualTo(4L * text.length()));
        }
    }

    @Test
    public void readsEachCharacterOfClosedTagsABoundedNumberOfTimes() {
        for (String unit : List.of("{{a}}", "{{{a}}}", "{{}}}", "{{{{}}}}", "{{a}} {{")) {
            String text = unit.repeat(1_048_576 / unit.length());
            CountingText counting = new CountingText(text, 4L * text.length());
            for (WireMockTemplateTranslator.Tag tag = WireMockTemplateTranslator.nextTag(counting, 0); tag != null; tag = WireMockTemplateTranslator.nextTag(counting, tag.end)) {
                assertThat(tag.end > tag.start, is(true));
            }
            assertThat(describe(text), counting.reads, lessThanOrEqualTo(4L * text.length()));
        }
    }

    @Test
    public void readsEachCharacterOfUnclosedSegmentsABoundedNumberOfTimes() {
        for (String unit : List.of("[", ".[", "[a", "a.[b]", "[[]", ".")) {
            String text = unit.repeat(1_048_576 / unit.length());
            CountingText counting = new CountingText(text, 4L * text.length());
            WireMockTemplateTranslator.normalise(counting);
            assertThat(describe(text), counting.reads, lessThanOrEqualTo(4L * text.length()));
        }
    }

    @Test(timeout = 60_000)
    public void translatesAMegabyteOfUnclosedTagsOrUnclosedSegments() {
        for (String text : List.of("{{".repeat(524_288), "{{{a".repeat(262_144), "{{" + "[".repeat(1_048_576) + "}}", "{{" + ".[".repeat(524_288) + "}}")) {
            WireMockTemplateTranslator.PathContext pathContext = PATH_CONTEXTS.get(2);
            WireMockTemplateTranslator.hasTags(text);
            WireMockTemplateTranslator.toMustache(text, pathContext);
            WireMockTemplateTranslator.toRuntimeExpressions(text);
            WireMockTemplateTranslator.lengthProfile(text).jsonLength(pathContext);
            WireMockTemplateTranslator.mustacheJsonLength(text, pathContext, Long.MAX_VALUE);
        }
    }

    @Test
    public void acceptsTheJsonPathsTheReferenceExpressionAccepts() {
        List<String> paths = new ArrayList<>(List.of(
            "", "$", "$.", "$..", "$[", "$[]", "$[0", "$0", "$.a", "$._", "$.A", "$.0", "$.-", "$.a-b_9", "$.a.b", "$.a[0]", "$[0].a",
            "$[12][3]", "$.a[", "$.a[x]", "$.a]", "$.a.", "$a", "$.a b", "$.é", "$.aé", "$[\u0663]", "$.a\n", "$$.a", " $.a", "$.a~b", "$..a"
        ));
        String[] tokens = {"$", ".", "[", "]", "a", "Z", "_", "-", "0", "9", "~", " ", "é", "\u0663", "\n"};
        Random random = new Random(20_261_229L);
        for (int i = 0; i < 50_000; i++) {
            StringBuilder path = new StringBuilder(random.nextBoolean() ? "$" : "");
            int length = random.nextInt(10);
            for (int j = 0; j < length; j++) {
                path.append(tokens[random.nextInt(tokens.length)]);
            }
            paths.add(path.toString());
        }
        for (String path : paths) {
            assertThat(describe(path), WireMockTemplateTranslator.isSimpleJsonPath(path), is(REFERENCE_SIMPLE_JSON_PATH.matcher(path).matches()));
        }
    }

    @Test
    public void translatesAJsonPathOfTenThousandSegments() {
        String path = "$" + ".ab[12]".repeat(5_000);
        WireMockTemplateTranslator.Result result = WireMockTemplateTranslator.toRuntimeExpressions("{{jsonPath originalRequest.body '" + path + "'}}");
        assertThat(result.untranslatable.isEmpty(), is(true));
        assertThat(result.text, is("{$request.body#" + "/ab/12".repeat(5_000) + "}"));
    }

    private static List<String> corpus() {
        List<String> corpus = new ArrayList<>(FIXTURES);
        corpus.addAll(EDGE_CASES);
        String[] tokens = {
            "{", "}", "{{", "}}", "{{{", "}}}", "[", "]", ".", ".[", "a", "0", " ", "\n", "\\", "\"", "!", "--", "#if ", "/if", "'", "$",
            "request.", "path", "pathSegments.", "query.", "headers.", "method", "originalRequest.", "jsonPath ", "originalRequest.body ", "'$.a'"
        };
        Random random = new Random(20_261_227L);
        for (int i = 0; i < 20_000; i++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(25);
            for (int j = 0; j < length; j++) {
                text.append(tokens[random.nextInt(tokens.length)]);
            }
            corpus.add(text.toString());
        }
        return corpus;
    }

    private static List<List<Object>> tags(String text) {
        List<List<Object>> tags = new ArrayList<>();
        for (WireMockTemplateTranslator.Tag tag = WireMockTemplateTranslator.nextTag(text, 0); tag != null; tag = WireMockTemplateTranslator.nextTag(text, tag.end)) {
            tags.add(List.of(tag.start, tag.end, tag.expressionStart, tag.expressionEnd, tag.tripleStash));
        }
        return tags;
    }

    private static List<List<Object>> referenceTags(String text) {
        List<List<Object>> tags = new ArrayList<>();
        Matcher matcher = REFERENCE_TAG.matcher(text);
        while (matcher.find()) {
            tags.add(List.of(matcher.start(), matcher.end(), matcher.start(2), matcher.end(2), !matcher.group(1).isEmpty() && !matcher.group(3).isEmpty()));
        }
        return tags;
    }

    private static String referenceNormalise(String expression) {
        return REFERENCE_BRACKETED_SEGMENT.matcher(expression).replaceAll(".$1");
    }

    private static String describe(String text) {
        return text.length() <= 200 ? "'" + text + "'" : "'" + text.substring(0, 40) + "...' (" + text.length() + " characters)";
    }
}
