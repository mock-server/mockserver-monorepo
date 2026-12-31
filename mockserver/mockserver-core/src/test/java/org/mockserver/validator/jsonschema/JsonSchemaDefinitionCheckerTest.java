package org.mockserver.validator.jsonschema;

import org.junit.Test;
import org.mockserver.logging.MockServerLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * What {@link JsonSchemaDefinitionChecker} reports for a schema a user writes as a request matcher: problems only for a
 * schema that cannot work (it does not compile, never matches, or is undecided for every request), and warnings for
 * everything else that is wrong, which matches as it did before. {@link JsonSchemaDefinitionCheckerDifferentialTest}
 * checks each problem against the matcher, and {@code ExpectationSchemaCheckDifferentialTest} where in an expectation
 * a problem refuses it.
 */
public class JsonSchemaDefinitionCheckerTest {

    private static final String TYPES = ", use one of array, boolean, integer, null, number, object, string";

    private static JsonSchemaDefinitionChecker.Result check(String schema) {
        return JsonSchemaDefinitionChecker.check(schema, false);
    }

    @Test
    public void shouldRejectAnUnknownTypeEveryRequestMustPass() {
        assertThat(check("{\"type\": \"objectt\"}").getProblems(), contains("$.type: \"objectt\" is not a JSON Schema type" + TYPES));
        assertThat(check("{\"allOf\": [{\"type\": \"object\"}, {\"type\": \"strng\"}]}").getProblems(), contains("$.allOf[1].type: \"strng\" is not a JSON Schema type" + TYPES));
        assertThat(check("{\"definitions\": {\"a\": {\"type\": \"integr\"}}, \"$ref\": \"#/definitions/a\"}").getProblems(), contains("$.definitions.a.type: \"integr\" is not a JSON Schema type" + TYPES));
        assertThat(check("{\"type\": [\"strng\", \"intger\"]}").getProblems(), contains("$.type: [\"strng\",\"intger\"] holds no JSON Schema type" + TYPES));
    }

    @Test
    public void shouldNameAtMostTheInnermostThirtyTwoPartsOfALocation() {
        String schema = "{\"allOf\": [".repeat(40) + "{\"type\": \"integr\"}" + "]}".repeat(40);

        assertThat(check(schema).getProblems(), contains("$...[0]" + ".allOf[0]".repeat(15) + ".type: \"integr\" is not a JSON Schema type" + TYPES));
        assertThat(check("{\"allOf\": [".repeat(15) + "{\"type\": \"integr\"}" + "]}".repeat(15)).getProblems(), contains("$" + ".allOf[0]".repeat(15) + ".type: \"integr\" is not a JSON Schema type" + TYPES));
    }

    @Test
    public void shouldOnlyWarnAboutAnUnknownTypeBesideADraft07RefWhichReplacesIt() {
        JsonSchemaDefinitionChecker.Result result = check("{\"definitions\": {\"s\": {\"type\": \"string\"}}, \"$ref\": \"#/definitions/s\", \"type\": \"integr\"}");

        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), hasItem(startsWith("$.type: \"integr\" is not a JSON Schema type")));
        // from 2019-09 a $ref no longer replaces its siblings, so the type must pass too
        assertThat(check("{\"$schema\": \"https://json-schema.org/draft/2019-09/schema\", \"$defs\": {\"s\": {\"type\": \"string\"}}, \"$ref\": \"#/$defs/s\", \"type\": \"integr\"}").getProblems(),
            contains(startsWith("$.type: \"integr\" is not a JSON Schema type")));
    }

    @Test
    public void shouldKeepTheProblemsThatHoldWhereverTheSchemaIsApart() {
        assertThat(check("{\"type\": \"string\", \"pattern\": \"([a\"}").getCompileProblems(), contains(startsWith("$.pattern: ")));
        assertThat(check("{\"type\": \"integr\"}").getCompileProblems(), empty());
        assertThat(check("{\"$ref\": \"#/definitions/missing\"}").getCompileProblems(), empty());
        assertThat(check("{\"$ref\": \"#\"}").getCompileProblems(), empty());
        assertThat(check("{\"$ref\": \"#\"}").getProblems(), not(empty()));
    }

    @Test
    public void shouldNotEchoTheUserInfoOrQueryOfAnIri() {
        String secret = "s3cretPassw0rd";
        List<String> findings = new ArrayList<>();
        for (String schema : new String[]{
            "{\"$ref\": \"https://user:" + secret + "@example.com/schema.json?token=" + secret + "#/a\"}",
            "{\"properties\": {\"a\": {\"$ref\": \"https://user:" + secret + "@example.com/schema.json\"}}}",
            "{\"$ref\": \"other.json?token=" + secret + "\"}",
            "{\"$schema\": \"http://user:" + secret + "@example.com/meta?key=" + secret + "\", \"type\": \"string\"}"
        }) {
            JsonSchemaDefinitionChecker.Result result = check(schema);
            findings.addAll(result.getProblems());
            findings.addAll(result.getWarnings());
        }

        assertThat(findings, hasItem(containsString("\"https://example.com/schema.json#/a\" is a remote reference")));
        assertThat(findings, hasItem(containsString("\"http://example.com/meta\" is not a JSON Schema draft")));
        assertThat(findings, everyItem(not(containsString(secret))));
        assertThat(JsonSchemaDefinitionChecker.withoutCredentials("Schema from 'http://u:" + secret + "@h/x.json?k=" + secret + "' is not allowed"), is("Schema from 'http://h/x.json' is not allowed"));
    }

    @Test
    public void shouldRedactExactlyAsTheRegularExpressionsDo() {
        // the two regular expressions the scan replaces, which take quadratic time on a long run of letters
        Random random = new Random(7);
        String alphabet = "ab1:/@?#=.+- '\"\tx\u00e9";
        for (int i = 0; i < 20_000; i++) {
            StringBuilder text = new StringBuilder();
            for (int length = random.nextInt(24); length > 0; length--) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String expected = text.toString().replaceAll("([A-Za-z][A-Za-z0-9+.-]*:)//[^/?#@\\s'\"]*@", "$1//")
                .replaceAll("([A-Za-z][A-Za-z0-9+.-]*:[^\\s'\"?#]*)\\?[^\\s'\"#]*", "$1");
            assertThat(text.toString(), JsonSchemaDefinitionChecker.withoutCredentials(text.toString()), is(expected));
        }
    }

    @Test(timeout = 20_000)
    public void shouldRedactALongTextInLinearTime() {
        int length = 1_000_000;
        for (String unit : new String[]{"a", "a:", "a:/", "a://", "a?", "a:?"}) {
            String text = unit.repeat(length / unit.length());
            assertThat(JsonSchemaDefinitionChecker.withoutCredentials(text).length(), lessThanOrEqualTo(text.length()));
        }
        assertThat(check("{\"$ref\": \"#/definitions/" + "a".repeat(length) + "\"}").getProblems(), contains(containsString("does not resolve to anything")));
        assertThat(check("{\"$schema\": \"" + "a".repeat(length) + "\", \"type\": \"string\"}").getWarnings(), not(empty()));
    }

    @Test
    public void shouldQuoteAtMostEightyCharactersWithoutSplittingASurrogatePair() {
        String emoji = "\uD83D\uDE00";
        String quoted = check("{\"$ref\": \"#/definitions/" + "a".repeat(65) + emoji + "b\"}").getProblems().get(0);

        assertThat(quoted, containsString("#/definitions/" + "a".repeat(65) + "...\""));
        assertThat(JsonSchemaDefinitionChecker.abbreviate("ab" + emoji, 3), is("ab..."));
        assertThat(JsonSchemaDefinitionChecker.abbreviate("ab" + emoji, 4), is("ab" + emoji));
    }

    @Test
    public void shouldOnlyWarnAboutAnUnknownTypeSomeRequestsNeverReach() {
        String[] reachedBySome = {
            "{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integr\"}}}",
            "{\"items\": {\"type\": \"integr\"}}",
            "{\"anyOf\": [{\"type\": \"object\"}, {\"type\": \"integr\"}]}",
            "{\"not\": {\"type\": \"integr\"}}",
            "{\"definitions\": {\"a\": {\"type\": \"integr\"}}, \"type\": \"object\"}"
        };
        for (String schema : reachedBySome) {
            JsonSchemaDefinitionChecker.Result result = check(schema);
            assertThat(schema, result.getProblems(), empty());
            assertThat(schema, result.getWarnings(), hasItem(allOf(containsString("\"integr\" is not a JSON Schema type"), endsWith("this part of the schema never matches"))));
        }
        // a list of types that holds a real one still matches that type
        assertThat(check("{\"type\": [\"string\", \"integr\"]}").getProblems(), empty());
        assertThat(check("{\"type\": [\"string\", \"integr\"]}").getWarnings(), not(empty()));
    }

    @Test
    public void shouldRejectAPatternThatIsNotARegularExpressionWhereverItIs() {
        assertThat(check("{\"type\": \"string\", \"pattern\": \"([a-z\"}").getProblems(), contains(
            "$.pattern: \"([a-z\" is not a valid regular expression: Unclosed character class near index 4"
        ));
        assertThat(check("{\"patternProperties\": {\"([a\": {\"type\": \"string\"}}}").getProblems(), contains(
            "$.patternProperties['([a']: \"([a\" is not a valid regular expression: Unclosed character class near index 2"
        ));
        assertThat(check("{\"type\": \"array\", \"items\": {\"type\": \"string\", \"pattern\": \"a{2,1}\"}}").getProblems(), contains(
            startsWith("$.items.pattern: \"a{2,1}\" is not a valid regular expression: Illegal repetition range")
        ));
        // the matcher compiles every pattern when it is built, even one in a definition nothing uses
        assertThat(check("{\"definitions\": {\"a\": {\"pattern\": \"([a-z\"}}}").getProblems(), contains(startsWith("$.definitions.a.pattern: ")));
    }

    @Test
    public void shouldRejectARefThatResolvesNowhereOnAPartEveryRequestReaches() {
        String[] reachedByAll = {
            "{\"definitions\": {\"a\": {\"type\": \"string\"}}, \"$ref\": \"#/definitions/missing\"}",
            "{\"allOf\": [{\"$ref\": \"#/definitions/missing\"}]}",
            "{\"oneOf\": [{\"type\": \"string\"}, {\"$ref\": \"#/definitions/missing\"}]}",
            "{\"anyOf\": [{\"$ref\": \"#/definitions/missing\"}, {\"type\": \"string\"}]}",
            "{\"not\": {\"$ref\": \"#/definitions/missing\"}}",
            "{\"if\": {\"$ref\": \"#/definitions/missing\"}}",
            "{\"type\": \"string\", \"$ref\": \"#/definitions/missing\"}"
        };
        for (String schema : reachedByAll) {
            assertThat(schema, check(schema).getProblems(), contains(
                allOf(containsString(".$ref: \"#/definitions/missing\" does not resolve to anything in the schema"), endsWith("so matching is undecided for every request"))
            ));
        }
    }

    @Test
    public void shouldOnlyWarnAboutARefThatResolvesNowhereOnAPartSomeRequestsReach() {
        String[] reachedBySome = {
            "{\"type\": \"object\", \"properties\": {\"a\": {\"$ref\": \"#/definitions/missing\"}}}",
            "{\"definitions\": {\"a\": {\"$ref\": \"#/definitions/missing\"}}}",
            "{\"anyOf\": [{\"type\": \"object\"}, {\"$ref\": \"#/definitions/missing\"}]}",
            "{\"items\": {\"$ref\": \"#/definitions/missing\"}}",
            "{\"additionalProperties\": {\"$ref\": \"#/definitions/missing\"}}"
        };
        for (String schema : reachedBySome) {
            JsonSchemaDefinitionChecker.Result result = check(schema);
            assertThat(schema, result.getProblems(), empty());
            assertThat(schema, result.getWarnings(), contains(
                allOf(containsString("\"#/definitions/missing\" does not resolve to anything in the schema"), endsWith("so matching is undecided for a request that reaches it"))
            ));
        }
    }

    @Test
    public void shouldRejectARefThatLoopsWithoutMovingIntoTheRequest() {
        String loops = "refers back to a schema that holds it without moving into the request, so matching never finishes";
        assertThat(check("{\"$ref\": \"#\"}").getProblems(), contains("$.$ref: " + loops));
        assertThat(check("{\"definitions\": {\"a\": {\"$ref\": \"#/definitions/b\"}, \"b\": {\"$ref\": \"#/definitions/a\"}}, \"$ref\": \"#/definitions/a\"}").getProblems(), contains(endsWith(loops)));
        assertThat(check("{\"definitions\": {\"a\": {\"allOf\": [{\"$ref\": \"#/definitions/a\"}]}}, \"$ref\": \"#/definitions/a\"}").getProblems(), contains("$.definitions.a.allOf[0].$ref: " + loops));
        // a recursion that moves into the request ends with it
        assertThat(check("{\"definitions\": {\"node\": {\"type\": \"object\", \"properties\": {\"next\": {\"$ref\": \"#/definitions/node\"}}}}, \"$ref\": \"#/definitions/node\"}").getProblems(), empty());
    }

    @Test
    public void shouldRejectARemoteRefEveryRequestReachesWhenRemoteRefsAreNotAllowed() {
        assertThat(check("{\"$ref\": \"http://192.0.2.1/schema.json\"}").getProblems(), contains(
            "$.$ref: \"http://192.0.2.1/schema.json\" is a remote reference, which MockServer does not fetch; put the schema it names in this schema, under definitions, or set mockserver.jsonSchemaAllowRemoteRefs=true to let MockServer fetch it, so matching is undecided for every request"
        ));
        assertThat(check("{\"properties\": {\"a\": {\"$ref\": \"http://192.0.2.1/schema.json\"}}}").getProblems(), empty());
        assertThat(check("{\"properties\": {\"a\": {\"$ref\": \"http://192.0.2.1/schema.json\"}}}").getWarnings(), contains(containsString("is a remote reference, which MockServer does not fetch")));
    }

    @Test
    public void shouldRejectARelativeRefToADocumentThatIsNotInTheSchema() {
        assertThat(check("{\"$ref\": \"other.json#/x\"}").getProblems(), contains(
            "$.$ref: \"other.json#/x\" names a document that is not in this schema, and the schema has no absolute $id to find it from, so matching is undecided for every request"
        ));
    }

    @Test
    public void shouldResolveANestedIdAgainstTheIdOfItsParent() {
        String nested = "{\"$id\": \"http://example.com/root.json\", \"definitions\": {\"a\": {\"$id\": \"sub/a.json\", \"definitions\": {\"x\": {\"type\": \"string\"}}}}, ";
        assertThat(check(nested + "\"$ref\": \"sub/a.json#/definitions/x\"}").getProblems(), empty());
        assertThat(check(nested + "\"$ref\": \"http://example.com/sub/a.json#/definitions/x\"}").getProblems(), empty());
        assertThat(check(nested + "\"$ref\": \"sub/a.json#/definitions/missing\"}").getProblems(), contains(containsString("does not resolve to anything in the schema")));
    }

    @Test
    public void shouldReadAPointerThatDoesNotPercentDecodeAsWritten() {
        assertThat(check("{\"definitions\": {\"a%zz\": {\"type\": \"string\"}}, \"$ref\": \"#/definitions/a%zz\"}").getProblems(), empty());
        assertThat(check("{\"definitions\": {\"a b\": {\"type\": \"string\"}}, \"$ref\": \"#/definitions/a%20b\"}").getProblems(), empty());
    }

    @Test
    public void shouldNotReadAClasspathRef() {
        for (String ref : new String[]{"classpath:org/mockserver/model/schema/body.json", "resource:/does/not/exist.json"}) {
            JsonSchemaDefinitionChecker.Result result = check("{\"$ref\": \"" + ref + "\"}");
            assertThat(ref, result.getProblems(), empty());
            assertThat(ref, result.getWarnings(), contains("$.$ref: \"" + ref + "\" is read from MockServer's classpath when a request is matched, so it is not checked when the expectation is saved"));
        }
    }

    @Test
    public void shouldRejectASchemaThatDoesNotCompile() {
        assertThat(check("{\"type\": \"number\", \"minimum\": 1, \"exclusiveMinimum\": true}").getProblems(), contains(
            "$: the schema cannot be compiled: exclusiveMinimum value is not a number"
        ));
        assertThat(check("{\"type\": \"number\", \"minimum\": \"1\"}").getProblems(), contains(
            "$: the schema cannot be compiled: minimum value is not a number"
        ));
        assertThat(check("{\"$schema\": \"https://json-schema.org/draft/2020-12/schema\", \"type\": \"array\", \"prefixItems\": []}").getProblems(), contains(
            "$: the schema cannot be compiled: The value of 'prefixItems' MUST be a non-empty array of valid JSON Schemas."
        ));
        assertThat(check("[1, 2]").getProblems(), contains(startsWith("$: the schema cannot be compiled")));
        assertThat(check("{\"type\": ").getProblems(), contains("$: is not valid JSON"));
    }

    @Test
    public void shouldOnlyWarnAboutAValueTheMetaSchemaRejectsThatTheMatcherIgnores() {
        String[][] ignored = {
            {"{\"type\": \"string\", \"minLength\": \"3\"}", "$.minLength: string found, integer expected"},
            {"{\"type\": \"object\", \"required\": \"id\"}", "$.required: string found, array expected"},
            {"{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"string\", \"required\": true}}}", "$.properties.id.required: boolean found, array expected"}
        };
        for (String[] schema : ignored) {
            JsonSchemaDefinitionChecker.Result result = check(schema[0]);
            assertThat(schema[0], result.getProblems(), empty());
            assertThat(schema[0], result.getWarnings(), contains(schema[1] + "; this is not valid JSON Schema, so it may not match the way it reads"));
        }
    }

    @Test
    public void shouldAcceptABooleanSchema() {
        assertThat(check("true").getProblems(), empty());
        assertThat(check("false").getProblems(), empty());
    }

    @Test
    public void shouldReportEveryProblemUpToTheLimit() {
        StringBuilder members = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            members.append(i > 0 ? ", " : "").append("{\"type\": \"strng\"}");
        }
        JsonSchemaDefinitionChecker.Result result = check("{\"allOf\": [" + members + "]}");
        assertThat(result.getProblems(), hasSize(JsonSchemaDefinitionChecker.MAX_REPORTED));
        assertThat(result.getOmittedProblems(), is(10));
        assertThat(result.getCompileProblems(), empty());
        assertThat(result.getOmittedCompileProblems(), is(0));
    }

    @Test
    public void shouldListTheFirstTwentyInvalidPatternsAndCountTheRest() {
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            names.append(i > 0 ? ", " : "").append("\"([a").append(i).append("\": {\"type\": \"string\"}");
        }
        JsonSchemaDefinitionChecker.Result result = check("{\"patternProperties\": {" + names + "}}");

        assertThat(result.getProblems(), hasSize(JsonSchemaDefinitionChecker.MAX_REPORTED));
        assertThat(result.getProblems(), everyItem(containsString("is not a valid regular expression")));
        assertThat(result.getOmittedProblems(), is(5));
        assertThat(result.getCompileProblems(), hasSize(JsonSchemaDefinitionChecker.MAX_REPORTED));
        assertThat(result.getOmittedCompileProblems(), is(5));
    }

    @Test
    public void shouldReportADanglingRefBesideACycleWhoseLocationEndsTheSameWay() {
        List<String> problems = check("{\"allOf\": [{\"$ref\": \"#\"}, {\"$ref\": \"#/definitions/missing\"}]}").getProblems();
        assertThat(problems.toString(), problems, containsInAnyOrder(
            equalTo("$.allOf[0].$ref: refers back to a schema that holds it without moving into the request, so matching never finishes"),
            startsWith("$.allOf[1].$ref: \"#/definitions/missing\" does not resolve to anything in the schema")
        ));
    }

    @Test
    public void shouldRefuseAReachedRefWithMorePartsThanTheSchemaHasLevelsWithoutCompilingIt() {
        JsonSchemaDefinitionChecker.Result result = check("{\"$ref\": \"#/definitions/" + "a/".repeat(4_500_000) + "\"}");

        assertThat(result.getProblems(), contains("$.$ref: its JSON pointer has more parts than the schema has levels (1), and so cannot resolve to anything, so matching is undecided for every request"));
        assertThat(result.getCompileProblems(), empty());
        assertThat(result.getWarnings(), hasItem(containsString("so the schema is not compiled when the expectation is saved")));
    }

    @Test
    public void shouldOnlyWarnAboutAnUnreachedRefWithMorePartsThanTheSchemaHasLevels() {
        // a pointer of up to 1,000 parts is resolved as written
        assertThat(check("{\"$ref\": \"#/" + "a/".repeat(999) + "a\"}").getProblems(), contains(startsWith("$.$ref: \"#/a/a/a/")));

        JsonSchemaDefinitionChecker.Result result = check("{\"properties\": {\"p\": {\"$ref\": \"#/definitions/" + "a/".repeat(2_000) + "\"}}, \"definitions\": {\"a\": {}}}");

        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), hasItem("$.properties.p.$ref: its JSON pointer has more parts than the schema has levels (3), and so cannot resolve to anything, so matching is undecided for a request that reaches it"));
    }

    @Test
    public void shouldTreatADynamicOrRecursiveRefWithMorePartsThanTheSchemaHasLevelsAsARef() {
        String deeper = "#/$defs/" + "a/".repeat(100_000);
        String draft202012 = "{\"$schema\": \"https://json-schema.org/draft/2020-12/schema\", ";

        // a $dynamicRef that names nothing never matches a request that reaches it
        assertThat(check(draft202012 + "\"$dynamicRef\": \"" + deeper + "\"}").getProblems(), contains("$.$dynamicRef: its JSON pointer has more parts than the schema has levels (1), and so cannot resolve to anything, so matching is undecided for every request"));
        assertThat(check(draft202012 + "\"properties\": {\"p\": {\"$dynamicRef\": \"" + deeper + "\"}}}").getProblems(), empty());
        assertThat(check(draft202012 + "\"properties\": {\"p\": {\"$dynamicRef\": \"" + deeper + "\"}}}").getWarnings(), hasItem(startsWith("$.properties.p.$dynamicRef: its JSON pointer has more parts than the schema has levels (3)")));
        // the library compiles a $recursiveRef only when it is "#"
        assertThat(check("{\"$schema\": \"https://json-schema.org/draft/2019-09/schema\", \"properties\": {\"p\": {\"$recursiveRef\": \"" + deeper + "\"}}}").getCompileProblems(), contains("$.properties.p.$recursiveRef: is a JSON pointer, but a $recursiveRef must be \"#\", so the schema does not compile"));
    }

    @Test
    public void shouldStillCompileASchemaWhosePointersAreNoDeeperThanItIs() {
        // three parts into a schema three levels deep names a node, so it is resolved and the schema compiled; a short
        // pointer that names nothing is resolved too, so its problem quotes it
        assertThat(check("{\"definitions\": {\"a\": {\"b\": {\"type\": \"string\"}}}, \"$ref\": \"#/definitions/a/b\"}").getProblems(), empty());
        assertThat(check("{\"definitions\": {\"a\": {\"b\": {\"type\": \"string\"}}}, \"$ref\": \"#/definitions/a/b\"}").getWarnings(), everyItem(not(containsString("not compiled"))));
        // a pointer in a value that is not a schema is not resolved, but is still not compiled
        assertThat(check("{\"const\": {\"$ref\": \"#/" + "a/".repeat(2_000) + "\"}}").getWarnings(), hasItem(containsString("so the schema is not compiled when the expectation is saved")));
        // an id, or a fragment that is not a pointer, is parsed part by part too, so it is not compiled either
        assertThat(check("{\"$id\": \"http://example.com/s.json#" + "a/".repeat(2_000) + "\"}").getWarnings(), hasItem(containsString("so the schema is not compiled when the expectation is saved")));
        assertThat(check("{\"properties\": {\"p\": {\"$ref\": \"#a" + "/a".repeat(2_000) + "\"}}}").getWarnings(), hasItem(containsString("so the schema is not compiled when the expectation is saved")));
        // an invalid pattern, which refuses a schema that is compiled, is then only a warning
        JsonSchemaDefinitionChecker.Result notCompiled = check("{\"pattern\": \"([a\", \"const\": {\"$ref\": \"#/" + "a/".repeat(2_000) + "\"}}");
        assertThat(notCompiled.getProblems(), empty());
        assertThat(notCompiled.getWarnings(), hasItem(startsWith("$.pattern: \"([a\" is not a valid regular expression")));
        // a remote pointer is left to the remote rules
        assertThat(check("{\"$ref\": \"http://192.0.2.1/s.json#/a/b/c/d\"}").getProblems(), contains(containsString("is a remote reference")));
    }

    @Test
    public void shouldMeasureHowDeeplyTheSchemaNestsOutsideItsStrings() {
        assertThat(JsonSchemaDefinitionChecker.depth("{\"a\": \"{[{[\\\"{\", \"b\": [[1], {\"c\": {}}]}"), is(4));
        assertThat(JsonSchemaDefinitionChecker.depth("true"), is(0));
        assertThat(JsonSchemaDefinitionChecker.pointerDeeperThan("#/a/b", 1), is(true));
        assertThat(JsonSchemaDefinitionChecker.pointerDeeperThan("#/a/b", 2), is(false));
        assertThat(JsonSchemaDefinitionChecker.pointerDeeperThan("#anchor/a/b", 0), is(false));
        assertThat(JsonSchemaDefinitionChecker.pointerDeeperThan("other.json#/a/b", 1), is(true));
    }

    @Test
    public void shouldResolveARefPointerAsAJsonPointerReadsIt() {
        String definitions = "\"definitions\": {\"a/b\": {\"type\": \"string\"}, \"t~x\": {\"type\": \"string\"}, \"0\": {\"type\": \"string\"}}";
        for (String ref : List.of("#/definitions/a~1b", "#/definitions/t~0x", "#/definitions/0", "#/allOf/0", "#/definitions/t%7E0x")) {
            String schema = "{" + definitions + ", \"allOf\": [{\"type\": \"string\"}], \"properties\": {\"p\": {\"$ref\": \"" + ref + "\"}}, \"required\": [\"p\"]}";
            assertThat(ref, check(schema).getProblems(), empty());
        }
        for (String ref : List.of("#/definitions/a/b", "#/allOf/00", "#/allOf/1", "#/definitions/0/type/x")) {
            String schema = "{" + definitions + ", \"allOf\": [{\"type\": \"string\"}], \"$ref\": \"" + ref + "\"}";
            assertThat(ref, check(schema).getProblems(), contains(containsString("does not resolve to anything in the schema")));
        }
    }

    @Test
    public void shouldAcceptValidSchemas() {
        String[] valid = {
            "{\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\"}, \"name\": {\"type\": \"string\", \"pattern\": \"^[a-z]+$\"}}, \"required\": [\"id\"]}",
            "{\"definitions\": {\"positiveInt\": {\"type\": \"integer\", \"minimum\": 1}}, \"properties\": {\"count\": {\"$ref\": \"#/definitions/positiveInt\"}}}",
            "{\"$schema\": \"http://json-schema.org/draft-04/schema#\", \"type\": \"number\", \"minimum\": 1, \"exclusiveMinimum\": true}",
            "{\"$schema\": \"https://json-schema.org/draft/2020-12/schema\", \"$defs\": {\"a\": {\"type\": \"string\"}}, \"prefixItems\": [{\"$ref\": \"#/$defs/a\"}]}",
            "{\"$schema\": \"http://json-schema.org/draft-07/schema\", \"type\": \"string\"}",
            "{\"definitions\": {\"a\": {\"$id\": \"#foo\", \"type\": \"string\"}}, \"$ref\": \"#foo\"}",
            "{\"$id\": \"http://example.com/root.json\", \"definitions\": {\"a\": {\"type\": \"string\"}}, \"properties\": {\"a\": {\"$ref\": \"http://example.com/root.json#/definitions/a\"}}}",
            "{\"definitions\": {\"node\": {\"type\": \"object\", \"properties\": {\"next\": {\"$ref\": \"#/definitions/node\"}}}}, \"$ref\": \"#/definitions/node\"}",
            "{\"type\": \"string\", \"nullable\": true, \"example\": \"abc\", \"x-owner\": \"team\"}",
            "{\"type\": [\"string\", \"null\"], \"pattern\": \"^\\\\p{Letter}+$\"}",
            "{\"properties\": {\"a/b\": {\"type\": \"string\"}}, \"$ref\": \"#/properties/a~1b\"}",
            "{\"type\": \"object\", \"additionalProperties\": false, \"patternProperties\": {\"^x-\": {\"type\": \"string\"}}}"
        };
        for (String schema : valid) {
            JsonSchemaDefinitionChecker.Result result = check(schema);
            assertThat(schema, result.getProblems(), empty());
            assertThat(schema, result.getWarnings(), empty());
            // and the matcher builds and validates with it, so nothing accepted here fails when it is used
            new JsonSchemaValidator(new MockServerLogger(), schema).validate("{}", false);
        }
    }

    @Test
    public void shouldWarnAboutAnUnknownKeywordAndSuggestTheClosestOne() {
        JsonSchemaDefinitionChecker.Result result = check("{\"type\": \"object\", \"requird\": [\"id\"], \"properties\": {\"a\": {\"type\": \"string\", \"maxLenght\": 3}}}");

        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), containsInAnyOrder(
            "$.requird: unknown keyword \"requird\", which is ignored (did you mean \"required\"?)",
            "$.properties.a.maxLenght: unknown keyword \"maxLenght\", which is ignored (did you mean \"maxLength\"?)"
        ));
    }

    @Test
    public void shouldWarnAboutAnUnknownKeywordWithNoCloseMatch() {
        assertThat(check("{\"type\": \"string\", \"somethingElse\": 1}").getWarnings(), contains(
            "$.somethingElse: unknown keyword \"somethingElse\", which is ignored"
        ));
    }

    @Test
    public void shouldNotTreatAPropertyNamedLikeAKeywordAsAKeyword() {
        JsonSchemaDefinitionChecker.Result result = check("{\"type\": \"object\", \"properties\": {\"requird\": {\"type\": \"string\"}, \"type\": {\"type\": \"string\"}}}");

        assertThat(result.getProblems(), empty());
        assertThat(result.getWarnings(), empty());
    }

    @Test
    public void shouldWarnAboutAnUnsupportedDraftNamingTheDraftItIsMatchedAs() {
        assertThat(check("{\"$schema\": \"http://json-schema.org/draft-03/schema#\", \"type\": \"string\"}").getWarnings(), contains(
            "$.$schema: \"http://json-schema.org/draft-03/schema#\" is not a JSON Schema draft MockServer supports (draft-04, draft-06, draft-07, 2019-09 or 2020-12), so the schema is matched as draft-04"
        ));
        assertThat(check("{\"$schema\": \"http://example.com/my-meta-schema\", \"type\": \"string\"}").getWarnings(), contains(
            "$.$schema: \"http://example.com/my-meta-schema\" is not a JSON Schema draft MockServer supports (draft-04, draft-06, draft-07, 2019-09 or 2020-12), so the schema is matched as draft-07"
        ));
        // checked against the draft-04 meta-schema, as it is matched, so a draft-03 boolean required only warns
        JsonSchemaDefinitionChecker.Result draft3Required = check("{\"$schema\": \"http://json-schema.org/draft-03/schema#\", \"properties\": {\"id\": {\"type\": \"string\", \"required\": true}}}");
        assertThat(draft3Required.getProblems(), empty());
        assertThat(draft3Required.getWarnings(), hasItem(startsWith("$.properties.id.required: ")));
    }

    @Test
    public void shouldKeepAJsonSchemaOrgMetaSchemaTheLibraryBundles() {
        String vocabulary = "https://json-schema.org/draft/2020-12/meta/validation";

        assertThat(JsonSchemaDefinitionChecker.isUnloadableDialect(new com.fasterxml.jackson.databind.node.TextNode(vocabulary), false), is(false));
        assertThat(JsonSchemaDefinitionChecker.isUnloadableDialect(new com.fasterxml.jackson.databind.node.TextNode("https://json-schema.org/draft-03/schema#"), false), is(true));
        assertThat(JsonSchemaDefinitionChecker.isUnloadableDialect(new com.fasterxml.jackson.databind.node.TextNode("http://example.com/my-meta-schema"), false), is(true));
        assertThat(check("{\"$schema\": \"" + vocabulary + "\", \"type\": \"string\"}").getWarnings(), not(hasItem(containsString("is not a JSON Schema draft"))));
    }

    @Test
    public void shouldMatchWithASchemaOfAnUnsupportedDraftAsTheDraftItsRegistryHas() {
        for (String dialect : new String[]{"http://json-schema.org/draft-03/schema#", "http://example.com/my-meta-schema"}) {
            JsonSchemaValidator validator = new JsonSchemaValidator(new MockServerLogger(), "{\"$schema\": \"" + dialect + "\", \"type\": \"string\"}");

            assertThat(dialect, validator.validate("\"abc\"", false), is(""));
            assertThat(dialect, validator.validate("1", false), containsString("expected a string"));
        }
    }

    @Test
    public void shouldIgnoreTheNotOfAHeaderOrParameterSchema() {
        assertThat(JsonSchemaDefinitionChecker.check("{\"type\": \"strng\", \"not\": {\"type\": \"string\"}}", true).getProblems(), contains(startsWith("$.type: ")));
        JsonSchemaDefinitionChecker.Result withNot = JsonSchemaDefinitionChecker.check("{\"type\": \"string\", \"not\": \"x\"}", false);
        JsonSchemaDefinitionChecker.Result withoutNot = JsonSchemaDefinitionChecker.check("{\"type\": \"string\", \"not\": \"x\"}", true);
        List<String> withNotFindings = new ArrayList<>(withNot.getProblems());
        withNotFindings.addAll(withNot.getWarnings());
        assertThat(withNotFindings, not(empty()));
        assertThat(withoutNot.getProblems(), empty());
        assertThat(withoutNot.getWarnings(), empty());
    }

    @Test
    public void shouldCheckADeeplyNestedSchemaWithoutFailing() {
        StringBuilder schema = new StringBuilder();
        int depth = 900;
        for (int i = 0; i < depth; i++) {
            schema.append("{\"items\": ");
        }
        schema.append("{\"type\": \"string\", \"pattern\": \"([a\"}");
        for (int i = 0; i < depth; i++) {
            schema.append("}");
        }

        // the walk is iterative, so the bad pattern is found however deep it is
        JsonSchemaDefinitionChecker.Result result = check(schema.toString());

        assertThat(result.getProblems(), hasItem(anyOf(containsString("\"([a\" is not a valid regular expression"), containsString("nested too deeply"))));
    }
}
