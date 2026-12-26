package org.mockserver.imports;

import org.mockserver.model.BinaryBody;
import org.mockserver.model.BodyWithContentType;
import org.mockserver.model.MediaType;
import org.mockserver.model.StringBody;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The response body for bytes an importer decoded from base64, so the bytes served are the bytes the source holds.
 */
final class DecodedBody {

    private DecodedBody() {
    }

    /**
     * A text body when the content type is text (or absent) and the bytes are exactly the text in the charset they
     * will be written in, so the imported expectation stays readable; otherwise a binary body of the bytes as they are.
     * A text type with no charset that defaults to ISO-8859-1 is text only when the bytes are ASCII: other bytes may
     * well be UTF-8, which read as ISO-8859-1 would show garbled and hide a non-ASCII field name from redaction. A
     * charset that does not write ASCII as ASCII, such as UTF-16, always gives a binary body, so redaction searches the
     * bytes as they are rather than a decoding that may be garbage.
     *
     * @param contentType the {@code Content-Type} the response is served with, or null
     */
    static BodyWithContentType<?> of(byte[] bytes, String contentType) {
        MediaType mediaType = contentType == null || contentType.isBlank() ? null : MediaType.parse(contentType);
        if (mediaType == null || mediaType.isString()) {
            // the charset BodyDecoderEncoder writes a text body in under this Content-Type; never null for a text type
            Charset wireCharset = mediaType == null ? MediaType.DEFAULT_JSON_HTTP_CHARACTER_SET : mediaType.getCharsetOrDefault();
            boolean charsetAssumed = mediaType != null && mediaType.getCharset() == null && !wireCharset.equals(MediaType.DEFAULT_JSON_HTTP_CHARACTER_SET);
            String text = (charsetAssumed && !isAscii(bytes)) || !isAsciiCompatible(wireCharset) ? null : exactText(bytes, wireCharset);
            if (text != null) {
                return new StringBody(text);
            }
        }
        return mediaType != null ? BinaryBody.binary(bytes, mediaType) : BinaryBody.binary(bytes);
    }

    private static boolean isAsciiCompatible(Charset charset) {
        return charset.canEncode() && Arrays.equals("az_:=".getBytes(charset), "az_:=".getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean isAscii(byte[] bytes) {
        for (byte value : bytes) {
            if (value < 0) {
                return false;
            }
        }
        return true;
    }

    private static String exactText(byte[] bytes, Charset charset) {
        try {
            String text = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
            return Arrays.equals(text.getBytes(charset), bytes) ? text : null;
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
