package org.mockserver.validator.jsonschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Error;
import com.networknt.schema.path.NodePath;
import com.networknt.schema.path.PathType;
import org.junit.Test;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator.jsonSchemaExpectationValidator;
import static org.mockserver.validator.jsonschema.JsonSchemaRequestDefinitionValidator.jsonSchemaRequestDefinitionValidator;
import static org.mockserver.validator.jsonschema.JsonSchemaVerificationSequenceValidator.jsonSchemaVerificationSequenceValidator;
import static org.mockserver.validator.jsonschema.JsonSchemaVerificationValidator.jsonSchemaVerificationValidator;

/**
 * The errors MockServer reports for a document its own schemas reject: one mistake gives the problems of the closest
 * alternative only, located where the mistake is, and a misspelt field names the field it is closest to.
 */
public class ExpectationSchemaClosestAlternativeTest {

    private static final String NOT_ALLOWED = ": field is not allowed, the schema does not allow additional properties";
    private static final String OPEN_API = " (as an open api or swagger request matcher)";
    private static final String REQUEST_PROPERTIES = " (as a request properties matcher)";
    private static final String ANY_OF = " (as an any of (logical OR) request matcher)";
    private final JsonSchemaValidator expectation = jsonSchemaExpectationValidator(new MockServerLogger());

    private String expectationErrors(String json) {
        return expectation.isValid(json, false);
    }

    @Test
    public void shouldReportOnlyTheRequestAlternativeForAPathOfTheWrongType() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":123},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.path: expected a string, found 123"));
    }

    @Test
    public void shouldSuggestTheDeclaredFieldForAMisspeltRequestField() {
        assertThat(expectationErrors("{\"httpRequest\":{\"pth\":\"/a\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.pth" + NOT_ALLOWED + "; did you mean \"path\"?"));
    }

    @Test
    public void shouldSuggestTheDeclaredFieldForAMisspeltTopLevelField() {
        assertThat(expectationErrors("{\"httpReqest\":{\"path\":\"/a\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpReqest" + NOT_ALLOWED + "; did you mean \"httpRequest\"?"));
    }

    @Test
    public void shouldSuggestTheDeclaredFieldForAFieldInTheWrongCase() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"},\"httpResponse\":{\"statuscode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpResponse.statuscode" + NOT_ALLOWED + "; did you mean \"statusCode\"?"));
    }

    @Test
    public void shouldSuggestTheDeclaredFieldOfAMatcherObject() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"method\":{\"nott\":true,\"value\":\"GET\"}},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.method.nott" + NOT_ALLOWED + "; did you mean \"not\"?"));
    }

    @Test
    public void shouldNotSuggestAFieldTheValueAlreadyHas() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"pth\":\"/b\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.pth" + NOT_ALLOWED));
    }

    @Test
    public void shouldNotSuggestAFieldForAnUnrelatedName() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"incorrectField\":\"/b\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.incorrectField" + NOT_ALLOWED));
    }

    @Test
    public void shouldListTheTypesOfEquallyCloseAlternativesInOneError() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"headers\":{\"a\":1}},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.headers.a: expected a string or an array, found 1"));
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"headers\":\"x\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.headers: expected an array or an object, found \"x\""));
    }

    @Test
    public void shouldPreferTheAlternativeThatDeclaresTheFieldsGiven() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"headers\":{\"a\":{\"x\":1}}},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.headers.a.x" + NOT_ALLOWED));
        assertThat(expectationErrors("{\"httpRequest\":{\"operationId\":\"x\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload: is missing, but is required, if specifying OpenAPI request matcher"));
        assertThat(expectationErrors("{\"httpRequest\":{\"specUrlOrPayload\":5},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload: expected a string, found 5"));
    }

    @Test
    public void shouldSayWhenTheProblemsListedBelongToDifferentAlternatives() {
        assertThat(expectationErrors("{\"httpRequest\":{\"specUrlOrPayload\":\"x\",\"path\":\"/a\"},\"httpResponse\":{\"statusCode\":200}}"), is("3 errors:" + NEW_LINE +
            " - $.httpRequest: must match at least one of 6 alternatives, matched none; fix the problems listed for one of the 2 closest" + NEW_LINE +
            " - $.httpRequest.path" + NOT_ALLOWED + OPEN_API + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload" + NOT_ALLOWED + REQUEST_PROPERTIES));
    }

    @Test
    public void shouldListEveryActionTheSchemaAllowsWhenAnExpectationHasNone() throws Exception {
        List<String> actions = new ArrayList<>();
        JsonNode schema = ObjectMapperFactory.createObjectMapper().readTree(FileReader.readFileFromClassPathOrPath("org/mockserver/model/schema/expectation.json"));
        for (JsonNode alternative : schema.get("anyOf")) {
            actions.add(alternative.get("required").get(0).asText());
        }
        String expected = "1 error:" + NEW_LINE +
            " - $: the expectation has no action, add one of " + String.join(", ", actions.subList(0, actions.size() - 1)) + " or " + actions.get(actions.size() - 1);

        assertThat(actions.size(), is(21));
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"}}"), is(expected));
        assertThat(expectationErrors("{}"), is(expected));
    }

    @Test
    public void shouldNameTheMisspeltActionRatherThanListEveryAction() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"},\"httpRespons\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRespons" + NOT_ALLOWED + "; did you mean \"httpResponse\"?"));
    }

    @Test
    public void shouldNameTheMisspeltFieldRatherThanTheRequiredFieldItWasMeantToBe() {
        assertThat(jsonSchemaVerificationValidator(new MockServerLogger()).isValid("{\"httpRequst\":{\"path\":\"/a\"}}", false), is("1 error:" + NEW_LINE +
            " - $.httpRequst" + NOT_ALLOWED + "; did you mean \"httpRequest\"?"));
        assertThat(expectationErrors("{\"httpRequest\":{\"specUrlOrPayloads\":\"x\"},\"httpResponse\":{\"statusCode\":200}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayloads" + NOT_ALLOWED + "; did you mean \"specUrlOrPayload\"?"));
    }

    @Test
    public void shouldNameTheFieldsOfEquallyCloseAlternativesInOneError() {
        assertThat(jsonSchemaVerificationValidator(new MockServerLogger()).isValid("{}", false), is("1 error:" + NEW_LINE +
            " - $: required field is missing, add exactly one of expectationId, httpRequest or httpResponse"));
        assertThat(jsonSchemaVerificationSequenceValidator(new MockServerLogger()).isValid("{}", false), is("1 error:" + NEW_LINE +
            " - $: required field is missing, add exactly one of expectationIds, httpRequests or httpResponses"));
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"},\"steps\":[{}]}"), is("1 error:" + NEW_LINE +
            " - $.steps[0]: required field is missing, add exactly one of httpRequest, httpClassCallback, httpObjectCallback, httpForward, httpOverrideForwardedRequest, httpResponse or httpError"));
    }

    @Test
    public void shouldOnlySayHowManyMatchedWhenSeveralAlternativesMatch() {
        assertThat(jsonSchemaVerificationValidator(new MockServerLogger()).isValid("{\"httpRequest\":{\"path\":\"/a\"},\"expectationId\":{\"id\":\"x\"}}", false), is("1 error:" + NEW_LINE +
            " - $: must match exactly one of 3 alternatives, matched 2"));
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"},\"steps\":[{\"httpRequest\":{\"path\":\"/b\"},\"httpResponse\":{\"statusCode\":200}}]}"), is("1 error:" + NEW_LINE +
            " - $.steps[0]: must match exactly one of 7 alternatives, matched 2"));
    }

    @Test
    public void shouldNotClaimAnActionThatIsPresentIsMissing() {
        String[] invalid = {
            "{\"httpRequest\":{\"path\":123},\"httpResponse\":{\"statusCode\":200}}",
            "{\"httpRequest\":{\"pth\":\"/a\"},\"httpResponse\":{\"statusCode\":200}}",
            "{\"httpRequest\":{\"path\":\"/a\",\"headers\":{\"a\":1}},\"httpResponse\":{\"statusCode\":200}}",
            "{\"httpRequest\":{\"anyOf\":[{\"pth\":\"/a\"}]},\"httpResponse\":{\"statusCode\":200}}",
            "{\"httpRequest\":{\"if\":{\"path\":\"/a\"},\"then\":{\"pth\":\"/b\"}},\"httpResponse\":{\"statusCode\":200}}"
        };
        for (String json : invalid) {
            String errors = expectationErrors(json);
            assertThat(json, errors, containsString("1 error:"));
            assertThat(json, errors, not(containsString("action")));
            assertThat(json, errors, not(containsString("$.httpResponse")));
            assertThat(json, errors, not(containsString("anyOf:")));
            assertThat(json, errors, not(containsString("binaryData")));
            assertThat(json, errors, not(containsString("dnsName")));
            assertThat(json, errors, not(containsString("specUrlOrPayload")));
            assertThat(json, errors, not(containsString("alternatives")));
        }
    }

    @Test
    public void shouldChooseTheClosestAlternativeWithinANestedRequestDefinition() {
        assertThat(expectationErrors("{\"httpRequest\":{\"anyOf\":[{\"path\":5},{\"pth\":\"/b\"}]},\"httpResponse\":{\"statusCode\":200}}"), is("2 errors:" + NEW_LINE +
            " - $.httpRequest.anyOf[0].path: expected a string, found 5" + NEW_LINE +
            " - $.httpRequest.anyOf[1].pth" + NOT_ALLOWED + "; did you mean \"path\"?"));
    }

    @Test
    public void shouldChooseTheClosestAlternativeForEachValueTheSameAlternativesApplyTo() {
        assertThat(expectationErrors("{\"httpRequest\":{\"anyOf\":[\"\",1]},\"httpResponse\":{\"statusCode\":200}}"), is("2 errors:" + NEW_LINE +
            " - $.httpRequest.anyOf[0]: expected an object, found \"\"" + NEW_LINE +
            " - $.httpRequest.anyOf[1]: expected an object, found 1"));
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\"},\"steps\":[{\"httpResponse\":{\"statusCode\":\"x\"}},{\"httpForward\":{\"host\":\"h\",\"port\":\"x\"}}]}"), is("2 errors:" + NEW_LINE +
            " - $.steps[0].httpResponse.statusCode: expected an integer, found \"x\"" + NEW_LINE +
            " - $.steps[1].httpForward.port: expected an integer, found \"x\""));
    }

    @Test
    public void shouldSuggestOnlyANameAFewEditsAway() {
        List<String> declared = List.of("path", "method", "headers", "queryStringParameters");

        assertThat(ExpectationSchemaHints.closestName("pth", declared, null), is("path"));
        assertThat(ExpectationSchemaHints.closestName("methdo", declared, null), is("method"));
        assertThat(ExpectationSchemaHints.closestName("HEADERS", declared, null), is("headers"));
        assertThat(ExpectationSchemaHints.closestName("queryStringParamters", declared, null), is("queryStringParameters"));
        assertThat(ExpectationSchemaHints.closestName("xyz", declared, null), is(nullValue()));
        assertThat(ExpectationSchemaHints.closestName("body", declared, null), is(nullValue()));
    }

    @Test
    public void shouldAllowOneEditForAShortNameAndCountASwapAsOne() {
        assertThat(ExpectationSchemaHints.closestName("pa", List.of("path"), null), is(nullValue()));
        assertThat(ExpectationSchemaHints.closestName("ptah", List.of("path"), null), is("path"));
    }

    @Test
    public void shouldSuggestNothingForAVeryLongNameInLinearTime() {
        String name = "p".repeat(49_000);
        String json = "{\"httpRequest\":{\"path\":\"/a\",\"" + name + "\":1},\"httpResponse\":{\"statusCode\":200}}";

        long start = System.nanoTime();
        String errors = expectationErrors(json);
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(errors, containsString(NOT_ALLOWED));
        assertThat(errors, not(containsString("did you mean")));
        assertThat(ExpectationSchemaHints.closestName(name, List.of("path"), null), is(nullValue()));
        assertThat(millis, lessThan(5_000L));
    }

    @Test
    public void shouldReportEquallyCloseAlternativesAsATieWhateverIsInsideThem() {
        assertThat(expectationErrors("{\"httpRequest\":{\"specUrlOrPayload\":5,\"path\":1},\"httpResponse\":{}}"), is("5 errors:" + NEW_LINE +
            " - $.httpRequest: must match at least one of 6 alternatives, matched none; fix the problems listed for one of the 2 closest" + NEW_LINE +
            " - $.httpRequest.path: expected a string, found 1" + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.path" + NOT_ALLOWED + OPEN_API + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload" + NOT_ALLOWED + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload: expected a string, found 5" + OPEN_API));
    }

    @Test
    public void shouldLabelEachProblemOfATieWithTheAlternativeItBelongsTo() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"anyOf\":[{}],\"zz\":1},\"httpResponse\":{}}"), is("4 errors:" + NEW_LINE +
            " - $.httpRequest: must match at least one of 6 alternatives, matched none; fix the problems listed for one of the 2 closest" + NEW_LINE +
            " - $.httpRequest.anyOf" + NOT_ALLOWED + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.path" + NOT_ALLOWED + ANY_OF + NEW_LINE +
            " - $.httpRequest.zz" + NOT_ALLOWED + " (as a request properties matcher or as an any of (logical OR) request matcher)"));
    }

    @Test
    public void shouldLabelAProblemOfANestedTieWithTheInnermostAlternative() {
        assertThat(expectationErrors("{\"httpRequest\":{\"specUrlOrPayload\":5,\"path\":1,\"anyOf\":[{\"specUrlOrPayload\":5,\"path\":1}]},\"httpResponse\":{}}"), is("11 errors:" + NEW_LINE +
            " - $.httpRequest: must match at least one of 6 alternatives, matched none; fix the problems listed for one of the 3 closest" + NEW_LINE +
            " - $.httpRequest.anyOf" + NOT_ALLOWED + " (as a request properties matcher or as an open api or swagger request matcher)" + NEW_LINE +
            " - $.httpRequest.anyOf[0]: must match at least one of 4 alternatives, matched none; fix the problems listed for one of the 2 closest" + NEW_LINE +
            " - $.httpRequest.anyOf[0].path: expected a string, found 1" + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.anyOf[0].path" + NOT_ALLOWED + OPEN_API + NEW_LINE +
            " - $.httpRequest.anyOf[0].specUrlOrPayload" + NOT_ALLOWED + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.anyOf[0].specUrlOrPayload: expected a string, found 5" + OPEN_API + NEW_LINE +
            " - $.httpRequest.path: expected a string, found 1" + REQUEST_PROPERTIES + NEW_LINE +
            " - $.httpRequest.path" + NOT_ALLOWED + " (as an open api or swagger request matcher or as an any of (logical OR) request matcher)" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload" + NOT_ALLOWED + " (as a request properties matcher or as an any of (logical OR) request matcher)" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload: expected a string, found 5" + OPEN_API));
    }

    @Test
    public void shouldNumberAnUntitledAlternativeOfATieAndListItInThatOrder() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"pathParameters\":{\"id\":[{\"schema\":{\"type\":7}}]}},\"httpResponse\":{}}"), is("3 errors:" + NEW_LINE +
            " - $.httpRequest.pathParameters.id[0].schema.type: must match at least one of 2 alternatives, matched none; fix the problems listed for one of the 2 closest" + NEW_LINE +
            " - $.httpRequest.pathParameters.id[0].schema.type: expected one of \"array\", \"boolean\", \"integer\", \"null\", \"number\", \"object\", \"string\", found 7 (alternative 1 of 2)" + NEW_LINE +
            " - $.httpRequest.pathParameters.id[0].schema.type: expected an array, found 7 (alternative 2 of 2)"));
    }

    @Test
    public void shouldMergeTheTypesOfEveryValueBeforeLimitingTheProblemsShown() {
        StringBuilder headers = new StringBuilder();
        StringBuilder expected = new StringBuilder("30 errors:");
        for (int i = 0; i < 30; i++) {
            headers.append(i == 0 ? "" : ",").append("\"h").append(i).append("\":").append(i);
            if (i < SchemaProblemReport.MAX_PROBLEMS_SHOWN) {
                expected.append(NEW_LINE).append(" - $.httpRequest.headers.h").append(i).append(": expected a string or an array, found ").append(i);
            }
        }
        expected.append(NEW_LINE).append(" - 5 more errors not shown");

        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"headers\":{" + headers + "}},\"httpResponse\":{}}"), is(expected.toString()));
    }

    @Test
    public void shouldNotSummariseAnAlternativeAlreadyDiscardedByAnOuterOne() {
        assertThat(expectationErrors("{\"httpRequest\":{\"path\":\"/a\",\"method\":\"GET\",\"if\":{\"specUrlOrPayload\":\"x\",\"path\":\"/b\"}},\"httpResponse\":{}}"), is("1 error:" + NEW_LINE +
            " - $.httpRequest.if" + NOT_ALLOWED));
    }

    @Test
    public void shouldKeepARequiredFieldThatNoMisspeltFieldSupplies() {
        assertThat(expectationErrors("{\"httpRequest\":{\"operationId\":\"op\"},\"httpResponse\":{\"satusCode\":200}}"), is("2 errors:" + NEW_LINE +
            " - $.httpRequest.specUrlOrPayload: is missing, but is required, if specifying OpenAPI request matcher" + NEW_LINE +
            " - $.httpResponse.satusCode" + NOT_ALLOWED + "; did you mean \"statusCode\"?"));
    }

    @Test
    public void shouldStayInvalidWhenPruningAndRefiningLeaveNothing() {
        Error missingAction = Error.builder()
            .keyword("required")
            .property("httpResponse")
            .message("required")
            .instanceLocation(new NodePath(PathType.JSON_PATH))
            .evaluationPath(new NodePath(PathType.JSON_PATH).append("anyOf").append(0).append("required"))
            .build();

        SchemaProblemReport report = ExpectationSchemaHints.report(List.of(missingAction), value -> value, 10_000, Expectation.class, null, List.of(), problems -> List.of());

        assertThat(report.isValid(), is(false));
        assertThat(report.text(), containsString("$.httpResponse: required field is missing"));
    }

    @Test
    public void shouldCountTheTextOfAProblemFoundInSeveralAlternativesOnceTowardsTheCharacterLimit() {
        Error inFirst = required("a");
        Error inSecond = required("a");
        Error other = required("b");
        String line = "$.a: required field is missing";
        NetworkntSchemaProblems.Refinement refinement = new NetworkntSchemaProblems.Refinement() {
            @Override
            public List<SchemaProblem> refine(List<SchemaProblem> problems) {
                return problems;
            }

            @Override
            public SchemaProblem labelled(Error error, SchemaProblem problem) {
                return error == inFirst ? problem.toBuilder().branch("first", 0).build() : error == inSecond ? problem.toBuilder().branch("second", 1).build() : problem;
            }
        };

        SchemaProblemReport report = NetworkntSchemaProblems.report(List.of(inFirst, inSecond, other), value -> value, line.length() + 1, Expectation.class, null, refinement);

        assertThat(report.text(), containsString("$.b: required field is missing"));
    }

    @Test
    public void shouldNumberAnUntitledTiedAlternativeByItsPlaceAmongAllTheAlternatives() {
        List<Error> errors = List.of(
            Error.builder().keyword("type").message("type").instanceLocation(new NodePath(PathType.JSON_PATH))
                .evaluationPath(new NodePath(PathType.JSON_PATH).append("oneOf").append(0).append("type")).build(),
            requiredIn(1, "a"), requiredIn(1, "b"), requiredIn(2, "c"), requiredIn(2, "d"));

        String text = ExpectationSchemaHints.report(errors, value -> value, 10_000, Expectation.class, null).text();

        assertThat(text, containsString("$.a: required field is missing (alternative 2 of 3)"));
        assertThat(text, containsString("$.c: required field is missing (alternative 3 of 3)"));
        assertThat(text, not(containsString("alternative 1 of 3")));
    }

    private static Error requiredIn(int alternative, String property) {
        return Error.builder()
            .keyword("required")
            .property(property)
            .message("required")
            .instanceLocation(new NodePath(PathType.JSON_PATH))
            .evaluationPath(new NodePath(PathType.JSON_PATH).append("oneOf").append(alternative).append("required"))
            .build();
    }

    private static Error required(String property) {
        return Error.builder()
            .keyword("required")
            .property(property)
            .message("required")
            .instanceLocation(new NodePath(PathType.JSON_PATH))
            .evaluationPath(new NodePath(PathType.JSON_PATH).append("required"))
            .build();
    }

    @Test
    public void shouldReportTheProblemsBuiltWhenRefiningLeavesNone() {
        Error missingAction = Error.builder()
            .keyword("required")
            .property("httpResponse")
            .message("required")
            .instanceLocation(new NodePath(PathType.JSON_PATH))
            .evaluationPath(new NodePath(PathType.JSON_PATH).append("anyOf").append(0).append("required"))
            .build();

        SchemaProblemReport report = NetworkntSchemaProblems.report(List.of(missingAction), value -> value, 10_000, Expectation.class, null, problems -> List.of());

        assertThat(report.isValid(), is(false));
        assertThat(report.text(), is(NetworkntSchemaProblems.report(List.of(missingAction), value -> value, 10_000, Expectation.class, null).text()));
    }

    @Test
    public void shouldPruneDeeplyNestedAlternativesInTimeThatGrowsWithTheirDepthNotItsFourthPower() throws InterruptedException {
        int depth = 160;
        String json = "{\"anyOf\":[".repeat(depth) + "{\"path\":1}" + "]}".repeat(depth);
        JsonSchemaValidator requestDefinition = jsonSchemaRequestDefinitionValidator(new MockServerLogger());
        AtomicReference<String> errors = new AtomicReference<>();
        // a stack large enough for the schema library to check this depth at all
        Thread check = new Thread(null, () -> errors.set(requestDefinition.isValid(json, false)), "deeply-nested-check", 256L * 1024 * 1024);
        check.setDaemon(true);

        check.start();
        check.join(TimeUnit.SECONDS.toMillis(20));

        assertThat("still pruning after 20 seconds", check.isAlive(), is(false));
        assertThat(errors.get(), startsWith("1 error:" + NEW_LINE + " - $.anyOf[0].anyOf[0]."));
        assertThat(errors.get(), endsWith(": expected a string, found 1"));
    }
}
