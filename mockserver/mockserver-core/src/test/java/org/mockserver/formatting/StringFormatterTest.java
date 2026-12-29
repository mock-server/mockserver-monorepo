package org.mockserver.formatting;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.hamcrest.core.Is.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockserver.character.Character.NEW_LINE;
import org.mockserver.mock.Expectation;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.formatting.StringFormatter.formatBytes;
import static org.mockserver.formatting.StringFormatter.formatCompactLogMessage;
import static org.mockserver.formatting.StringFormatter.hexDumpForLog;
import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;
import static org.mockserver.formatting.StringFormatter.toCompactString;
import static org.mockserver.formatting.StringFormatter.utf8ForLog;
import static org.mockserver.model.HttpForward.forward;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * @author jamesdbloom
 */
public class StringFormatterTest {

    @Test
    public void shouldFormatLogMessageWithMultipleParameters() {
        // when
        String logMessage = StringFormatter.formatLogMessage("returning response:{}for request:{}for action:{}", response("response_body"), request("request_path"), forward());

        // then
        assertThat(logMessage, is(
            "returning response:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"statusCode\" : 200," + NEW_LINE +
                "    \"reasonPhrase\" : \"OK\"," + NEW_LINE +
                "    \"body\" : \"response_body\"" + NEW_LINE +
                "  }" + NEW_LINE +
                NEW_LINE +
                " for request:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"path\" : \"request_path\"" + NEW_LINE +
                "  }" + NEW_LINE +
                NEW_LINE +
                " for action:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"port\" : 80," + NEW_LINE +
                "    \"scheme\" : \"HTTP\"" + NEW_LINE +
                "  }" + NEW_LINE
        ));
    }

    @Test
    public void shouldFormatLogMessageWithMultipleParametersWithIndent() {
        // when
        String logMessage = StringFormatter.formatLogMessage(2, "returning response:{}for request:{}for action:{}", response("response_body"), request("request_path"), forward());

        // then
        assertThat(logMessage, is("    returning response:" + NEW_LINE +
            NEW_LINE +
            "      {" + NEW_LINE +
            "        \"statusCode\" : 200," + NEW_LINE +
            "        \"reasonPhrase\" : \"OK\"," + NEW_LINE +
            "        \"body\" : \"response_body\"" + NEW_LINE +
            "      }" + NEW_LINE +
            NEW_LINE +
            "     for request:" + NEW_LINE +
            NEW_LINE +
            "      {" + NEW_LINE +
            "        \"path\" : \"request_path\"" + NEW_LINE +
            "      }" + NEW_LINE +
            NEW_LINE +
            "     for action:" + NEW_LINE +
            NEW_LINE +
            "      {" + NEW_LINE +
            "        \"port\" : 80," + NEW_LINE +
            "        \"scheme\" : \"HTTP\"" + NEW_LINE +
            "      }" + NEW_LINE));
    }

    @Test
    public void shouldFormatLogMessageWithASingleParameter() {
        // when
        String logMessage = StringFormatter.formatLogMessage("returning response:{}", response("response_body"));

        // then
        assertThat(logMessage, is(
            "returning response:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"statusCode\" : 200," + NEW_LINE +
                "    \"reasonPhrase\" : \"OK\"," + NEW_LINE +
                "    \"body\" : \"response_body\"" + NEW_LINE +
                "  }" + NEW_LINE
        ));
    }

    @Test
    public void shouldFormatLogMessageWithASingleParameterWithIndent() {
        // when
        String logMessage = StringFormatter.formatLogMessage(1, "returning response:{}", response("response_body"));

        // then
        assertThat(logMessage, is(
            "  returning response:" + NEW_LINE +
                NEW_LINE +
                "    {" + NEW_LINE +
                "      \"statusCode\" : 200," + NEW_LINE +
                "      \"reasonPhrase\" : \"OK\"," + NEW_LINE +
                "      \"body\" : \"response_body\"" + NEW_LINE +
                "    }" + NEW_LINE
        ));
    }

    @Test
    public void shouldIgnoreExtraParameters() {
        // when
        String logMessage = StringFormatter.formatLogMessage("returning response:{}", response("response_body"), request("request_path"), forward());

        // then
        assertThat(logMessage, is(
            "returning response:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"statusCode\" : 200," + NEW_LINE +
                "    \"reasonPhrase\" : \"OK\"," + NEW_LINE +
                "    \"body\" : \"response_body\"" + NEW_LINE +
                "  }" + NEW_LINE
        ));
    }

    @Test
    public void shouldIgnoreTooFewParameters() {
        // when
        String logMessage = StringFormatter.formatLogMessage("returning response:{}for request:{}for action:{}", response("response_body"));

        // then
        assertThat(logMessage, is(
            "returning response:" + NEW_LINE +
                NEW_LINE +
                "  {" + NEW_LINE +
                "    \"statusCode\" : 200," + NEW_LINE +
                "    \"reasonPhrase\" : \"OK\"," + NEW_LINE +
                "    \"body\" : \"response_body\"" + NEW_LINE +
                "  }" + NEW_LINE +
                NEW_LINE +
                " for request:" + NEW_LINE +
                " for action:"
        ));
    }


    @Test
    public void shouldFormatCompactLogMessageWithMultipleParameters() {
        // when
        String logMessage = formatCompactLogMessage(
            "returning response:{}for request:{}for action:{}",
            response("response_body").withStatusCode(200),
            request("request_path").withMethod("GET"),
            response("response_body").withStatusCode(200)
        );

        // then
        assertThat(logMessage, is("returning response: 200 for request: GET request_path for action: 200"));
    }

    @Test
    public void shouldFormatCompactLogMessageWithStringArguments() {
        // when
        String logMessage = formatCompactLogMessage(
            "some message with{}and{}",
            "value1",
            "value2"
        );

        // then
        assertThat(logMessage, is("some message with value1 and value2"));
    }

    @Test
    public void shouldFormatCompactLogMessageWithExpectation() {
        // when
        Expectation expectation = new Expectation(request("test")).withId("test-id");
        String logMessage = formatCompactLogMessage(
            "matched expectation:{}",
            expectation
        );

        // then
        assertThat(logMessage, is("matched expectation: test-id"));
    }

    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    public void shouldNotSplitAnEmojiThatStraddlesTheCompactCut() {
        String value = "a".repeat(116) + EMOJI + "b".repeat(10);

        String compact = toCompactString(value);

        assertThat(compact, is("a".repeat(116) + "..."));
        assertThat(Character.isHighSurrogate(compact.charAt(115)), is(false));
    }

    @Test
    public void shouldKeepAnEmojiThatEndsJustBeforeTheCompactCut() {
        String value = "a".repeat(115) + EMOJI + "b".repeat(10);

        assertThat(toCompactString(value), is("a".repeat(115) + EMOJI + "..."));
    }

    @Test
    public void shouldDropAnEmojiThatStartsJustAfterTheCompactCut() {
        String value = "a".repeat(117) + EMOJI + "b".repeat(10);

        assertThat(toCompactString(value), is("a".repeat(117) + "..."));
    }

    @Test
    public void shouldCutLongAsciiCompactValueAsBefore() {
        assertThat(toCompactString("a".repeat(125)), is("a".repeat(117) + "..."));
        assertThat(toCompactString("a".repeat(120)), is("a".repeat(120)));
    }

    @Test
    public void shouldTakePrefixWithoutSplittingSurrogatePair() {
        assertThat(prefixWithoutSplittingSurrogatePair("ab" + EMOJI + "c", 3), is("ab"));
        assertThat(prefixWithoutSplittingSurrogatePair("ab" + EMOJI + "c", 4), is("ab" + EMOJI));
        assertThat(prefixWithoutSplittingSurrogatePair("abcdef", 3), is("abc"));
        assertThat(prefixWithoutSplittingSurrogatePair("abc", 3), is("abc"));
        assertThat(prefixWithoutSplittingSurrogatePair(EMOJI, 1), is(""));
        assertThat(prefixWithoutSplittingSurrogatePair("abc", 0), is(""));
    }

    @Test
    public void shouldFormatCompactLogMessageWithNoArguments() {
        // when
        String logMessage = formatCompactLogMessage("started on port: 1080");

        // then
        assertThat(logMessage, is("started on port: 1080"));
    }

    @Test
    public void shouldFormatCompactLogMessageWithForward() {
        // when
        String logMessage = formatCompactLogMessage(
            "returning response:{}for request:{}for action:{}",
            response("response_body").withStatusCode(200),
            request("request_path").withMethod("POST"),
            forward()
        );

        // then
        assertThat(logMessage, is("returning response: 200 for request: POST request_path for action: forward"));
    }

    // ---- compactLogFormat keeps every value on one line ----

    @Test
    public void shouldJoinALoneCarriageReturnInACompactValue() {
        assertCompactAndFullForms("path\r2026-01-01 INFO forged", "path 2026-01-01 INFO forged");
    }

    @Test
    public void shouldJoinACarriageReturnLineFeedInACompactValue() {
        assertCompactAndFullForms("path \r\n 2026-01-01 INFO forged", "path 2026-01-01 INFO forged");
    }

    @Test
    public void shouldJoinANextLineCharacterInACompactValue() {
        assertCompactAndFullForms("path\u00852026-01-01 INFO forged", "path 2026-01-01 INFO forged");
    }

    @Test
    public void shouldJoinALineSeparatorInACompactValue() {
        assertCompactAndFullForms("path\u20282026-01-01 INFO forged", "path 2026-01-01 INFO forged");
    }

    @Test
    public void shouldJoinAParagraphSeparatorInACompactValue() {
        assertCompactAndFullForms("path\u20292026-01-01 INFO forged", "path 2026-01-01 INFO forged");
    }

    @Test
    public void shouldEscapeAnEscapeCharacterInACompactValue() {
        assertCompactAndFullForms("path\u001b[2J\u001b[31mred", "path\\u001b[2J\\u001b[31mred");
    }

    @Test
    public void shouldEscapeAC1ControlInACompactValue() {
        assertCompactAndFullForms("path\u009b2Jred", "path\\u009b2Jred");
    }

    @Test
    public void shouldEscapeABidiControlInACompactValue() {
        assertCompactAndFullForms("invoice\u202Efdp.exe", "invoice\\u202efdp.exe");
        assertCompactAndFullForms("a\u2066b\u2069c", "a\\u2066b\\u2069c");
    }

    @Test
    public void shouldEscapeTabAndOtherWhitespaceControlsOnlyOutsideALineBreak() {
        assertThat(toCompactString("a\tb\u000bc\fd"), is("a\\tb\\u000bc\\u000cd"));
        assertThat(toCompactString("a \t\u000b\f\n\t b"), is("a b"));
    }

    @Test
    public void shouldJoinEveryRunOfLineBreaksIntoOneSpace() {
        assertThat(toCompactString("  {\n  \"a\" : 1,\r\n\u2028  \"b\" : 2\u0085}\n  "), is("{ \"a\" : 1, \"b\" : 2 }"));
        assertThat(toCompactString("\u2028leading and trailing\u2029"), is("leading and trailing"));
    }

    @Test
    public void shouldJoinAndEscapeTheRequestPathAndExpectationIdInTheCompactForm() {
        assertThat(toCompactString(request("/a\rforged\u001b[0m").withMethod("GET")), is("GET /a forged\\u001b[0m"));
        assertThat(toCompactString(new Expectation(request("x")).withId("id\u2028forged")), is("id forged"));
    }

    @Test
    public void shouldLeaveNoTrailingSpaceWhenARequestPathEndsInALineBreak() {
        assertThat(toCompactString(request("/a\r\n").withMethod("GET")), is("GET /a"));
        assertThat(toCompactString(request("/a\u2028")), is("/a"));
    }

    @Test
    public void shouldTrimTheCompactExpectationId() {
        assertThat(toCompactString(new Expectation(request("x")).withId(" id\u2028")), is("id"));
    }

    @Test
    public void shouldCutBeforeAnEscapeThatStraddlesTheCompactCut() {
        assertThat(toCompactString("a".repeat(115) + "\u001b" + "b".repeat(10)), is("a".repeat(115) + "..."));
        assertThat(toCompactString("a".repeat(116) + "\t" + "b".repeat(10)), is("a".repeat(116) + "..."));
        assertThat(toCompactString("a".repeat(111) + "\u001b" + "b".repeat(10)), is("a".repeat(111) + "\\u001b..."));
        // after a joined line break at the start the cut moves with the text
        assertThat(toCompactString("\u2028" + "a".repeat(115) + "\u001b" + "b".repeat(10)), is("a".repeat(115) + "..."));
    }

    @Test
    public void shouldCutALiteralBackslashUInPrintableTextAsBefore() {
        assertThat(toCompactString("a".repeat(115) + "\\u001b" + "b".repeat(10)), is("a".repeat(115) + "\\u..."));
    }

    @Test
    public void shouldCutALargeValueToTheSameStartAsTheWholeValueWouldGive() {
        String start = "a\u009b".repeat(10) + " \r\n " + "b\tc".repeat(5);
        String compactStart = "a\\u009b".repeat(10) + " " + "b\\tc".repeat(5);

        assertThat(toCompactString(start + "\u009b".repeat(1_000_000) + "\n"), is(compactStart + "\\u009b".repeat(4) + "..."));
        assertThat(toCompactString(start + " ".repeat(1_000_000) + "end"), is(compactStart + " ".repeat(26) + "..."));
        assertThat(toCompactString("x".repeat(1_000_000) + "\n"), is("x".repeat(117) + "..."));
        assertThat(toCompactString("x" + " ".repeat(300) + "y"), is("x" + " ".repeat(116) + "..."));
    }

    @Test
    public void shouldJoinSpacesPastTheCutWindowWithTheLineBreakThatEndsThem() {
        assertThat(toCompactString("a".repeat(100) + " ".repeat(30) + "\n" + "bbbbb"), is("a".repeat(100) + " bbbbb"));
        assertThat(toCompactString(String.format("%-140s\n%-140s\n", "ORDER 0001 WIDGET 12 EUR", "ORDER 0002 GADGET 3 EUR")),
            is("ORDER 0001 WIDGET 12 EUR ORDER 0002 GADGET 3 EUR"));
        assertThat(toCompactString("x" + " ".repeat(300) + "\ny"), is("x y"));
    }

    @Test
    public void shouldEscapeTheWholeCompactMessageArgumentByArgument() {
        String logMessage = formatCompactLogMessage("received request:{}with header:{}", request("/p\u2029x").withMethod("GET"), "v\r\n\u001b[31m");

        assertThat(logMessage, is("received request: GET /p x with header: v \\u001b[31m"));
    }

    @Test
    public void shouldJoinAndEscapeTheMessageFormatInTheCompactForm() {
        String logMessage = formatCompactLogMessage("returning response:{}for forwarded request\n\n in json:{}done\r\nnext\u001b[2J", response().withStatusCode(201), request("/p").withMethod("GET"));

        assertThat(logMessage, is("returning response: 201 for forwarded request in json: GET /p done next\\u001b[2J"));
    }

    @Test
    public void shouldReturnAPrintableCompactValueWithoutCopyingIt() {
        String value = "GET /some/path?q=caf\u00e9 {\"json\": true}";

        assertThat(toCompactString(value) == value, is(true));
    }

    private static void assertCompactAndFullForms(String value, String compact) {
        String compactForm = toCompactString(value);
        assertThat(compactForm, is(compact));
        for (char c : compactForm.toCharArray()) {
            assertThat("raw control character U+" + Integer.toHexString(c) + " in " + compactForm,
                c >= 0x20 && !(c >= 0x7F && c <= 0x9F) && c != 0x200E && c != 0x200F && c != 0x2028 && c != 0x2029 && !(c >= 0x202A && c <= 0x202E) && !(c >= 0x2066 && c <= 0x2069), is(true));
        }
        // the full text format leaves the value as it was, indenting each continuation line
        assertThat(StringFormatter.formatLogMessage("value:{}", value),
            is("value:" + NEW_LINE + NEW_LINE + value.replaceAll("(?m)^", "  ") + NEW_LINE));
    }

    @Test
    public void shouldFormatBytes() {
        // given
        byte[] bytes = ("" +
            "The trick to getting kids to eat anything is to put catchup on it." + NEW_LINE +
            "I like to leave work after my eight-hour tea-break." + NEW_LINE +
            "He barked orders at his daughters but they just stared back with amusement." + NEW_LINE +
            "As the years pass by, we all know owners look more and more like their dogs." + NEW_LINE +
            "It must be five o'clock somewhere." + NEW_LINE +
            "The father died during childbirth." + NEW_LINE +
            "He had concluded that pigs must be able to fly in Hog Heaven." + NEW_LINE +
            "The pet shop stocks everything you need to keep your anaconda happy." + NEW_LINE +
            "We should play with legos at camp." + NEW_LINE +
            "It doesn't sound like that will ever be on my travel list."
        ).getBytes(StandardCharsets.UTF_8);

        // then
        assertThat(formatBytes(bytes), is("" +
            "54686520747269636b20746f2067657474696e67206b69647320746f20656174" + NEW_LINE +
            "20616e797468696e6720697320746f207075742063617463687570206f6e2069" + NEW_LINE +
            "742e0a49206c696b6520746f206c6561766520776f726b206166746572206d79" + NEW_LINE +
            "2065696768742d686f7572207465612d627265616b2e0a4865206261726b6564" + NEW_LINE +
            "206f726465727320617420686973206461756768746572732062757420746865" + NEW_LINE +
            "79206a75737420737461726564206261636b207769746820616d7573656d656e" + NEW_LINE +
            "742e0a41732074686520796561727320706173732062792c20776520616c6c20" + NEW_LINE +
            "6b6e6f77206f776e657273206c6f6f6b206d6f726520616e64206d6f7265206c" + NEW_LINE +
            "696b6520746865697220646f67732e0a4974206d757374206265206669766520" + NEW_LINE +
            "6f27636c6f636b20736f6d6577686572652e0a54686520666174686572206469" + NEW_LINE +
            "656420647572696e67206368696c6462697274682e0a48652068616420636f6e" + NEW_LINE +
            "636c7564656420746861742070696773206d7573742062652061626c6520746f" + NEW_LINE +
            "20666c7920696e20486f672048656176656e2e0a546865207065742073686f70" + NEW_LINE +
            "2073746f636b732065766572797468696e6720796f75206e65656420746f206b" + NEW_LINE +
            "65657020796f757220616e61636f6e64612068617070792e0a57652073686f75" + NEW_LINE +
            "6c6420706c61792077697468206c65676f732061742063616d702e0a49742064" + NEW_LINE +
            "6f65736e277420736f756e64206c696b6520746861742077696c6c2065766572" + NEW_LINE +
            "206265206f6e206d792074726176656c206c6973742e"));
    }

    @Test
    public void shouldLogOnlyTheFirstBytesOfALongerMessageAndItsLength() {
        byte[] bytes = "0123456789".getBytes(StandardCharsets.UTF_8);

        assertThat(hexDumpForLog(bytes, 4), is("30313233...(10 bytes, only the first 4 logged, maxLoggedBodyBytes)"));
        assertThat(formatBytes(bytes, 4), is("30313233...(10 bytes, only the first 4 logged, maxLoggedBodyBytes)"));
        assertThat(utf8ForLog(bytes, 4), is("0123...(10 bytes, only the first 4 logged, maxLoggedBodyBytes)"));
    }

    @Test
    public void shouldLogAllOfAMessageNoLongerThanTheLimitOrWithNoLimit() {
        byte[] bytes = "0123456789".getBytes(StandardCharsets.UTF_8);

        for (int maxBytes : new int[]{10, 11, 0}) {
            assertThat(hexDumpForLog(bytes, maxBytes), is("30313233343536373839"));
            assertThat(formatBytes(bytes, maxBytes), is(formatBytes(bytes)));
            assertThat(utf8ForLog(bytes, maxBytes), is("0123456789"));
        }
    }

    @Test
    public void shouldSplitTheLoggedFirstBytesIntoLinesAsTheWholeMessageIs() {
        byte[] bytes = new byte[100];

        assertThat(formatBytes(bytes, 40), is("0".repeat(64) + NEW_LINE + "0".repeat(16) + "...(100 bytes, only the first 40 logged, maxLoggedBodyBytes)"));
    }

    @Test
    public void shouldFormatABuffersReadableBytesAsTheirArrayIsFormattedWithoutConsumingThem() {
        byte[] bytes = new byte[150];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        // the readable bytes start part way into the buffer
        ByteBuf buffer = Unpooled.buffer().writeZero(7).writeBytes(bytes);
        buffer.skipBytes(7);
        try {
            for (int maxBytes : new int[]{0, 40, 149, 150, 151}) {
                assertThat(formatBytes(buffer, maxBytes), is(formatBytes(bytes, maxBytes)));
            }
            assertThat(buffer.readerIndex(), is(7));
            assertThat(buffer.readableBytes(), is(150));
        } finally {
            buffer.release();
        }
    }

    @Test
    public void shouldEscapeLineBreaksSoAValueCannotStartANewLogLine() {
        String escaped = escapeControlCharactersForLog("host\r\n2026-01-01 INFO forged\nline\ttab");

        assertThat(escaped, is("host\\r\\n2026-01-01 INFO forged\\nline\\ttab"));
        assertThat(escaped.indexOf('\r'), is(-1));
        assertThat(escaped.indexOf('\n'), is(-1));
    }

    @Test
    public void shouldEscapeOtherControlAndLineSeparatorCharacters() {
        String value = "a" + (char) 0x00 + (char) 0x1B + (char) 0x7F + (char) 0x85 + (char) 0x2028 + (char) 0x2029
            + (char) 0x202E + (char) 0x2066 + (char) 0x200F + "b";

        assertThat(escapeControlCharactersForLog(value),
            is("a\\u0000\\u001b\\u007f\\u0085\\u2028\\u2029\\u202e\\u2066\\u200fb"));
    }

    @Test
    public void shouldReturnPrintableValueUnchanged() {
        String value = "upstream.example:8080 caf\u00e9 \u65e5\u672c";

        assertThat(escapeControlCharactersForLog(value) == value, is(true));
        assertThat(escapeControlCharactersForLog(null) == null, is(true));
    }
}
