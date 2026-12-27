package org.mockserver.fixture;

import org.junit.Test;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.Body;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.MediaType;

import java.util.Arrays;
import java.util.Random;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Body-field redaction of a binary body: one that holds a secret in any text shape loses it, whatever its content
 * type, and one that holds none is kept byte for byte.
 */
public class FixtureRedactorBinaryBodyTest {

    private static final String SECRET = "HUNTER2XQ";
    private static final byte[] BINARY = {(byte) 0x89, 'P', 'N', 'G', 0, (byte) 0xff, (byte) 0x80, (byte) 0xc3, '\n'};

    private final FixtureRedactor redactor = new FixtureRedactor(FixtureRedactor.defaultSensitiveHeaders(), Arrays.asList("password", "access_token", "pwd"));

    @Test
    public void jsonSentAsOctetStreamIsRedactedAndStaysBinary() {
        Body<?> body = redactedResponseBody(utf8("{\"access_token\":\"" + SECRET + "\",\"user\":\"bob\"}"), "application/octet-stream");

        assertThat(body, instanceOf(BinaryBody.class));
        assertThat(body.getContentType(), is("application/octet-stream"));
        assertThat(new String(body.getRawBytes(), UTF_8), is("{\"access_token\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\",\"user\":\"bob\"}"));
    }

    @Test
    public void aJsonDocumentWithARepeatedKeyInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("{\"user\":{\"password\":\"" + SECRET + "\"},\"user\":\"bob\"}"));
    }

    @Test
    public void xmlInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("<login><user>bob</user><password>" + SECRET + "</password></login>"));
    }

    @Test
    public void yamlInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("user: bob\npassword: " + SECRET + "\n"));
    }

    @Test
    public void aFormFieldAfterASpaceInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("user=bob& password=" + SECRET));
    }

    @Test
    public void aSingleQuotedKeyInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("{'password':'" + SECRET + "'"));
    }

    @Test
    public void anUnquotedKeyInABinaryBodyIsReplaced() {
        assertSecretRemoved(utf8("{password:\"" + SECRET + "\""));
    }

    @Test
    public void latin1XmlInABinaryBodyIsReplaced() {
        assertSecretRemoved(("<l><u>böb</u><password>" + SECRET + "</password></l>").getBytes(ISO_8859_1));
    }

    @Test
    public void latin1YamlInABinaryBodyIsReplaced() {
        assertSecretRemoved(("user: böb\npassword: " + SECRET + "\n").getBytes(ISO_8859_1));
    }

    @Test
    public void aMultipartFieldBesideABinaryFileIsReplaced() {
        assertSecretRemoved(concat(utf8("--b\r\nContent-Disposition: form-data; name=\"password\"\r\n\r\n" + SECRET + "\r\n--b\r\n" +
            "Content-Disposition: form-data; name=\"f\"; filename=\"x\"\r\n\r\n"), BINARY, utf8("\r\n--b--\r\n")));
    }

    @Test
    public void newlineDelimitedJsonWithASecretAfterTheFirstDocumentIsReplaced() {
        assertSecretRemoved(utf8("{\"user\":\"bob\"}\n{\"password\":\"" + SECRET + "\"}\n"));
    }

    @Test
    public void jsonFollowedByBinaryAndMoreJsonIsReplaced() {
        assertSecretRemoved(concat(utf8("{\"user\":\"bob\"}"), BINARY, utf8("{\"password\":\"" + SECRET + "\"}")));
    }

    @Test
    public void cborMapInABinaryBodyIsReplaced() {
        assertSecretRemoved(concat(new byte[]{(byte) 0xa1, 0x68}, utf8("password"), new byte[]{0x69}, utf8(SECRET)));
    }

    @Test
    public void messagePackMapInABinaryBodyIsReplaced() {
        assertSecretRemoved(concat(new byte[]{(byte) 0x81, (byte) 0xa8}, utf8("password"), new byte[]{(byte) 0xa9}, utf8(SECRET)));
    }

    @Test
    public void pdfFormFieldInABinaryBodyIsReplaced() {
        byte[] header = concat(utf8("%PDF-1.4\n%"), new byte[]{(byte) 0xe2, (byte) 0xe3, (byte) 0xcf, (byte) 0xd3, '\n'});
        assertSecretRemoved(concat(header, utf8("1 0 obj << /FT /Tx /T (password) /V (" + SECRET + ") >> endobj\n")));
    }

    @Test
    public void latin1ProseInABinaryBodyIsReplaced() {
        assertSecretRemoved(("Your password is " + SECRET + " - café").getBytes(ISO_8859_1));
    }

    @Test
    public void latin1UrlInABinaryBodyIsReplaced() {
        assertSecretRemoved(("https://example.com/login?password=" + SECRET + "&u=café").getBytes(ISO_8859_1));
    }

    @Test
    public void latin1PropertiesLineInABinaryBodyIsReplaced() {
        assertSecretRemoved(("db.password=" + SECRET + "\nname=café\n").getBytes(ISO_8859_1));
    }

    @Test
    public void jsonWithASecretInALineCommentIsReplaced() {
        assertSecretRemoved(utf8("{\"user\":\"bob\"} // password=" + SECRET));
        assertSecretRemoved(("{\"user\":\"böb\"} // password=" + SECRET).getBytes(ISO_8859_1));
    }

    @Test
    public void jsonWithASecretInABlockCommentIsReplaced() {
        assertSecretRemoved(utf8("{\"user\":\"bob\", /* password: " + SECRET + " */ \"x\":1}"));
    }

    @Test
    public void jsonWithASecretInAHashCommentIsReplaced() {
        assertSecretRemoved(utf8("{\"user\":\"bob\"}\n# password: " + SECRET + "\n"));
    }

    @Test
    public void littleEndianUtf16JsonWithAUtf16CharsetIsReplaced() {
        byte[] bytes = ("{\"password\":\"" + SECRET + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
        Body<?> body = redactedResponseBody(bytes, "application/json; charset=UTF-16");

        assertThat(new String(body.getRawBytes(), java.nio.charset.StandardCharsets.UTF_16LE), not(containsString(SECRET)));
        assertThat(new String(body.getRawBytes(), UTF_8), not(containsString(SECRET)));
    }

    @Test
    public void aFieldNameSpelledWithAKelvinSignIsStillRedacted() {
        Body<?> body = redactedResponseBody(utf8("{\"access_toKen\":\"" + SECRET + "\"}"), "application/octet-stream");

        assertThat(new String(body.getRawBytes(), UTF_8), not(containsString(SECRET)));
    }

    @Test
    public void aShortFieldNameWrittenAsAKeyInBinaryIsReplaced() {
        assertSecretRemoved(concat(BINARY, utf8("pwd=" + SECRET), BINARY));
    }

    @Test
    public void aLongFieldNameAnywhereInBinaryIsReplaced() {
        assertSecretRemoved(concat(BINARY, utf8(" the password " + SECRET + " "), BINARY));
    }

    @Test
    public void aShortFieldAsACborKeyIsReplaced() {
        assertSecretRemoved(concat(new byte[]{(byte) 0xa1, 0x63}, utf8("pwd"), new byte[]{0x69}, utf8(SECRET)));
        assertSecretRemoved(concat(new byte[]{(byte) 0xa1, 0x78, 0x03}, utf8("pwd"), new byte[]{0x69}, utf8(SECRET)));
    }

    @Test
    public void aShortFieldAsAMessagePackKeyIsReplaced() {
        assertSecretRemoved(concat(new byte[]{(byte) 0x81, (byte) 0xa3}, utf8("pwd"), new byte[]{(byte) 0xa9}, utf8(SECRET)));
        assertSecretRemoved(concat(new byte[]{(byte) 0x81, (byte) 0xd9, 0x03}, utf8("pwd"), new byte[]{(byte) 0xa9}, utf8(SECRET)));
    }

    @Test
    public void aShortFieldAsABsonKeyIsReplaced() {
        assertSecretRemoved(concat(new byte[]{(byte) 0x9a, 0, 0, 0, 0x02}, utf8("pwd"), new byte[]{0, 0x0a, 0, 0, 0}, utf8(SECRET), new byte[]{0, 0}));
    }

    @Test
    public void aShortFieldAfterAnyPunctuationInLatin1IsReplaced() {
        for (String text : new String[]{"https://x/login?pwd=", "db.pwd=", "db_pwd=", "X-Pwd: ", "run --pwd=", "café (pwd=", "café [pwd]=", "café\npwd\t"}) {
            assertSecretRemoved((text + SECRET + " café").getBytes(ISO_8859_1));
        }
    }

    @Test
    public void aJsonKeyWrittenWithUnicodeEscapesIsRedacted() {
        Body<?> body = redactedResponseBody(utf8("{\"pass\\u0077ord\":\"" + SECRET + "\",\"u\":\"bob\"}"), "application/octet-stream");

        assertThat(body, instanceOf(BinaryBody.class));
        assertThat(new String(body.getRawBytes(), UTF_8), is("{\"password\":\"" + FixtureRedactor.REDACTED_PLACEHOLDER + "\",\"u\":\"bob\"}"));
        assertSecretRemoved(("{\"u\":\"böb\",\"\\u0070wd\":\"" + SECRET + "\"}").getBytes(ISO_8859_1));
    }

    @Test
    public void unparsedBytesWithAUnicodeEscapeButNoFieldNameAreKeptByteForByte() {
        byte[] bytes = concat(utf8("{\"note\":\"\\u0041\" "), BINARY);

        assertThat(redactedResponseBody(bytes, "application/octet-stream").getRawBytes(), is(bytes));
    }

    @Test
    public void aShortFieldAsASerialisationFormatKeyIsReplaced() {
        byte[] pwd = utf8("pwd");
        byte[] secret = utf8(SECRET);
        byte[][] bodies = {
            concat(new byte[]{(byte) 0xa1, 0x43}, pwd, new byte[]{0x6c}, secret),                               // CBOR byte-string key
            concat(new byte[]{(byte) 0xa1, 0x79, 0x00, 0x03}, pwd, new byte[]{0x6c}, secret),                   // CBOR 0x79 head
            concat(new byte[]{(byte) 0x81, (byte) 0xda, 0x00, 0x03}, pwd, new byte[]{(byte) 0xac}, secret),     // MessagePack str16
            concat(new byte[]{0x0a, 0x13, 0x0a, 0x03}, pwd, new byte[]{0x12, 0x0c}, secret),                    // protobuf map entry
            concat(new byte[]{0x02, 0x06}, pwd, new byte[]{0x18}, secret, new byte[]{0x00, (byte) 0xff}),       // Avro map
            concat(new byte[]{0x0d, 0x00, 0x01, 0x0b, 0x0b, 0, 0, 0, 1, 0, 0, 0, 3}, pwd, new byte[]{0, 0, 0, 0x0c}, secret), // Thrift
            concat(new byte[]{(byte) 0xac, (byte) 0xed, 0x00, 0x05, 0x74, 0x00, 0x03}, pwd, new byte[]{0x74, 0x00, 0x0c}, secret), // Java
            concat(utf8("{i"), new byte[]{0x03}, pwd, utf8("Si"), new byte[]{0x0c}, secret, utf8("}")),        // UBJSON
            concat(new byte[]{0x3a, 0x29, 0x0a, 0x00, (byte) 0xfa, (byte) 0x82}, pwd, new byte[]{0x4b}, secret), // Smile
            concat(new byte[]{(byte) 0xde, (byte) 0x83}, pwd, new byte[]{(byte) 0x8c}, secret),                // Ion
            concat(new byte[]{0x48, 0x03}, pwd, new byte[]{0x0c}, secret, new byte[]{0x5a, (byte) 0xff}),       // Hessian
            concat(new byte[]{(byte) 0xff, 0x03, 0x00, 0x00, 0x00}, pwd, new byte[]{0x00, (byte) 0xff}, secret) // little-endian length
        };
        for (byte[] bytes : bodies) {
            assertSecretRemoved(bytes);
        }
    }

    @Test
    public void aShortFieldInAnyTextKeyFormIsReplaced() {
        String[] forms = {"<ns:pwd>%s</ns:pwd>", "user,pwd\r\nbob,%s\r\n", "user;pwd\nbob;%s\n", "user\tpwd\nbob\t%s\n", "pwd\n%s\n",
            "--pwd %s", "-pwd %s", "/pwd %s", "pwd -> %s", "pwd|%s", "pwd,%s", "pwd%%3D%s", "\\\"pwd\\\":\\\"%s\\\"", "pwd\u00a0= %s",
            "pwd\u000b=%s", "x\u0000pwd\u0000%s", "--b\r\nContent-Disposition: form-data; name=pwd\r\n\r\n%s\r\n--b--"};
        for (String form : forms) {
            assertSecretRemoved(("café " + String.format(form, SECRET) + " né").getBytes(ISO_8859_1));
        }
    }

    @Test
    public void aShortFieldStartingALineBeforeAValueIsReplaced() {
        for (String text : new String[]{"# café\nuser bob\npwd " + SECRET + "\nhost x\n", "pwd " + SECRET + "\n# café\n", "# café\r\n  pwd   " + SECRET}) {
            assertSecretRemoved(text.getBytes(ISO_8859_1));
        }
        byte[] bom = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
        for (String text : new String[]{"pwd " + SECRET + "\ncafé\n", "pwd\t" + SECRET + "\ncafé\n", "pwd,user\n" + SECRET + ",café\n"}) {
            assertSecretRemoved(concat(bom, text.getBytes(ISO_8859_1)));
        }
        assertSecretRemoved(("# café\n\u000bpwd\u000b" + SECRET + "\n").getBytes(ISO_8859_1));
        byte[] latin1Line = "# café\n".getBytes(ISO_8859_1);
        for (byte[] nbsp : new byte[][]{{(byte) 0xa0}, {(byte) 0xc2, (byte) 0xa0}}) {
            assertSecretRemoved(concat(latin1Line, nbsp, utf8("pwd"), nbsp, utf8(SECRET + "\n")));
            assertSecretRemoved(concat(latin1Line, nbsp, utf8("pwd " + SECRET + "\n")));
            assertSecretRemoved(concat(latin1Line, utf8("pwd"), nbsp, utf8(SECRET + "\n")));
        }
    }

    @Test
    public void aShortFieldWithADecimalLengthPrefixIsReplaced() {
        byte[] high = {(byte) 0xff, (byte) 0xfe, (byte) 0x80};
        assertSecretRemoved(concat(utf8("d3:pwd9:" + SECRET + "4:blob3:"), high, utf8("e")));
        assertSecretRemoved(concat(utf8("d4:blob3:"), high, utf8("3:pwd9:" + SECRET + "e")));
        assertSecretRemoved(concat(utf8("3:pwd,9:" + SECRET + ","), high));
    }

    @Test
    public void aShortFieldDirectlyFollowedByAnEqualsOrColonIsReplacedWhateverPrecedesIt() {
        assertSecretRemoved(concat(new byte[]{(byte) 0xff, (byte) 0xfe, (byte) 0x80}, utf8("pwd=" + SECRET)));
        assertSecretRemoved(concat(new byte[]{(byte) 0xa1, 0x61, 'q', 0x70}, utf8("pwd=" + SECRET)));
        assertSecretRemoved(concat(new byte[]{0x3a, 0x29, 0x0a, 0x00, (byte) 0xfa, (byte) 0x80, 'q', 0x4f}, utf8("pwd=" + SECRET), new byte[]{(byte) 0xfb}));
        assertSecretRemoved(("café dbpwd:" + SECRET).getBytes(ISO_8859_1));
    }

    @Test
    public void aShortFieldAsAPickleProtocolZeroStringIsReplaced() {
        assertSecretRemoved(("(dp0\nVpwd\np1\nV" + SECRET + "\np2\nsVn\np3\nVcafé\np4\ns.").getBytes(ISO_8859_1));
    }

    @Test
    public void aShortFieldInProseIsReplacedWhenTheContentTypeDeclaresText() {
        Body<?> body = redactedResponseBody(("café: the pwd is " + SECRET).getBytes(ISO_8859_1), "text/plain");

        assertThat(new String(body.getRawBytes(), ISO_8859_1), not(containsString(SECRET)));
    }

    @Test
    public void aShortFieldUsedAsAWordInProseIsKeptByteForByte() {
        for (String text : new String[]{"café pwd is " + SECRET, "café the pwd " + SECRET + " né", "café pwd" + SECRET}) {
            byte[] bytes = text.getBytes(ISO_8859_1);
            assertThat(text, redactedResponseBody(bytes, "application/octet-stream").getRawBytes(), is(bytes));
        }
    }

    @Test
    public void anEscapedKeyInJsonThatDoesNotParseIsReplaced() {
        assertSecretRemoved(utf8("{\"\\u0070wd\":\"" + SECRET + "\"}\n{\"a\":1}\n"));
        assertSecretRemoved(utf8("/* c */ {\"\\u0070wd\":\"" + SECRET + "\"}"));
        assertSecretRemoved(utf8("{\"\\u0070wd\":\"" + SECRET + "\""));
        assertSecretRemoved(("{\"\\u0070wd\":\"" + SECRET + "\"}\n{\"a\":\"é\"}\n").getBytes(ISO_8859_1));
        Body<?> sse = redactedResponseBody(utf8("data: {\"\\u0070wd\":\"" + SECRET + "\"}\n\n"), "application/octet-stream");
        assertThat(new String(sse.getRawBytes(), UTF_8), not(containsString(SECRET)));
    }

    @Test
    public void bigEndianUtf16WithALittleEndianCharsetIsReplaced() {
        byte[] bytes = ("{\"pwd\":\"" + SECRET + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_16BE);
        Body<?> body = redactedResponseBody(bytes, "application/octet-stream; charset=UTF-16LE");

        assertThat(new String(body.getRawBytes(), java.nio.charset.StandardCharsets.UTF_16BE), not(containsString(SECRET)));
    }

    @Test
    public void binaryWithAShortFieldNameButNoKeyIsKeptByteForByte() {
        byte[] bytes = concat(BINARY, utf8("x pwd xpwd pwd2 PWD "), BINARY);

        assertThat(redactedResponseBody(bytes, "image/png").getRawBytes(), is(bytes));
    }

    @Test
    public void randomBinaryIsKeptByteForByte() {
        Random random = new Random(20261226L);
        for (int i = 0; i < 50; i++) {
            byte[] bytes = new byte[64 * 1024];
            random.nextBytes(bytes);
            assertThat(Arrays.equals(redactedResponseBody(bytes, "application/octet-stream").getRawBytes(), bytes), is(true));
        }
    }

    @Test
    public void aBinaryRequestBodyKeepsItsFlagsWhenRedacted() {
        BinaryBody source = new BinaryBody(utf8("{\"password\":\"" + SECRET + "\"}"), MediaType.APPLICATION_OCTET_STREAM);
        source.withOptional(true);
        HttpRequest redacted = (HttpRequest) redactor.redactRequestDefinition(request("/login").withBody(source));

        assertThat(redacted.getBody(), instanceOf(BinaryBody.class));
        assertThat(redacted.getBody().getOptional(), is(true));
        assertThat(new String(redacted.getBody().getRawBytes(), UTF_8), not(containsString(SECRET)));
    }

    private void assertSecretRemoved(byte[] bytes) {
        for (String contentType : new String[]{"application/octet-stream", null}) {
            Body<?> body = redactedResponseBody(bytes, contentType);
            String served = body instanceof BinaryBody ? new String(body.getRawBytes(), UTF_8) : String.valueOf(body.getValue());
            assertThat("Content-Type " + contentType, served, not(containsString(SECRET)));
        }
    }

    private Body<?> redactedResponseBody(byte[] bytes, String contentType) {
        HttpResponse source = response().withBody(new BinaryBody(bytes, contentType != null ? MediaType.parse(contentType) : null));
        if (contentType != null) {
            source.withHeader("Content-Type", contentType);
        }
        return redactor.redactResponseObject(source).getBody();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(UTF_8);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] joined = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, joined, at, part.length);
            at += part.length;
        }
        return joined;
    }
}
