package org.mockserver.error;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import org.mockserver.model.HttpResponse;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemReport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockserver.model.HttpRequest.request;

public class MockServerErrorTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String SECRET = "SECRETMARKER-1234567";

    private static SchemaProblem notAllowed() {
        return SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, "field is not allowed, the schema does not allow additional properties")
            .keyword("additionalProperties")
            .location("$.httpRequest.paht")
            .pointer("/httpRequest/paht")
            .hint("did you mean \"path\"?")
            .build();
    }

    private static SchemaProblem typeProblem() {
        return SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected an integer, found \"abc\"")
            .keyword("type")
            .location("$.httpResponse.statusCode")
            .pointer("/httpResponse/statusCode")
            .expected("an integer")
            .found("\"abc\"")
            .build();
    }

    private static JsonNode json(MockServerError error) throws Exception {
        return OBJECT_MAPPER.readTree(error.json());
    }

    @Test
    public void shouldPutASingleProblemInTheMessageAndItsHintBelowIt() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(notAllowed()).build();

        assertThat(error.getMessage(), is("incorrect expectation json format: $.httpRequest.paht: field is not allowed, the schema does not allow additional properties"));
        assertThat(error.text(), is("incorrect expectation json format: $.httpRequest.paht: field is not allowed, the schema does not allow additional properties\n"
            + "  hint: did you mean \"path\"?\n"
            + "kind: INVALID_EXPECTATION\n"
            + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION"));
        assertThat(error.getFix(), is(nullValue()));
        assertThat(error.getStatus(), is(400));
    }

    @Test
    public void shouldListSeveralProblemsAndGiveTheKindsFixWhenNoProblemHasAHint() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(typeProblem()).problem(typeProblem().toBuilder().location("$[1].httpResponse.statusCode").build()).build();

        assertThat(error.text(), is("incorrect expectation json format: 2 errors\n"
            + " - $.httpResponse.statusCode: expected an integer, found \"abc\"\n"
            + " - $[1].httpResponse.statusCode: expected an integer, found \"abc\"\n"
            + "fix: correct each problem listed and send the expectation again\n"
            + "kind: INVALID_EXPECTATION\n"
            + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION"));
    }

    @Test
    public void shouldWriteEveryFieldAsJsonWithTheTextForm() throws Exception {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_SETTING, "maxExpectations must be between 0 and 100000, got: -5")
            .fix("give maxExpectations a value from 0 to 100000")
            .example("{\"maxExpectations\": 5000}")
            .setting("maxExpectations", "5000")
            .correlationId("some-id")
            .build();

        JsonNode json = json(error);
        assertThat(json.path("error").asText(), is(error.getMessage()));
        assertThat(json.path("message").asText(), is("maxExpectations must be between 0 and 100000, got: -5"));
        assertThat(json.path("kind").asText(), is("INVALID_SETTING"));
        assertThat(json.path("fix").asText(), is("give maxExpectations a value from 0 to 100000"));
        assertThat(json.path("example").asText(), is("{\"maxExpectations\": 5000}"));
        assertThat(json.path("setting").path("name").asText(), is("maxExpectations"));
        assertThat(json.path("setting").path("value").asText(), is("5000"));
        assertThat(json.path("docs").asText(), is(ErrorKind.INVALID_SETTING.docs()));
        assertThat(json.path("correlationId").asText(), is("some-id"));
        assertThat(json.path("text").asText(), is(error.text()));
        assertThat(json.has("problems"), is(false));
        assertThat(error.text(), is("maxExpectations must be between 0 and 100000, got: -5\n"
            + "fix: give maxExpectations a value from 0 to 100000\n"
            + "example:\n"
            + "  {\"maxExpectations\": 5000}\n"
            + "setting: maxExpectations=5000\n"
            + "correlation id: some-id\n"
            + "kind: INVALID_SETTING\n"
            + "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_SETTING"));
    }

    @Test
    public void shouldWriteProblemsWithSchemaProblemFields() throws Exception {
        JsonNode problem = json(MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(notAllowed()).build()).path("problems").get(0);

        assertThat(problem.path("kind").asText(), is("NOT_ALLOWED"));
        assertThat(problem.path("keyword").asText(), is("additionalProperties"));
        assertThat(problem.path("location").asText(), is("$.httpRequest.paht"));
        assertThat(problem.path("pointer").asText(), is("/httpRequest/paht"));
        assertThat(problem.path("message").asText(), is("field is not allowed, the schema does not allow additional properties"));
        assertThat(problem.path("hint").asText(), is("did you mean \"path\"?"));
    }

    @Test
    public void shouldNeverShowASensitiveSettingsValue() throws Exception {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_SETTING, "invalid setting").setting("controlPlaneBasicAuthenticationCredentials", "admin:" + SECRET).build();

        assertThat(error.text(), not(containsString(SECRET)));
        assertThat(error.json(), not(containsString(SECRET)));
        assertThat(json(error).path("setting").path("value").asText(), is("***REDACTED***"));
    }

    @Test
    public void shouldMaskACredentialAfterAnAuthenticationSchemeInEveryText() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "header Authorization: Bearer " + SECRET + " was rejected")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "found Basic " + SECRET).location("$.a").hint("not Token " + SECRET).build())
            .fix("remove Bearer " + SECRET)
            .example("Authorization: Bearer " + SECRET)
            .build();

        assertThat(error.text(), not(containsString(SECRET)));
        assertThat(error.json(), not(containsString(SECRET)));
        assertThat(error.text(), containsString("Bearer ***REDACTED***"));
    }

    @Test
    public void shouldNotTakeAWordAfterASchemeForACredential() {
        assertThat(MockServerError.error(ErrorKind.UNAUTHORIZED, "Basic authentication failed").build().getMessage(), is("Basic authentication failed"));
    }

    @Test
    public void shouldHideACredentialFoundByItsNameInTheDocumentInFoundAndInTheMessage() throws Exception {
        String document = "{\"httpRequest\": {\"headers\": [{\"name\": \"X-Api-Key\", \"values\": \"" + SECRET + "\"}],"
            + " \"cookies\": {\"session\": 987654321012}, \"queryStringParameters\": {\"api_key\": [\"xyz\"]}}}";
        SchemaProblemReport report = SchemaProblemReport.of(List.of(
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected an array, found \"" + SECRET + "\"").location("$.httpRequest.headers[0].values").pointer("/httpRequest/headers/0/values").found("\"" + SECRET + "\"").build(),
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected a string, found 987654321012").location("$.httpRequest.cookies.session").pointer("/httpRequest/cookies/session").found("987654321012").build(),
            SchemaProblem.problem(SchemaProblem.Kind.LENGTH, "expected at least 4 characters, found \"xyz\"").location("$.httpRequest.queryStringParameters.api_key[0]").pointer("/httpRequest/queryStringParameters/api_key/0").found("\"xyz\"").build(),
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected an integer, found \"abc\"").location("$.httpResponse.statusCode").pointer("/httpResponse/statusCode").found("\"abc\"").build()
        ), 0, 0);

        MockServerError error = MockServerError.rejected(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", report, document);

        java.util.Map<String, JsonNode> problems = new java.util.HashMap<>();
        json(error).path("problems").forEach(problem -> problems.put(problem.path("pointer").asText(), problem));
        assertThat(problems.get("/httpRequest/headers/0/values").path("found").asText(), is("a redacted value"));
        assertThat(problems.get("/httpRequest/headers/0/values").path("message").asText(), is("expected an array, found a redacted value"));
        assertThat(problems.get("/httpRequest/cookies/session").path("found").asText(), is("a redacted value"));
        assertThat(problems.get("/httpRequest/cookies/session").path("message").asText(), is("expected a string, found a redacted value"));
        assertThat(problems.get("/httpRequest/queryStringParameters/api_key/0").path("found").asText(), is("a redacted value"));
        assertThat(problems.get("/httpResponse/statusCode").path("found").asText(), is("\"abc\""));
        assertThat(error.json(), not(containsString(SECRET)));
        assertThat(error.json(), not(containsString("987654321012")));
        assertThat(error.json(), not(containsString("xyz")));
    }

    @Test
    public void shouldHideEveryValueFoundWhenTheDocumentIsTooLargeToCheckForCredentials() throws Exception {
        StringBuilder document = new StringBuilder("{\"httpRequest\": {\"body\": {\"type\": \"JSON\", \"json\": [");
        for (int i = 0; i < 100_010; i++) {
            document.append(i == 0 ? "0" : ",0");
        }
        document.append("]}, \"headers\": {\"Authorization\": [24681357913579]}}, \"httpResponse\": {\"statusCode\": \"abc\"}}");
        SchemaProblemReport report = SchemaProblemReport.of(List.of(
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected a string, found 24681357913579").location("$.httpRequest.headers.Authorization[0]").pointer("/httpRequest/headers/Authorization/0").found("24681357913579").build(),
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected an integer, found \"abc\"").location("$.httpResponse.statusCode").pointer("/httpResponse/statusCode").found("\"abc\"").build()
        ), 0, 0);

        MockServerError error = MockServerError.rejected(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", report, document.toString());

        assertThat(error.json(), not(containsString("24681357913579")));
        assertThat(error.json(), not(containsString("abc")));
        json(error).path("problems").forEach(problem -> assertThat(problem.path("found").asText(), is("a redacted value")));
        assertThat(error.text(), containsString("the values found are not shown, as the document is too large to check for credentials"));
        assertThat(Credentials.in(document.toString()).isComplete(), is(false));
    }

    @Test
    public void shouldNotMaskAMatchersOwnWordsUnderACredentialName() throws Exception {
        String document = "{\"httpRequest\": {\"path\": 5, \"headers\": {\"Authorization\": [{\"schema\": {\"type\": \"string\", \"pattern\": \"^Bearer SECRETMARKER\"}}, {\"not\": true}]}}}";
        SchemaProblemReport report = SchemaProblemReport.of(List.of(
            SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected a string, found 5").location("$.httpRequest.path").pointer("/httpRequest/path").expected("a string").found("5").build()
        ), 0, 0);

        MockServerError error = MockServerError.rejected(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format", report, document);

        assertThat(error.text(), containsString("$.httpRequest.path: expected a string, found 5"));
        assertThat(json(error).path("problems").get(0).path("expected").asText(), is("a string"));
        assertThat(error.json(), not(containsString("REDACTED")));
    }

    @Test
    public void shouldShareOneCredentialsBetweenErrorsBuiltAtTheSameTime() throws Exception {
        Credentials shared = Credentials.of(List.of(SECRET, "OTHERMARKER-7654321"));
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<String>> texts = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                int n = i;
                texts.add(threads.submit(() -> MockServerError.error(ErrorKind.INVALID_REQUEST, "cannot use " + (n % 2 == 0 ? SECRET : "OTHERMARKER-7654321") + " here").credentials(shared).build().text()));
            }
            for (java.util.concurrent.Future<String> text : texts) {
                assertThat(text.get(), allOf(not(containsString("MARKER")), containsString("***REDACTED***")));
            }
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    public void shouldFindBodyFieldCredentialsWithTheConfigurationGiven() {
        String document = "{\"httpRequest\": {\"body\": {\"pin\": \"PINMARKER-4321\"}}}";
        org.mockserver.configuration.Configuration configuration = org.mockserver.configuration.Configuration.configuration().fixtureBodyRedactFields("pin");

        MockServerError withConfiguration = MockServerError.error(ErrorKind.INVALID_REQUEST, "cannot use PINMARKER-4321 here").credentials(Credentials.in(document, configuration)).build();
        MockServerError withoutField = MockServerError.error(ErrorKind.INVALID_REQUEST, "cannot use PINMARKER-4321 here").credentials(Credentials.in(document, org.mockserver.configuration.Configuration.configuration().fixtureBodyRedactFields(""))).build();

        assertThat(withConfiguration.text(), not(containsString("PINMARKER")));
        assertThat(withoutField.text(), containsString("PINMARKER-4321"));
    }

    @Test
    public void shouldNeverQuoteAnUnquotedWordInABodyThatIsNotJson() {
        for (String word : new String[]{"sk_live_SECRETUNQUOTED123456", "ab'SECRETAPOS-1", "SECRETBARE-778899"}) {
            String document = "{\"headers\": {\"X-Api-Key\": [" + word + "]}}";
            com.fasterxml.jackson.core.JsonProcessingException notJson = assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class, () -> OBJECT_MAPPER.readTree(document));

            MockServerError error = MockServerError.malformedJson(notJson);

            assertThat(error.json(), not(containsString("SECRET")));
            assertThat(error.getMessage(), allOf(startsWith("not valid JSON at line 1, column "), containsString(": found an unquoted word of ")));
        }
    }

    @Test
    public void shouldHideEveryOccurrenceOfACredentialInAProblemsMessage() {
        SchemaProblemReport report = SchemaProblemReport.of(List.of(
            SchemaProblem.problem(SchemaProblem.Kind.RANGE, "Ab1 is not allowed; found Ab1").location("$.headers.Authorization[0]").pointer("/headers/Authorization/0").found("Ab1").build()
        ), 0, 0);

        MockServerError error = MockServerError.rejected(ErrorKind.INVALID_REQUEST, "incorrect request", report, "{\"headers\": {\"Authorization\": [\"Ab1\"]}}");

        assertThat(error.getProblems().get(0).getMessage(), is("a redacted value is not allowed; found a redacted value"));
        assertThat(error.json(), not(containsString("Ab1")));
    }

    @Test
    public void shouldShowTheNameOfAFieldThatIsNotAllowedButNotItsValue() {
        String document = "{\"apiKey\": \"" + SECRET + "\"}";
        MockServerError named = MockServerError.error(ErrorKind.INVALID_REQUEST, "invalid request")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, "unknown field 'apiKey'").location("$.apiKey").pointer("/apiKey").found("apiKey").build())
            .credentials(Credentials.in(document))
            .build();
        MockServerError valued = MockServerError.error(ErrorKind.INVALID_REQUEST, "invalid request")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, "is not allowed, found " + SECRET).location("$.apiKey").pointer("/apiKey").found(SECRET).build())
            .credentials(Credentials.in(document))
            .build();

        assertThat(named.getProblems().get(0).getFound(), is("apiKey"));
        assertThat(named.getProblems().get(0).getMessage(), is("unknown field 'apiKey'"));
        assertThat(valued.getProblems().get(0).getFound(), is("a redacted value"));
        assertThat(valued.json(), not(containsString(SECRET)));
    }

    @Test
    public void shouldMaskACredentialValueWhereverATextRepeatsIt() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "cannot use " + SECRET + " here")
            .credentials(Credentials.in("{\"headers\": {\"Authorization\": \"" + SECRET + "\"}}"))
            .build();

        assertThat(error.getMessage(), is("cannot use ***REDACTED*** here"));
    }

    @Test
    public void shouldMaskBeforeShorteningSoNoPartOfASecretIsShown() {
        String longPrefix = "x".repeat(MockServerError.MAX_MESSAGE_CHARACTERS - 20);
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, longPrefix + " Bearer " + SECRET).mask(text -> text).build();

        assertThat(error.getMessage().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(error.getMessage(), not(containsString("SECRETM")));
    }

    @Test
    public void shouldApplyAProducersMaskFirst() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "value " + SECRET + " is wrong")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "found " + SECRET).location("$.x").found(SECRET).build())
            .mask(text -> text.replace(SECRET, "***REDACTED***"))
            .build();

        assertThat(error.text(), not(containsString(SECRET)));
        assertThat(error.json(), not(containsString(SECRET)));
    }

    @Test
    public void shouldEscapeControlAndBidiCharactersInEveryField() throws Exception {
        String hostile = "a\u001b[31mred\u202eevil\u2066x\r\ny\u0085";
        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "summary " + hostile)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "message " + hostile).location("$['" + hostile + "']").found(hostile).hint("hint " + hostile).build())
            .problem(typeProblem())
            .fix("fix " + hostile)
            .build();

        for (String rendered : new String[]{error.text(), json(error).path("text").asText(), json(error).path("problems").toString(), json(error).path("message").asText()}) {
            assertThat(rendered, not(containsString("\u001b")));
            assertThat(rendered, not(containsString("\u202e")));
            assertThat(rendered, not(containsString("\u2066")));
            assertThat(rendered, not(containsString("\r")));
            assertThat(rendered, not(containsString("\u0085")));
        }
        // one line each for the message, two problems, a hint, the fix, the kind and the docs
        assertThat(error.text().split("\n").length, is(7));
        assertThat(error.getMessage(), containsString("\\u001b[31mred\\u202eevil"));
    }

    @Test
    public void shouldKeepAVerificationReportAsItIsApartFromControlCharacters() {
        String report = "Request not found exactly once, expected:<{\n  \"path\" : \"/a\"\n}> but was:<{\n  \"path\" : \"/b\u001b\"\n}>\n\tclosest match";

        MockServerError error = MockServerError.verificationFailed(report);

        assertThat(error.getKind(), is(ErrorKind.VERIFICATION_FAILED));
        assertThat(error.getStatus(), is(406));
        assertThat(error.getMessage(), is("Request not found exactly once"));
        assertThat(error.text(), is(report.replace("\u001b", "\\u001b")));
        assertThat(error.getFix(), is(ErrorKind.VERIFICATION_FAILED.fix()));
    }

    @Test
    public void shouldUseTheFirstLineAsAVerificationMessageWithoutExpected() {
        assertThat(MockServerError.verificationFailed("Request sequence not found\nmore").getMessage(), is("Request sequence not found"));
    }

    @Test
    public void shouldLimitEveryField() throws Exception {
        String huge = "y".repeat(1_000_000);
        String hugeLocation = "$." + huge;
        String hugePointer = "/" + huge;
        List<SchemaProblem> problems = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            problems.add(SchemaProblem.problem(SchemaProblem.Kind.OTHER, huge).location(hugeLocation).pointer(hugePointer).found(huge).expected(huge).hint(huge).build());
        }

        long started = System.nanoTime();
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, huge).problems(problems).fix(huge).example(huge).setting(huge, huge).build();
        String text = error.text();
        String json = error.json();
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        assertThat(error.getMessage().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(error.getProblems().size(), lessThanOrEqualTo(MockServerError.MAX_PROBLEMS));
        assertThat(error.getProblems().size() + error.getProblemsNotShown(), is(10_000L));
        assertThat(error.getFix().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(error.getExample().length(), lessThanOrEqualTo(MockServerError.MAX_EXAMPLE_CHARACTERS));
        for (SchemaProblem problem : error.getProblems()) {
            assertThat(problem.getLocation().length(), lessThanOrEqualTo(MockServerError.MAX_LOCATION_CHARACTERS));
            assertThat(problem.getPointer().length(), lessThanOrEqualTo(MockServerError.MAX_LOCATION_CHARACTERS));
            assertThat(problem.getFound(), is("a value of 1000000 characters"));
            assertThat(problem.getMessage().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
            assertThat(problem.getHint().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        }
        assertThat(text.length(), lessThanOrEqualTo(MockServerError.MAX_TEXT_CHARACTERS));
        assertThat(text, containsString(" more not shown"));
        assertThat(json.length(), lessThan(3 * MockServerError.MAX_TEXT_CHARACTERS));
        assertThat("rendering a huge error is bounded, took " + elapsedMillis + "ms", elapsedMillis, lessThan(10_000L));
    }

    @Test
    public void shouldCountProblemsBeyondTwentyFive() throws Exception {
        List<SchemaProblem> problems = new ArrayList<>(Collections.nCopies(30, typeProblem()));

        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problems(problems).problemsNotShown(5).build();

        assertThat(error.getProblems(), hasSize(25));
        assertThat(error.getProblemsNotShown(), is(10L));
        assertThat(error.getMessage(), is("incorrect expectation json format: 35 errors"));
        assertThat(error.text(), containsString("\n - and 10 more not shown\n"));
        assertThat(json(error).path("problemsNotShown").asLong(), is(10L));
    }

    @Test
    public void shouldNotShortenASurrogatePairInHalf() {
        String emoji = "😀";
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, emoji.repeat(400)).build();

        String message = error.getMessage();
        assertThat(message.length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(Character.isHighSurrogate(message.charAt(message.length() - 4)), is(false));
    }

    @Test
    public void shouldBuildTheSameErrorEachTime() {
        MockServerError.Builder builder = MockServerError.error(ErrorKind.INVALID_REQUEST, "a\u001bb").example("x\u001by").setting("s", "v\u001b");

        assertThat(builder.build().text(), is(builder.build().text()));
    }

    @Test
    public void shouldRefuseAStatusThatIsNotAnError() {
        assertThrows(IllegalArgumentException.class, () -> MockServerError.error(ErrorKind.INVALID_REQUEST, "x").status(200));
    }

    @Test
    public void shouldReportAMalformedJsonDocumentWithoutAClassName() {
        MockServerError error = MockServerError.malformedJson(new JsonParseException(null, "Unexpected character ('x' (code 120))"));

        assertThat(error.getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(error.getMessage(), startsWith("not valid JSON"));
        assertThat(error.text(), not(containsString("com.fasterxml")));
        assertThat(error.text(), not(containsString("Exception")));
    }

    @Test
    public void shouldTurnASchemaReportOfOnlyNotJsonIntoMalformedJson() {
        SchemaProblemReport report = SchemaProblemReport.of(SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, "not valid JSON at line 1, column 2: it ends before it is complete").build());

        MockServerError error = MockServerError.rejected(ErrorKind.INVALID_VERIFICATION, "incorrect verification json format", report, "{");

        assertThat(error.getKind(), is(ErrorKind.MALFORMED_JSON));
        assertThat(error.getMessage(), is("not valid JSON at line 1, column 2: it ends before it is complete"));
        assertThat(error.getFix(), is(ErrorKind.MALFORMED_JSON.fix()));
    }

    @Test
    public void shouldAnswerInTheFormTheRequestAsksFor() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(notAllowed()).build();

        HttpResponse text = error.toResponse(request(), ErrorForm.TEXT);
        HttpResponse json = error.toResponse(request().withHeader("Accept", "application/json"), ErrorForm.TEXT);
        HttpResponse explicitText = error.toResponse(request().withHeader("Accept", "text/plain"), ErrorForm.JSON);

        assertThat(text.getStatusCode(), is(400));
        assertThat(text.getReasonPhrase(), is("Bad Request"));
        assertThat(text.getFirstHeader("content-type"), is("text/plain; charset=utf-8"));
        assertThat(text.getBodyAsString(), is(error.text()));
        assertThat(json.getFirstHeader("content-type"), is("application/json; charset=utf-8"));
        assertThat(json.getBodyAsString(), is(error.json()));
        assertThat(explicitText.getBodyAsString(), is(error.text()));
    }

    @Test
    public void shouldNegotiateTheFormFromTheAcceptHeader() {
        assertThat(ErrorForm.negotiate(request(), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request(), ErrorForm.JSON), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(null, ErrorForm.JSON), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "*/*"), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "*/*"), ErrorForm.JSON), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json"), ErrorForm.TEXT), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "APPLICATION/JSON; charset=utf-8"), ErrorForm.TEXT), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "text/plain"), ErrorForm.JSON), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "text/*"), ErrorForm.JSON), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json, text/plain;q=0.5"), ErrorForm.TEXT), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json;q=0.2, text/plain;q=0.5"), ErrorForm.JSON), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json, */*;q=0.1"), ErrorForm.TEXT), is(ErrorForm.JSON));
        // equal weight, or a browser's list, leaves the endpoint's own form
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json, text/plain"), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json;q=0"), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/json;q=abc"), ErrorForm.TEXT), is(ErrorForm.TEXT));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "image/png"), ErrorForm.JSON), is(ErrorForm.JSON));
    }

    @Test
    public void shouldReadOnlyTheFirstRangesOfAHugeAcceptHeader() {
        String accept = "image/png, ".repeat(100_000) + "application/json";

        assertThat(ErrorForm.negotiate(request().withHeader("Accept", accept), ErrorForm.TEXT), is(ErrorForm.TEXT));
    }

    @Test
    public void shouldThrowWithoutAStackTraceAndRenderTheMessageOnlyWhenRead() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(notAllowed()).build();

        MockServerErrorException exception = new MockServerErrorException(error);

        assertThat(exception.getStackTrace().length, is(0));
        assertThat(exception, instanceOf(IllegalArgumentException.class));
        assertThat(exception.getMessage(), is(error.text()));
        assertThat(exception.getError(), sameInstance(error));
    }

    @Test
    public void shouldCarryTheEndpointsFormAndRefuseAFaultAsAClientMistake() {
        MockServerError clientMistake = MockServerError.error(ErrorKind.NOT_FOUND, "no expectation with id x").build();

        assertThat(new MockServerErrorException(clientMistake).getEndpointForm(), is(ErrorForm.TEXT));
        assertThat(new MockServerErrorException(clientMistake, ErrorForm.JSON).getEndpointForm(), is(ErrorForm.JSON));
        assertThrows(IllegalStateException.class, () -> new MockServerErrorException(MockServerError.error(ErrorKind.INTERNAL_ERROR, "fault").build()));
        assertThrows(IllegalStateException.class, () -> new MockServerFaultException(clientMistake, null));
    }

    @Test
    public void shouldKeepAFaultsStackTraceAndCause() {
        IllegalStateException cause = new IllegalStateException("internal detail");
        MockServerFaultException fault = new MockServerFaultException(MockServerError.error(ErrorKind.UPSTREAM_FAILED, "the upstream did not answer").build(), cause, ErrorForm.JSON);

        assertThat(fault.getCause(), sameInstance(cause));
        assertThat(fault.getStackTrace().length, greaterThan(0));
        assertThat(fault.getEndpointForm(), is(ErrorForm.JSON));
        assertThat(fault.getError().text(), not(containsString("internal detail")));
    }

    @Test
    public void shouldAddACorrelationIdWithoutChangingTheRest() {
        MockServerError error = MockServerError.error(ErrorKind.INTERNAL_ERROR, "the expectation could not be saved").build();

        MockServerError withId = error.withCorrelationId("abc-123\u001b");

        assertThat(withId.getCorrelationId(), is("abc-123\\u001b"));
        assertThat(withId.getMessage(), is(error.getMessage()));
        assertThat(withId.text(), is(error.text().replace("kind: ", "correlation id: abc-123\\u001b\nkind: ")));
        assertThat(error.getCorrelationId(), is(nullValue()));
    }

    @Test
    public void shouldAddAnEarlierReleasesFieldToTheJsonFormOnly() throws Exception {
        MockServerError error = RequestErrors.notFound("no breakpoint matcher is registered with this id", "$.id", "nope", "list them");
        MockServerError withFields = error.withField("id", "nope\u001b").withField("timestamp", "2027-01-01T00:00:00Z")
            .withField("kind", "OVERRIDDEN").withField("text", "OVERRIDDEN").withField("token", "Bearer " + SECRET).withField("long", "x".repeat(2_000));

        JsonNode json = json(withFields);
        assertThat(json.path("id").asText(), is("nope\\u001b"));
        assertThat(json.path("timestamp").asText(), is("2027-01-01T00:00:00Z"));
        assertThat(json.path("kind").asText(), is("NOT_FOUND"));
        assertThat(json.path("text").asText(), is(error.text()));
        assertThat(json.path("token").asText(), not(containsString(SECRET)));
        assertThat(json.path("long").asText().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(withFields.text(), is(error.text()));
        assertThat(json(error).has("id"), is(false));
        assertThat(json(withFields.withCorrelationId("abc")).path("timestamp").asText(), is("2027-01-01T00:00:00Z"));
    }

    @Test
    public void shouldWordTheKindsFixForOneProblem() {
        MockServerError one = MockServerError.error(ErrorKind.INVALID_EXPECTATION, "incorrect expectation json format").problem(typeProblem()).build();
        MockServerError none = MockServerError.error(ErrorKind.INVALID_VERIFICATION, "incorrect verification json format").build();

        assertThat(one.getFix(), is("correct it and send the expectation again"));
        assertThat(none.getFix(), is("correct it and send the verification again"));
        assertThat(MockServerError.error(ErrorKind.MALFORMED_JSON, "not valid JSON").build().getFix(), is(ErrorKind.MALFORMED_JSON.fix()));
    }

    @Test
    public void shouldNeverLetEscapingTakeAMessagePastItsLimit() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "\u001b".repeat(MockServerError.MAX_MESSAGE_CHARACTERS)).build();

        assertThat(error.getMessage().length(), lessThanOrEqualTo(MockServerError.MAX_MESSAGE_CHARACTERS));
        assertThat(error.getMessage(), not(containsString("\u001b")));
    }

    @Test
    public void shouldAnswerJsonToAPlusJsonType() {
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/problem+json"), ErrorForm.TEXT), is(ErrorForm.JSON));
        assertThat(ErrorForm.negotiate(request().withHeader("Accept", "application/vnd.api+json;q=0.9, text/plain;q=0.5"), ErrorForm.TEXT), is(ErrorForm.JSON));
    }
}
