package org.mockserver.error;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.serialization.ObjectMapperFactory;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.scanner.ScannerException;

import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

public class UnparseableDocumentErrorTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = ObjectMapperFactory.createObjectMapper();
    private static final String WITHHELD = "; the line is not shown because it may hold a credential";

    private static MockServerError refused(ObjectMapper mapper, String document, boolean inline) {
        JsonProcessingException failure = assertThrows(JsonProcessingException.class, () -> mapper.readTree(document));
        return RequestErrors.unparseableDocument("the document could not be loaded", failure, inline ? document : null, null);
    }

    private static String excerpt(String document, int line, int column) {
        return MockServerError.error(ErrorKind.INVALID_REQUEST, "refused").excerpt(document, line, column, null).build().getExcerpt();
    }

    private static DocumentExcerpt.Result result(String document, int line, int column) {
        return DocumentExcerpt.of(document, line, column, Set.of(), new DocumentExcerpt.Work());
    }

    @Test
    public void shouldGiveWhereInTheMessageWhyInTheHintAndTheLineInTheExcerpt() throws Exception {
        MockServerError error = refused(YAML, "asyncapi: 3.0.0\ngarbage: [", true);

        assertThat(error.getMessage(), is("the document could not be loaded: it is not valid JSON or YAML at line 2, column 11"));
        assertThat(error.getProblems().get(0).getHint(), is("while parsing a flow node, expected the node content, but found '<stream end>'; correct the document there and send it again"));
        assertThat(error.getExcerpt(), is("garbage: [\n          ^"));
        assertThat(error.text(), is("the document could not be loaded: it is not valid JSON or YAML at line 2, column 11\n" +
            "  hint: while parsing a flow node, expected the node content, but found '<stream end>'; correct the document there and send it again\n" +
            "excerpt:\n" +
            "    garbage: [\n" +
            "              ^\n" +
            "kind: INVALID_REQUEST\n" +
            "docs: https://www.mock-server.com/mock_server/errors.html#INVALID_REQUEST"));
        JsonNode json = JSON.readTree(error.json());
        assertThat(json.get("excerpt").asText(), is("garbage: [\n          ^"));
        assertThat(json.get("text").asText(), is(error.text()));
    }

    @Test
    public void shouldShowTheLineOfAnOrdinaryBrokenDocument() {
        assertThat(refused(YAML, "garbage: [", true).getExcerpt(), is("garbage: [\n          ^"));
        assertThat(refused(YAML, "asyncapi: 3.0.0\ninfo: {title: orders [", true).getExcerpt(), is("info: {title: orders [\n" + " ".repeat(21) + "^"));
        assertThat(refused(JSON, "{\"asyncapi\": \"3.0.0\", \"info\": {", true).getExcerpt(), is("{\"asyncapi\": \"3.0.0\", \"info\": {\n" + " ".repeat(31) + "^"));
        assertThat(refused(YAML, "asyncapi: 3.0.0\nchannels:\n  orders:\n    address: orders\n    messages: {a: [}\n", true).getExcerpt(),
            is("    messages: {a: [}\n" + " ".repeat(19) + "^"));
    }

    @Test
    public void shouldQuoteTheLastLineWithTextWhenTheDocumentEndsInBlankLines() {
        MockServerError error = refused(YAML, "garbage: [\n\n", true);

        assertThat(error.getMessage(), is("the document could not be loaded: it is not valid JSON or YAML at line 3, column 1"));
        assertThat(error.getExcerpt(), is("garbage: [\n          ^"));
    }

    @Test
    public void shouldExplainJsonInMockServersWords() {
        MockServerError error = refused(JSON, "{\"a\": 1,\n \"b\": hello}", true);

        assertThat(error.getMessage(), is("the document could not be loaded: it is not valid JSON or YAML at line 2, column 7"));
        assertThat(error.getProblems().get(0).getHint(), startsWith("found an unquoted word of 5 characters where a JSON value was expected"));
        assertThat(error.getExcerpt(), is(" \"b\": hello}\n      ^"));
    }

    @Test
    public void shouldQuoteNothingOfADocumentMockServerReadOrFetched() {
        MockServerError error = refused(YAML, "openapi: 3.0.0\ninfo: {title: server-side-only-text [", false);

        assertThat(error.getMessage(), is("the document could not be loaded: it is not valid JSON or YAML at line 2, column 37"));
        assertThat(error.getExcerpt(), nullValue());
        assertThat(error.getProblems().get(0).getHint(), not(containsString(WITHHELD)));
        assertThat(error.text(), not(containsString("server-side-only-text")));
        assertThat(error.json(), not(containsString("server-side-only-text")));
        assertThat(error.json(), not(containsString("excerpt")));
    }

    @Test
    public void shouldKeepThePositionAndExplanationAndSayWhyALineThatMayHoldACredentialIsNotShown() {
        MockServerError error = refused(YAML, "asyncapi: 3.0.0\ninfo: {title: x, password: hunter2-secret [", true);

        assertThat(error.getMessage(), is("the document could not be loaded: it is not valid JSON or YAML at line 2, column 43"));
        assertThat(error.getProblems().get(0).getHint(), is("while parsing a flow mapping, expected ',' or '}', but got [; correct the document there and send it again" + WITHHELD));
        assertThat(error.getExcerpt(), nullValue());
        assertThat(error.text(), not(containsString("hunter2")));
        assertThat(error.json(), not(containsString("hunter2")));
        assertThat(error.json(), not(containsString("\"excerpt\"")));
    }

    @Test
    public void shouldShowNoLineForAnyLeakTheReviewFound() {
        String[][] leaks = {
            // a flow value, the tail of a plain or quoted value
            {"password: [Sup3rS3cretA] }", "1"},
            {"password: {v: s3cretC} ]", "1"},
            {"password: abc,def }", "1"},
            {"password: pa#ss }", "1"},
            {"password: a]b}c", "1"},
            {"password: 'it''s s3cretM' }", "1"},
            // a value continued on the next line, and a complex key
            {"password: first\n  s3cretX }", "2"},
            {"password: \"first\n  s3cretY\" }", "2"},
            {"? password\n: s3cretZ }", "2"},
            // user info in a URL, with and without a scheme
            {"host: \"amqp://app:Sup3rS3cret@rabbit:5672\" }", "1"},
            {"dsn: postgres://admin:s3cretQ@db/x }", "1"},
            {"dsn: admin:s3cretQ@db }", "1"},
            // other spellings of a credential name
            {"Pass-Word: s3cretA }", "1"},
            {"pass_word: s3cretA }", "1"},
            {"PASS.WORD: s3cretA }", "1"},
            {"p\u00e4ssword: s3cretA }", "1"},
            {"\uff50\uff41\uff53\uff53\uff57\uff4f\uff52\uff44: s3cretA }", "1"},
            {"pass\u200bword: s3cretA }", "1"},
            {"pass: s3cretA }", "1"},
            {"{\"\\u0070assword\": \"s3cretA\" }", "1"},
            {"p%61ssword: s3cretA }", "1"},
            {"p%2561ssword: s3cretA }", "1"},
            {"&#112;assword: s3cretA }", "1"},
            {"name: my_api_key_holder }", "1"},
            {"x-api-key: 0123456789 }", "1"},
            // a scheme, and an anchor whose value a credential key can use further on
            {"auth: Basic dXNlcjpwYXNz }", "1"},
            {"header: Bearer abc.def }", "1"},
            {"x: &a s3cret1 }\npassword: *a", "1"},
            // a credential key on a line above the failing one
            {"password:\n" + "  - part\n".repeat(20) + "  - s3cret }", "22"},
        };
        for (String[] leak : leaks) {
            String document = leak[0];
            int line = Integer.parseInt(leak[1]);
            String failing = document.split("\n", -1)[line - 1];
            DocumentExcerpt.Result result = result(document, line, failing.length());
            assertThat(document, result.withheld, is(true));
            assertThat(document, result.text, nullValue());
            assertThat(document, excerpt(document, line, failing.length()), nullValue());
        }
    }

    @Test
    public void shouldLookOnlyABoundedStretchBeforeTheLine() {
        String farAbove = "password: s3cret\n" + "a: b\n".repeat(40) + "c: [ }";

        assertThat(excerpt(farAbove, 42, 6), is("c: [ }\n     ^"));
    }

    @Test
    public void shouldShowNoLineForAFieldNamedByFixtureBodyRedactFields() {
        Configuration configuration = Configuration.configuration().fixtureBodyRedactFields("accountPin");
        String document = "creds: {accountPin: 987654 [";
        JsonProcessingException failure = assertThrows(JsonProcessingException.class, () -> YAML.readTree(document));

        MockServerError error = RequestErrors.unparseableDocument("the document could not be loaded", failure, document, configuration);

        assertThat(error.getExcerpt(), nullValue());
        assertThat(error.getProblems().get(0).getHint(), endsWith(WITHHELD));
        assertThat(error.json(), not(containsString("987654")));
    }

    @Test
    public void shouldQuoteOnlyThePartOfAVeryLongLineAroundTheCaret() {
        MockServerError error = refused(YAML, "k: [" + "a, ".repeat(100) + "}" + " more".repeat(20), true);

        String[] excerpt = error.getExcerpt().split("\n");
        assertThat(excerpt.length, is(2));
        assertThat(excerpt[0], startsWith("... "));
        assertThat(excerpt[0], endsWith(" ..."));
        assertThat(excerpt[0].length(), is(DocumentExcerpt.MAX_LINE_CHARACTERS + 8));
        assertThat(excerpt[1], is(" ".repeat(excerpt[1].length() - 1) + "^"));
        assertThat(excerpt[0].charAt(excerpt[1].length() - 1), is('}'));
    }

    @Test
    public void shouldEscapeAControlCharacterAndKeepTheCaretUnderTheSameText() {
        assertThat(excerpt("a: \u001b[31mred }", 1, 13), is("a: \\u001b[31mred }\n" + " ".repeat(17) + "^"));
    }

    @Test
    public void shouldNotQuoteALineTheErrorsOwnMaskWouldChange() {
        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "refused")
            .mask(text -> text.replace("garbage", "rubbish"))
            .excerpt("garbage: [", 1, 11, null)
            .build();

        assertThat(error.getExcerpt(), nullValue());
    }

    @Test
    public void shouldNotQuoteALineWhenTheCredentialsOfTheErrorCouldNotAllBeFound() {
        ArrayNode tooLarge = JSON.createArrayNode();
        for (int i = 0; i <= 100_000; i++) {
            tooLarge.add(i);
        }

        MockServerError error = MockServerError.error(ErrorKind.INVALID_REQUEST, "refused")
            .credentials(Credentials.in(tooLarge))
            .excerpt("garbage: [", 1, 11, null)
            .build();

        assertThat(error.getExcerpt(), nullValue());
    }

    @Test
    public void shouldGiveNoExcerptForAPositionThatIsNotOnItsLineAndTheLastLineForOnePastTheEnd() {
        assertThat(result("a: b\nc: [", 1, 9), nullValue());
        assertThat(result("a: b", 3, 1).text, is("a: b\n    ^"));
        assertThat(result("a: b\n\nc: d", 2, 1), nullValue());
    }

    @Test
    public void shouldDoBoundedWorkWhateverTheSizeOfTheLine() {
        String unit = "ab\"c: [d] ";
        long[] work = new long[8];
        int size = 1 << 13;
        for (int i = 0; i < work.length; i++, size <<= 1) {
            String line = unit.repeat(size / unit.length());
            DocumentExcerpt.Work counted = new DocumentExcerpt.Work();
            DocumentExcerpt.Result result = DocumentExcerpt.of(line, 1, line.length() / 2, Set.of(), counted);
            assertThat(result, notNullValue());
            work[i] = counted.characters;
        }
        // 8 KB to 1 MB: the work does not grow with the line
        assertThat(size >>> 1, is(1 << 20));
        for (int i = 1; i < work.length; i++) {
            assertThat("work at size " + ((1 << 13) << i), work[i], lessThanOrEqualTo(work[0] + 16));
        }
        assertThat(work[0], lessThan(1_000_000L));
    }

    @Test
    public void shouldDoWorkLinearInThePositionOfTheLine() {
        String lines = "a: \"b\" [c] :d\n";
        long previous = 0;
        int size = 1 << 13;
        for (; size <= 1 << 20; size <<= 1) {
            String document = lines.repeat(size / lines.length()) + "e: [";
            int line = size / lines.length() + 1;
            DocumentExcerpt.Work counted = new DocumentExcerpt.Work();
            assertThat(DocumentExcerpt.of(document, line, 5, Set.of(), counted), notNullValue());
            assertThat("work at size " + size, counted.characters, lessThanOrEqualTo((long) document.length() + 1_000_000));
            if (previous > 0) {
                assertThat("work at size " + size, counted.characters, lessThanOrEqualTo(previous * 2 + 1_000_000));
            }
            previous = counted.characters;
        }
    }

    @Test
    public void shouldBoundTheParsersExplanationAndLeaveOutAPartThatMayNameACredential() {
        Mark mark = new Mark("reader", 0, 0, 0, new int[]{'a'}, 0);
        JsonProcessingException named = new JsonProcessingException("x", (JsonLocation) null,
            new ScannerException("while scanning a simple key", mark, "found unknown escape character password-hunter2", mark)) {
        };
        JsonProcessingException longToken = new JsonProcessingException("x", (JsonLocation) null,
            new ScannerException("while scanning a quoted scalar", mark, "found unknown escape character " + "z".repeat(500), mark)) {
        };

        String namedHint = RequestErrors.unparseableDocument("refused", named, "a", null).getProblems().get(0).getHint();
        String longHint = RequestErrors.unparseableDocument("refused", longToken, "a", null).getProblems().get(0).getHint();

        assertThat(namedHint, is("while scanning a simple key; correct the document there and send it again"));
        assertThat(longHint, startsWith("while scanning a quoted scalar, found unknown escape character zzz"));
        assertThat(longHint.length(), lessThan(300));
    }

    @Test
    public void shouldKeepTheParsersOwnWordsThatOnlyLookLikeACredentialName() {
        MockServerError error = refused(YAML, "a: b\n\tc: d", true);

        assertThat(error.getProblems().get(0).getHint(), containsString("cannot start any token"));
        assertThat(error.getExcerpt(), notNullValue());
    }
}
