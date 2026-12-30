package org.mockserver.fixture;

import org.junit.Test;
import org.mockserver.log.model.LogEntry;
import org.mockserver.mock.Expectation;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.Body;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpSseResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.RequestDefinition;
import org.mockserver.model.StringBody;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.fixture.FixtureRedactor.REDACTED_PLACEHOLDER;
import static org.mockserver.fixture.FixtureRedactor.UNPARSEABLE_BODY_PLACEHOLDER;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpSseResponse.sseResponse;
import static org.mockserver.model.SseEvent.sseEvent;

/**
 * Body-field redaction of bodies whose shape once let a configured field through: a JSON scalar followed by more
 * content, one SSE event's JSON split over several {@code data:} lines, and JSON written inside a string value; and
 * the one parser every reader of {@code fixtureBodyRedactFields} uses.
 */
public class FixtureRedactorParseGapsTest {

    private static final String SECRET = "PARSE-GAPS-TEST-SECRET";

    private final FixtureRedactor redactor = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Arrays.asList("password", "api_key"));

    // --- the fixtureBodyRedactFields parser ---

    @Test
    public void theBodyRedactFieldsParserTrimsEntriesAndDropsEmptyOnes() {
        assertThat(FixtureRedactor.parseBodyRedactFields(null), is(empty()));
        assertThat(FixtureRedactor.parseBodyRedactFields(""), is(empty()));
        assertThat(FixtureRedactor.parseBodyRedactFields(" , ,"), is(empty()));
        assertThat(FixtureRedactor.parseBodyRedactFields(",password, token ,, ,api_key "), contains("password", "token", "api_key"));
    }

    @Test
    public void theEventLogRedactorMasksAFieldWrittenAfterASpaceAndIgnoresAnEmptyEntry() {
        FixtureRedactor eventLogRedactor = LogEntry.eventLogRedactor(configuration().redactSecretsInLog(true).fixtureBodyRedactFields("password, , token"));

        HttpRequest redacted = (HttpRequest) eventLogRedactor.redactRequestDefinition(
            request("/api").withBody("{\"token\":\"" + SECRET + "\",\"user\":\"bob\"}"));
        assertThat(redacted.getBodyAsString(), is("{\"token\":\"" + REDACTED_PLACEHOLDER + "\",\"user\":\"bob\"}"));

        // a blank field name would match any text with a space, so plain text that names no field is kept
        StringBody plainText = StringBody.exact("hello world");
        RequestDefinition plain = eventLogRedactor.redactRequestDefinition(request("/api").withBody(plainText));
        assertThat(((HttpRequest) plain).getBody(), sameInstance(plainText));
    }

    @Test
    public void aBlankFieldNamePassedToTheConstructorIsIgnored() {
        FixtureRedactor withBlank = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Arrays.asList(" password ", "", "  "));
        StringBody plainText = StringBody.exact("not json at all");

        assertThat(redactedRequestBody(withBlank, plainText), sameInstance(plainText));
        assertThat(String.valueOf(redactedRequestBody(withBlank, StringBody.exact("{\"password\":\"" + SECRET + "\"}")).getValue()),
            is("{\"password\":\"" + REDACTED_PLACEHOLDER + "\"}"));
    }

    // --- a JSON scalar followed by more content ---

    @Test
    public void aScalarFollowedByAConfiguredFieldIsReplacedWhole() {
        for (String text : Arrays.asList(
            "42 {\"api_key\":\"" + SECRET + "\"}",
            "\"hi\" {\"api_key\":\"" + SECRET + "\"}",
            "true api_key=" + SECRET,
            "null\n{\"password\":\"" + SECRET + "\"}",
            "\"the password is " + SECRET + "\""
        )) {
            Body<?> redacted = redactedRequestBody(redactor, StringBody.exact(text));
            assertThat(text, String.valueOf(redacted.getValue()), is(UNPARSEABLE_BODY_PLACEHOLDER));
            assertThat(text, bodyText(redactedResponseBody(StringBody.exact(text))), not(containsString(SECRET)));
        }
    }

    @Test
    public void aScalarFollowedByAConfiguredFieldInABinaryJsonBodyIsReplaced() {
        BinaryBody body = BinaryBody.binary(("42 {\"api_key\":\"" + SECRET + "\"}").getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON);

        Body<?> redacted = redactedRequestBody(redactor, body);

        assertThat(new String(redacted.getRawBytes(), StandardCharsets.UTF_8), is(UNPARSEABLE_BODY_PLACEHOLDER));
    }

    @Test
    public void aScalarFollowedBySseEventsHasTheEventsRedacted() {
        String text = "42\ndata: {\"api_key\":\"" + SECRET + "\"}\n\n";

        Body<?> redacted = redactedResponseBody(StringBody.exact(text));

        assertThat(bodyText(redacted), is("42\ndata: {\"api_key\":\"" + REDACTED_PLACEHOLDER + "\"}\n\n"));
    }

    // --- SSE JSON split over several data: lines ---

    @Test
    public void oneEventsJsonSplitOverDataLinesIsRedactedAsTheClientReadsIt() {
        String text = "event: delta\r\nid: 7\r\ndata: {\"api_key\":\r\ndata: \"" + SECRET + "\", \"text\": \"hi\"}\r\n\r\ndata: [DONE]\r\n\r\n";

        Body<?> redacted = redactedResponseBody(StringBody.exact(text));

        assertThat(bodyText(redacted), is("event: delta\r\nid: 7\r\ndata: {\"api_key\":\"" + REDACTED_PLACEHOLDER + "\",\"text\":\"hi\"}\r\n\r\ndata: [DONE]\r\n\r\n"));
    }

    @Test
    public void anUnparseableEventSplitOverDataLinesIsReplacedWhole() {
        for (String text : Arrays.asList(
            "data: {\"api_key\":\ndata: \"" + SECRET + "\",\n\ndata: [DONE]\n\n",
            "data: {\"api_\ndata: key\":\"" + SECRET + "\"}\n\ndata: [DONE]\n\n",
            "data: 42\ndata: {\"api_key\":\"" + SECRET + "\"}\n\ndata: [DONE]\n\n"
        )) {
            String redacted = bodyText(redactedResponseBody(StringBody.exact(text)));

            assertThat(text, redacted, is("data: " + UNPARSEABLE_BODY_PLACEHOLDER + "\n\ndata: [DONE]\n\n"));
        }
    }

    @Test
    public void dataLinesThatAreEachAJsonDocumentAreRedactedLineByLine() {
        String text = "data: {\"a\":1}\ndata: {\"api_key\":\"" + SECRET + "\"}\n\n";

        Body<?> redacted = redactedResponseBody(StringBody.exact(text));

        assertThat(bodyText(redacted), is("data: {\"a\":1}\ndata: {\"api_key\":\"" + REDACTED_PLACEHOLDER + "\"}\n\n"));
    }

    @Test
    public void aLineThatIsNotAnSseFieldAndNamesAConfiguredFieldIsReplaced() {
        String text = "data: hi\n{\"api_key\":\"" + SECRET + "\"}\n: api_key=" + SECRET + "\nevent: done\n\n";

        Body<?> redacted = redactedResponseBody(StringBody.exact(text));

        assertThat(bodyText(redacted), is("data: hi\n" + UNPARSEABLE_BODY_PLACEHOLDER + "\n: " + UNPARSEABLE_BODY_PLACEHOLDER + "\nevent: done\n\n"));
    }

    @Test
    public void sseEventDataWithAFieldNameSplitOverLinesIsReplaced() {
        HttpSseResponse sse = sseResponse().withEvents(Arrays.asList(
            sseEvent().withData("{\"api_\nkey\":\"" + SECRET + "\"}"),
            sseEvent().withData("{\"api_key\":\n\"" + SECRET + "\"}"),
            sseEvent().withData("line one\nline two")
        ));

        HttpSseResponse redacted = redactor.redact(new Expectation[]{
            new Expectation(request("/stream")).thenRespondWithSse(sse)
        })[0].getHttpSseResponse();

        assertThat(redacted.getEvents().get(0).getData(), is(UNPARSEABLE_BODY_PLACEHOLDER));
        assertThat(redacted.getEvents().get(1).getData(), is("{\"api_key\":\"" + REDACTED_PLACEHOLDER + "\"}"));
        assertThat(redacted.getEvents().get(2).getData(), is("line one\nline two"));
    }

    @Test
    public void theValueOfAFieldSplitOverDataLinesIsFoundForScrubbing() {
        HttpResponse sse = response().withBody("data: {\"api_key\":\ndata: \"" + SECRET + "\"}\n\n");

        List<String> values = redactor.sensitiveValues(new RequestDefinition[0], sse);

        assertThat(values, hasItem(SECRET));
    }

    // --- JSON nested inside a string value ---

    @Test
    public void aConfiguredFieldInJsonWrittenInsideAStringValueIsRedacted() {
        String text = "{\"tool\":{\"arguments\":\"{\\\"api_key\\\":\\\"" + SECRET + "\\\",\\\"q\\\":\\\"x\\\"}\"}}";

        Body<?> redacted = redactedRequestBody(redactor, StringBody.exact(text));

        assertThat(String.valueOf(redacted.getValue()), is("{\"tool\":{\"arguments\":\"{\\\"api_key\\\":\\\"" + REDACTED_PLACEHOLDER + "\\\",\\\"q\\\":\\\"x\\\"}\"}}"));
    }

    @Test
    public void aConfiguredFieldInJsonInsideAnArrayElementADoublyEncodedStringOrATopLevelStringIsRedacted() {
        for (String text : Arrays.asList(
            "[\"{\\\"password\\\":\\\"" + SECRET + "\\\"}\"]",
            "{\"a\":\"\\\"{\\\\\\\"password\\\\\\\":\\\\\\\"" + SECRET + "\\\\\\\"}\\\"\"}",
            "\"{\\\"password\\\":\\\"" + SECRET + "\\\"}\"",
            "data: {\"choices\":[{\"delta\":{\"function\":{\"arguments\":\"{\\\"password\\\":\\\"" + SECRET + "\\\"}\"}}}]}\n\n"
        )) {
            String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

            assertThat(text, redacted, not(containsString(SECRET)));
            assertThat(text, redacted, containsString(REDACTED_PLACEHOLDER));
        }
    }

    @Test
    public void aBrokenJsonObjectInsideAStringValueThatNamesAConfiguredFieldIsReplaced() {
        String text = "{\"a\":\"{\\\"password\\\":\\\"" + SECRET + "\\\"\",\"b\":\"kept\"}";

        Body<?> redacted = redactedRequestBody(redactor, StringBody.exact(text));

        assertThat(String.valueOf(redacted.getValue()), is("{\"a\":\"" + UNPARSEABLE_BODY_PLACEHOLDER + "\",\"b\":\"kept\"}"));
    }

    @Test
    public void jsonNestedInsideStringsDeeperThanTheLimitIsReplacedRatherThanParsed() {
        String inner = "{\"password\":\"" + SECRET + "\"}";
        for (int level = 0; level <= FixtureRedactor.MAX_EMBEDDED_JSON_DEPTH; level++) {
            inner = "{\"wrapped\":" + jsonString(inner) + "}";
        }

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(inner)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(UNPARSEABLE_BODY_PLACEHOLDER));
    }

    @Test
    public void jsonNestedInsideStringsWithinTheLimitIsRedactedNotReplaced() {
        String inner = "{\"password\":\"" + SECRET + "\"}";
        for (int level = 1; level < FixtureRedactor.MAX_EMBEDDED_JSON_DEPTH; level++) {
            inner = "{\"wrapped\":" + jsonString(inner) + "}";
        }
        String text = "{\"wrapped\":" + jsonString(inner) + "}";

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(REDACTED_PLACEHOLDER));
        assertThat(redacted, not(containsString(UNPARSEABLE_BODY_PLACEHOLDER)));
    }

    @Test
    public void theValueOfAFieldInJsonInsideAStringValueIsFoundForScrubbing() {
        HttpRequest request = request("/api").withBody("{\"arguments\":\"{\\\"api_key\\\":\\\"" + SECRET + "\\\"}\"}");

        List<String> values = redactor.sensitiveValues(new RequestDefinition[]{request}, null);

        assertThat(values, hasItem(SECRET));
    }

    // --- bodies with nothing to redact are kept byte for byte ---

    @Test
    public void textBodiesOfEachShapeWithNothingToRedactAreKeptAsWritten() {
        for (String text : Arrays.asList(
            "42 and some more text",
            "\"quoted\" then prose",
            "data: {\"delta\":\ndata:  \"hi\" }\n\ndata: [DONE]\n\n",
            "data: line one\r\ndata: line two\r\n\r\n",
            "{ \"arguments\" : \"{\\\"q\\\" : \\\"x\\\"}\", \"note\" : \"\\\"quoted\\\" password reset\" }",
            "[ \"{ broken\", \"[1, 2]\", \"\\\"nested \\\\\\\"string\\\\\\\"\\\"\" ]"
        )) {
            StringBody body = StringBody.exact(text);
            assertThat(text, redactedRequestBody(redactor, body), sameInstance(body));
            assertThat(text, redactedResponseBody(body), sameInstance(body));
        }
    }

    @Test
    public void aStringValueThatStartsLikeJsonAndGoesOnIsNeverCutShort() {
        for (String text : Arrays.asList(
            "{\"content\":\"[1] Paris is the capital — source\"}",
            "{\"content\":\"{} café\"}",
            "{\"content\":\"[1] “Smith et al.” — 2024, p. 3…\"}",
            "{\"content\":\"[2]: siehe „Quelle“ – S. 4\"}",
            "{\"content\":\"[3] « Le Monde » · 12 mai\"}",
            "{\"content\":\"\\\"quoted\\\" — 引用 [4]\"}",
            "[\"{\\\"a\\\":1} — trailing note\", \"[1] \\\\ path\"]",
            "data: {\"delta\":{\"content\":\"[1] Paris — source\"}}\n\n"
        )) {
            StringBody body = StringBody.exact(text);
            assertThat(text, redactedRequestBody(redactor, body), sameInstance(body));
            assertThat(text, redactedResponseBody(body), sameInstance(body));
        }
    }

    @Test
    public void aStringValueReadableOnlyLenientlyThatNamesAConfiguredFieldIsReplacedNotCut() {
        String text = "{\"content\":\"{\\\"api_key\\\":\\\"" + SECRET + "\\\"} — note\",\"b\":\"kept\"}";

        Body<?> redacted = redactedRequestBody(redactor, StringBody.exact(text));

        assertThat(String.valueOf(redacted.getValue()), is("{\"content\":\"" + UNPARSEABLE_BODY_PLACEHOLDER + "\",\"b\":\"kept\"}"));
    }

    @Test
    public void aHarImportKeepsAStringValueThatStartsLikeJsonAsWritten() {
        String responseJson = "{\"content\":\"[1] Paris is the capital — source\"}";
        String har = "{\"log\":{\"version\":\"1.2\",\"entries\":[{"
            + "\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/cite\",\"headers\":[]},"
            + "\"response\":{\"status\":200,\"headers\":[],\"content\":{\"mimeType\":\"application/json\",\"text\":"
            + jsonString(responseJson) + "}}}]}}";

        List<Expectation> imported = new org.mockserver.imports.HarImporter().importExpectations(har);

        assertThat(imported.get(0).getHttpResponse().getBodyAsString(), is(responseJson));
    }

    @Test
    public void jsonNestedDeeperThanTheLimitThatNamesNoFieldIsKept() {
        String inner = "{\"note\":\"café\"}";
        for (int level = 0; level <= FixtureRedactor.MAX_EMBEDDED_JSON_DEPTH; level++) {
            inner = "{\"wrapped\":" + jsonString(inner) + "}";
        }
        StringBody body = StringBody.exact(inner);

        assertThat(redactedRequestBody(redactor, body), sameInstance(body));
    }

    // --- one test per rule whose removal would reopen a leak ---

    @Test
    public void aKeyWithALineBreakWrittenInsideItIsStillAConfiguredField() {
        String text = "{\"api_\nkey\":\"" + SECRET + "\",\"user\":\"bob\"}";

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(REDACTED_PLACEHOLDER));
    }

    @Test
    public void plainTextNamingAFieldThroughAUnicodeEscapeIsReplaced() {
        Body<?> redacted = redactedRequestBody(redactor, StringBody.exact("api\\u005fkey=" + SECRET));

        assertThat(String.valueOf(redacted.getValue()), is(UNPARSEABLE_BODY_PLACEHOLDER));
    }

    @Test
    public void anEscapedKeyInJsonInsideAStringValueIsRedacted() {
        String text = "{\"arguments\":\"{\\\"api\\\\u005fkey\\\":\\\"" + SECRET + "\\\"}\"}";

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(REDACTED_PLACEHOLDER));
    }

    @Test
    public void anEmbeddedKeyWrittenWithABackslashEscapeOtherThanUnicodeIsRedacted() {
        // the embedded key is api\_key, which a reader accepting any escaped character reads as api_key
        String text = "{\"arguments\":\"{\\\"api\\\\_key\\\":\\\"" + SECRET + "\\\"}\"}";

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(REDACTED_PLACEHOLDER));
    }

    @Test
    public void anEmbeddedKeyWithANonAsciiCharacterThatCaseFoldsToAConfiguredFieldIsRedacted() {
        // a long s (U+017F) case-folds to s, so the key spelled with two of them is the configured field password
        String text = "{\"arguments\":\"{\\\"pa\u017f\u017fword\\\":\\\"" + SECRET + "\\\"}\"}";

        String redacted = bodyText(redactedRequestBody(redactor, StringBody.exact(text)));

        assertThat(redacted, not(containsString(SECRET)));
        assertThat(redacted, containsString(REDACTED_PLACEHOLDER));
    }

    @Test
    public void proseInAStringThatOpensLikeJsonAndMentionsAFieldWithoutAKeyIsKept() {
        FixtureRedactor withToken = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Arrays.asList("password", "api_key", "token"));
        for (String text : Arrays.asList(
            "{\"content\":\"[1] … 4096 token limit …\"}",
            "{\"content\":\"[password reset guide](https://example.com/password-reset) — see “Accounts”\"}",
            "{\"content\":\"[note] the token is: rotated\"}",
            "{\"content\":\"{see api_key docs} and more\"}",
            "{\"content\":\"[docs](https://example.com/token/refresh)\"}",
            "{\"content\":\"[1] see docs/token/refresh\"}",
            "{\"content\":\"[1] the token / key pair\"}"
        )) {
            StringBody body = StringBody.exact(text);
            assertThat(text, redactedRequestBody(withToken, body), sameInstance(body));
        }
    }

    // --- a string value that opens like JSON but is not one complete document, naming a field as a key ---

    @Test
    public void aCutShortStringWithACommentAfterAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"password\"/*c*/:\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithALineCommentAfterAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"password\"//c\n:\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringHoldingStringifiedJsonWithAnEscapedTabBeforeTheColonIsReplaced() {
        assertCutShortStringValueIsReplaced("{\\\"password\\\"\\t:\\\"" + SECRET + "\\\"");
    }

    @Test
    public void aCutShortStringHoldingStringifiedJsonWithAnEscapedLineBreakBeforeTheColonIsReplaced() {
        assertCutShortStringValueIsReplaced("{\\\"password\\\"\\n:\\\"" + SECRET + "\\\"");
    }

    @Test
    public void aCutShortStringWithAnEscapedLineBreakBeforeAnUnquotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\\npassword:" + SECRET);
    }

    @Test
    public void aCutShortStringWithAKeyWrittenWithABackslashEscapeIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"api\\_key\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithALineBreakInsideTheKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"api_\nkey\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithAKeyThatCaseFoldsToAConfiguredFieldIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"pa\u017f\u017fword\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithADoublyEscapedUnicodeKeyInANestedLayerIsReplaced() {
        String nested = "{\"api\\u005fkey\":\"" + SECRET + "\"}";
        assertCutShortStringValueIsReplaced("{\"a\":" + jsonString(nested));
    }

    @Test
    public void aCutShortStringWithAYamlCommentAfterAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"password\"#c\n:\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithAnEscapedLineBreakInsideAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"api_\\nkey\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithAnEscapedCarriageReturnAndLineFeedInsideAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"pass\\r\\nword\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithALineFeedAfterTheLastLetterOfAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"api_key\n\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithAnEscapedLineFeedAfterTheLastLetterOfAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"api_key\\n\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithACarriageReturnAfterTheLastLetterOfAQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{\"password\r\":\"" + SECRET + "\"");
    }

    @Test
    public void aCutShortStringWithALineFeedAfterTheLastLetterOfASingleQuotedKeyIsReplaced() {
        assertCutShortStringValueIsReplaced("{'password\n':'" + SECRET + "'");
    }

    private void assertCutShortStringValueIsReplaced(String value) {
        String text = "{\"v\":" + jsonString(value) + "}";

        Body<?> redacted = redactedRequestBody(redactor, StringBody.exact(text));

        assertThat(value, String.valueOf(redacted.getValue()), is("{\"v\":\"" + UNPARSEABLE_BODY_PLACEHOLDER + "\"}"));
    }

    @Test
    public void anEventOrIdLineHoldingAConfiguredFieldAsAJsonKeyHasItsValueReplaced() {
        String text = "event: token_count\nid: {\"api_key\":\"" + SECRET + "\"}\ndata: hi\n\nevent: {\"password\" : \"" + SECRET + "\"}\r\ndata: hi\r\n\r\n";

        String redacted = bodyText(redactedResponseBody(StringBody.exact(text)));

        assertThat(redacted, is("event: token_count\nid: " + UNPARSEABLE_BODY_PLACEHOLDER + "\ndata: hi\n\nevent: " + UNPARSEABLE_BODY_PLACEHOLDER + "\r\ndata: hi\r\n\r\n"));
    }

    @Test
    public void aNonTextBinaryBodyWithNothingToRedactIsKeptByteForByte() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R', (byte) 0xFF, (byte) 0xFE, '{', '"'};
        BinaryBody image = BinaryBody.binary(png.clone(), MediaType.parse("image/png"));
        // names a configured field in a value, so it is parsed, but has no such key, even in its embedded JSON
        byte[] jsonBytes = "{ \"note\" : \"password optional\", \"arguments\" : \"{\\\"q\\\" : \\\"x\\\"}\" }".getBytes(StandardCharsets.UTF_8);
        BinaryBody json = BinaryBody.binary(jsonBytes.clone(), MediaType.APPLICATION_JSON);

        Body<?> redactedImage = redactedRequestBody(redactor, image);
        Body<?> redactedJson = redactedRequestBody(redactor, json);

        assertThat(redactedImage, sameInstance(image));
        assertThat(redactedImage.getRawBytes(), is(png));
        assertThat(redactedJson, sameInstance(json));
        assertThat(redactedJson.getRawBytes(), is(jsonBytes));
    }

    @Test
    public void aRedactorWithNoBodyFieldsLeavesEveryShapeAlone() {
        FixtureRedactor noFields = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Collections.emptyList());
        StringBody body = StringBody.exact("42 {\"api_key\":\"" + SECRET + "\"}");

        assertThat(redactedRequestBody(noFields, body), sameInstance(body));
    }

    private static String jsonString(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static Body<?> redactedRequestBody(FixtureRedactor redactor, Body<?> body) {
        HttpRequest source = request("/api").withMethod("POST").withBody(body);
        return ((HttpRequest) redactor.redactRequestDefinition(source)).getBody();
    }

    private Body<?> redactedResponseBody(Body<?> body) {
        HttpResponse source = response().withBody((org.mockserver.model.BodyWithContentType<?>) body);
        return redactor.redactResponseObject(source).getBody();
    }

    private static String bodyText(Body<?> body) {
        if (body instanceof BinaryBody) {
            return new String(body.getRawBytes(), StandardCharsets.UTF_8);
        }
        return body == null ? "" : String.valueOf(body.getValue());
    }
}
