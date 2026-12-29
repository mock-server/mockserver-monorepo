package org.mockserver.url;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Lenient percent-decoding of one OpenAPI-style parameter item, key or value that has already been split off its
 * separators.
 */
public final class PercentDecoding {

    private PercentDecoding() {
    }

    /**
     * @return {@code value} with each {@code %XX} escape decoded as UTF-8, and {@code +} kept; or {@code value} as it
     * is when an escape is malformed (such as {@code 50%}), the bytes are not UTF-8, or it holds a lone surrogate
     */
    public static String decode(String value) {
        if (value == null || value.indexOf('%') < 0) {
            return value;
        }
        ByteBuffer bytes = ByteBuffer.allocate(value.length() * 3);
        for (int i = 0; i < value.length(); ) {
            char character = value.charAt(i);
            if (character == '%') {
                int high = i + 2 < value.length() ? hexDigit(value.charAt(i + 1)) : -1;
                int low = high >= 0 ? hexDigit(value.charAt(i + 2)) : -1;
                if (low < 0) {
                    return value;
                }
                bytes.put((byte) (high << 4 | low));
                i += 3;
            } else if (Character.isHighSurrogate(character) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                bytes.put(value.substring(i, i + 2).getBytes(StandardCharsets.UTF_8));
                i += 2;
            } else if (Character.isSurrogate(character)) {
                return value;
            } else {
                bytes.put(String.valueOf(character).getBytes(StandardCharsets.UTF_8));
                i++;
            }
        }
        bytes.flip();
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(bytes)
                .toString();
        } catch (CharacterCodingException notUtf8) {
            return value;
        }
    }

    /**
     * @return the value of an ASCII hex digit, {@code [0-9A-Fa-f]}, or {@code -1} for any other character
     */
    public static int hexDigit(char character) {
        if (character >= '0' && character <= '9') {
            return character - '0';
        }
        if (character >= 'A' && character <= 'F') {
            return character - 'A' + 10;
        }
        if (character >= 'a' && character <= 'f') {
            return character - 'a' + 10;
        }
        return -1;
    }
}
