package org.mockserver.fixture;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Finds configured body-field names in raw body bytes without decoding them. An ASCII field name matches
 * case-insensitively, and each letter also matches the non-ASCII characters that {@link String#CASE_INSENSITIVE_ORDER}
 * folds to it (the Kelvin sign for k, dotted and dotless I for i, long s for s), written as UTF-8.
 */
final class SensitiveFieldByteScanner {

    enum Hit {
        /** no configured field name appears */
        NONE,
        /** only names shorter than {@link #SHORT_FIELD_LENGTH} appear, none of them written as a key */
        SHORT_NAME,
        /** a name of {@link #SHORT_FIELD_LENGTH} or more characters appears, or a shorter one is written as a key */
        STRONG
    }

    /** Names shorter than this, such as {@code pwd}, turn up by chance in binary data, so only their key form counts. */
    static final int SHORT_FIELD_LENGTH = 5;

    private final byte[][][] fieldsByFirstByte = new byte[256][][];
    /** for each first byte, a 256-bit set of the second bytes a candidate name can continue with */
    private final long[] secondBytes = new long[256 * 4];
    private final List<String> nonAsciiFields = new ArrayList<>();

    SensitiveFieldByteScanner(Collection<String> fields) {
        for (String field : fields) {
            String lower = field.toLowerCase(Locale.ROOT);
            if (lower.isEmpty()) {
                continue;
            }
            if (!lower.chars().allMatch(c -> c < 0x80)) {
                nonAsciiFields.add(lower);
                continue;
            }
            byte[] name = lower.getBytes(StandardCharsets.US_ASCII);
            int first = name[0];
            index(first, name);
            if (first >= 'a' && first <= 'z') {
                index(first - 'a' + 'A', name);
            }
            if (first == 'k') {
                index(0xE2, name);
            } else if (first == 'i') {
                index(0xC4, name);
            } else if (first == 's') {
                index(0xC5, name);
            }
        }
    }

    private void index(int firstByte, byte[] name) {
        byte[][] existing = fieldsByFirstByte[firstByte];
        byte[][] extended = existing == null ? new byte[1][] : Arrays.copyOf(existing, existing.length + 1);
        extended[extended.length - 1] = name;
        fieldsByFirstByte[firstByte] = extended;
        if (name.length == 1 || firstByte >= 0x80) {
            Arrays.fill(secondBytes, firstByte * 4, firstByte * 4 + 4, -1L);
            return;
        }
        int second = name[1];
        allowSecond(firstByte, second);
        if (second >= 'a' && second <= 'z') {
            allowSecond(firstByte, second - 'a' + 'A');
        }
        if (second == 'k') {
            allowSecond(firstByte, 0xE2);
        } else if (second == 'i') {
            allowSecond(firstByte, 0xC4);
        } else if (second == 's') {
            allowSecond(firstByte, 0xC5);
        }
    }

    private void allowSecond(int firstByte, int secondByte) {
        secondBytes[firstByte * 4 + (secondByte >> 6)] |= 1L << (secondByte & 63);
    }

    Hit scan(byte[] bytes) {
        Hit hit = Hit.NONE;
        for (int at = 0; at < bytes.length; at++) {
            int first = bytes[at] & 0xFF;
            byte[][] candidates = fieldsByFirstByte[first];
            if (candidates == null) {
                continue;
            }
            if (at + 1 < bytes.length) {
                int second = bytes[at + 1] & 0xFF;
                if ((secondBytes[first * 4 + (second >> 6)] & (1L << (second & 63))) == 0) {
                    continue;
                }
            }
            for (byte[] name : candidates) {
                int end = matchAt(bytes, at, name);
                if (end < 0) {
                    continue;
                }
                if (name.length >= SHORT_FIELD_LENGTH || isKey(bytes, at, end)) {
                    return Hit.STRONG;
                }
                hit = Hit.SHORT_NAME;
            }
        }
        if (!nonAsciiFields.isEmpty()) {
            String lower = new String(bytes, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (String field : nonAsciiFields) {
                if (lower.contains(field)) {
                    return Hit.STRONG;
                }
            }
        }
        return hit;
    }

    private static int matchAt(byte[] bytes, int at, byte[] name) {
        int position = at;
        for (byte letter : name) {
            if (position >= bytes.length) {
                return -1;
            }
            int value = bytes[position] & 0xFF;
            if (value < 0x80) {
                if (lowerAscii(value) != letter) {
                    return -1;
                }
                position++;
            } else {
                int length = foldedLength(bytes, position, letter);
                if (length == 0) {
                    return -1;
                }
                position += length;
            }
        }
        return position;
    }

    private static int foldedLength(byte[] bytes, int at, byte letter) {
        if (letter == 'k' && has(bytes, at, 0xE2, 0x84, 0xAA)) {
            return 3;
        }
        if (letter == 'i' && (has(bytes, at, 0xC4, 0xB0) || has(bytes, at, 0xC4, 0xB1))) {
            return 2;
        }
        if (letter == 's' && has(bytes, at, 0xC5, 0xBF)) {
            return 2;
        }
        return 0;
    }

    private static boolean has(byte[] bytes, int at, int... sequence) {
        if (at + sequence.length > bytes.length) {
            return false;
        }
        for (int i = 0; i < sequence.length; i++) {
            if ((bytes[at + i] & 0xFF) != sequence[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * True if the name at {@code [start, end)} is written as a key rather than as a word in prose. That is an element
     * ({@code <pwd>}, {@code <ns:pwd a="1">}), a binary key ({@link #hasBinaryKeyPrefix}), a CLI flag ({@code -pwd},
     * {@code --pwd}, {@code /pwd}), or a name with no letter or digit next to it on either side whose next character,
     * after any spaces, is not a letter or digit either: {@code pwd=}, {@code "pwd"}, {@code db.pwd:}, {@code [pwd]},
     * {@code pwd -> x}, a CSV header, {@code pwd} between NULs. Whatever precedes it, a name directly followed by
     * {@code =} or {@code :} counts ({@code dbpwd=}, a binary string value {@code pwd=x}), as does one that starts a line
     * and is followed by spaces and a value ({@code pwd x}, as in .properties or sshd_config), or a pickle protocol 0
     * string ({@code Vpwd\n}). Prose ({@code the pwd is}) and a name followed by more letters do not count.
     */
    private static boolean isKey(byte[] bytes, int start, int end) {
        int previous = start > 0 && !(start == 3 && hasUtf8Bom(bytes)) ? bytes[start - 1] & 0xFF : ' ';
        int following = end < bytes.length ? bytes[end] & 0xFF : -1;
        if (following == '=' || following == ':') {
            return true;
        }
        if (isElementStart(bytes, start) && (end == bytes.length || following == '>' || following == '/' || isWhitespace(following))) {
            return true;
        }
        if (hasBinaryKeyPrefix(bytes, start, end) || startsLineBeforeAValue(bytes, start, end)) {
            return true;
        }
        if (previous == 'V' && following == '\n' && (start < 2 || bytes[start - 2] == '\n' || bytes[start - 2] == '(')) {
            return true;
        }
        if (previous >= 0x80 || isAsciiLetterOrDigit(previous)) {
            return false;
        }
        int after = skipSpaces(bytes, end);
        if (after == bytes.length) {
            return true;
        }
        if (after > end && (previous == '-' || previous == '/')) {
            return true;
        }
        int next = bytes[after] & 0xFF;
        return next < 0x80 && !isAsciiLetterOrDigit(next);
    }

    private static boolean startsLineBeforeAValue(byte[] bytes, int start, int end) {
        int before = start - 1;
        while (before >= 0 && isIndentation(bytes, before)) {
            before--;
        }
        if (before >= 0 && bytes[before] != '\n' && bytes[before] != '\r' && !(before == 2 && hasUtf8Bom(bytes))) {
            return false;
        }
        int value = end;
        while (value < bytes.length && isIndentation(bytes, value)) {
            value++;
        }
        return value > end && value < bytes.length && bytes[value] != '\n' && bytes[value] != '\r';
    }

    /** A space, tab, vertical tab or no-break space (Latin-1 {@code A0}, or either byte of UTF-8 {@code C2 A0}). */
    private static boolean isIndentation(byte[] bytes, int at) {
        int value = bytes[at] & 0xFF;
        return value == ' ' || value == '\t' || value == 0x0B || value == 0xA0
            || (value == 0xC2 && at + 1 < bytes.length && (bytes[at + 1] & 0xFF) == 0xA0);
    }

    private static boolean hasUtf8Bom(byte[] bytes) {
        return bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF;
    }

    private static boolean isElementStart(byte[] bytes, int start) {
        if (start > 0 && bytes[start - 1] == '<') {
            return true;
        }
        if (start < 2 || bytes[start - 1] != ':') {
            return false;
        }
        for (int at = start - 2; at >= 0 && at >= start - 64; at--) {
            int value = bytes[at] & 0xFF;
            if (value == '<') {
                return at < start - 2;
            }
            if (!isAsciiLetterOrDigit(value) && value != '_' && value != '-' && value != '.') {
                return false;
            }
        }
        return false;
    }

    /** Skips spaces, including a no-break space written as Latin-1 or UTF-8. */
    private static int skipSpaces(byte[] bytes, int from) {
        int at = from;
        while (at < bytes.length) {
            int value = bytes[at] & 0xFF;
            if (value == ' ' || value == 0xA0) {
                at++;
            } else if (value == 0xC2 && at + 1 < bytes.length && (bytes[at + 1] & 0xFF) == 0xA0) {
                at += 2;
            } else {
                break;
            }
        }
        return at;
    }

    /**
     * The name preceded by its length, as serialisation formats write a map key: the length in the byte before (a
     * length byte or varint, or the last byte of a big-endian 16- or 32-bit length, as MessagePack, Thrift, protobuf,
     * Java serialisation and UBJSON write it), a little-endian 16- or 32-bit length, Avro's zigzag length, a CBOR text
     * or byte string head ({@code 0x60} or {@code 0x40} + length), a MessagePack fixstr ({@code 0xA0} + length), a
     * Smile ({@code 0x80} + length - 1) or Ion ({@code 0x80} + length) string, a bencode or netstring length
     * ({@code 3:pwd}), or a BSON element (type {@code 0x01} to {@code 0x13}, name, {@code 0x00}).
     */
    private static boolean hasBinaryKeyPrefix(byte[] bytes, int start, int end) {
        if (start == 0) {
            return false;
        }
        int length = end - start;
        int previous = bytes[start - 1] & 0xFF;
        if (previous == length || previous == 2 * length || previous == 0x80 + length - 1 || previous == 0x80 + length) {
            return true;
        }
        if ((length < 24 && (previous == 0x60 + length || previous == 0x40 + length)) || (length < 32 && previous == 0xA0 + length)) {
            return true;
        }
        if (previous == 0 && start >= 2 && (bytes[start - 2] & 0xFF) == length) {
            return true;
        }
        if (previous == 0 && start >= 4 && bytes[start - 3] == 0 && bytes[start - 2] == 0 && (bytes[start - 4] & 0xFF) == length) {
            return true;
        }
        if (previous == ':' && hasDecimalLengthBefore(bytes, start - 1, length)) {
            return true;
        }
        return previous >= 0x01 && previous <= 0x13 && end < bytes.length && bytes[end] == 0;
    }

    /** A bencode or netstring length: the ASCII decimal {@code length} ending at {@code colon}, not part of a longer number. */
    private static boolean hasDecimalLengthBefore(byte[] bytes, int colon, int length) {
        int value = 0;
        int scale = 1;
        int at = colon - 1;
        while (at >= 0 && at > colon - 10 && bytes[at] >= '0' && bytes[at] <= '9') {
            value += (bytes[at] - '0') * scale;
            scale *= 10;
            at--;
        }
        return at < colon - 1 && value == length && (at < 0 || bytes[at] < '0' || bytes[at] > '9');
    }

    private static boolean isAsciiLetterOrDigit(int value) {
        return (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z') || (value >= '0' && value <= '9');
    }

    private static boolean isWhitespace(int value) {
        return value < 0x80 && Character.isWhitespace(value);
    }

    private static int lowerAscii(int value) {
        return value >= 'A' && value <= 'Z' ? value + ('a' - 'A') : value;
    }
}
