package org.mockserver.formatting;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Action;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.ObjectWithJsonToString;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.character.Character.NEW_LINE;

/**
 * @author jamesdbloom
 */
public class StringFormatter {

    private static final Map<Integer, String> INDENTS = new HashMap<>();
    private static final Splitter fixedLengthSplitter = Splitter.fixedLength(64);
    private static final Joiner newLineJoiner = Joiner.on(NEW_LINE);
    // compiled once; String.split(String) would compile it on every call
    private static final Pattern ARGUMENT_PLACEHOLDER = Pattern.compile("\\{}");
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final int COMPACT_MAX_LENGTH = 120;
    private static final int COMPACT_CUT_LENGTH = 117;
    // output longer than this is cut whatever follows: trimming removes at most a joined line break at each end
    private static final int COMPACT_WINDOW = COMPACT_MAX_LENGTH + 2;
    private static final ClassValue<Boolean> TO_STRING_IS_JSON = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("toString").getDeclaringClass() == ObjectWithJsonToString.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    static {
        INDENTS.put(0, "");
        INDENTS.put(1, "  ");
        INDENTS.put(2, "    ");
        INDENTS.put(3, "      ");
        INDENTS.put(4, "        ");
    }

    public static StringBuilder[] indentAndToString(final Object... objects) {
        return indentAndToString(1, objects);
    }

    public static StringBuilder[] indentAndToString(final int indent, final Object... objects) {
        final String indentation = INDENTS.get(indent);
        final StringBuilder[] indentedObjects = new StringBuilder[objects.length];
        for (int i = 0; i < objects.length; i++) {
            final MessageBuffer indented = new MessageBuffer(new char[64]);
            appendFormattedArgument(indented, objects[i], indentation);
            indentedObjects[i] = new StringBuilder(indented.toString());
        }
        return indentedObjects;
    }

    /**
     * Appends what {@link #indentAndToString(int, Object...)} gives for {@code argument}. An argument whose text is
     * its JSON is serialised straight into {@code target}; if that fails, what was written is removed and the
     * argument's text is appended instead, as {@code toString} then gives it.
     */
    private static void appendFormattedArgument(final MessageBuffer target, final Object argument, final String indentation) {
        target.add(NEW_LINE).add(NEW_LINE);
        final ObjectWriter jsonWriter = argument != null && TO_STRING_IS_JSON.get(argument.getClass()) ? ObjectMapperFactory.createObjectMapper(true, false) : null;
        if (jsonWriter == null) {
            appendIndented(target, String.valueOf(argument), indentation);
        } else {
            final int start = target.length();
            try {
                writeJson(jsonWriter, new LineIndentingWriter(target, indentation), argument);
            } catch (IOException e) {
                target.setLength(start);
                appendIndented(target, String.valueOf(argument), indentation);
            }
        }
        target.add(NEW_LINE);
    }

    /**
     * Appends {@code text} with {@code indentation} before each line, as {@code (?m)^} replaced by the indentation
     * does: before the first character and after each line terminator ({@code \r\n} counting as one), but not
     * after a terminator that ends the text, so empty text stays empty.
     */
    private static void appendIndented(final MessageBuffer target, final String text, final String indentation) {
        final int length = text.length();
        if (length == 0) {
            return;
        }
        if (indentation.isEmpty()) {
            target.add(text);
            return;
        }
        target.add(indentation);
        int lineStart = 0;
        for (int i = 0; i < length; i++) {
            final char c = text.charAt(i);
            if ((c <= '\r' || c >= '\u0085') && (c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029')) {
                if (c == '\r' && i + 1 < length && text.charAt(i + 1) == '\n') {
                    i++;
                }
                if (i + 1 < length) {
                    target.add(text, lineStart, i + 1).add(indentation);
                    lineStart = i + 1;
                }
            }
        }
        target.add(text, lineStart, length);
    }

    public static String formatLogMessage(final String message, final Object... arguments) {
        return formatLogMessage(0, message, arguments);
    }

    public static String formatLogMessage(final int indent, final String message, final Object... arguments) {
        final String indentation = INDENTS.get(indent);
        final String argumentIndentation = INDENTS.get(indent + 1);
        final MessageBuffer logMessage = MessageBuffer.acquire();
        try {
            final String[] messageParts = ARGUMENT_PLACEHOLDER.split(message);
            for (int messagePartIndex = 0; messagePartIndex < messageParts.length; messagePartIndex++) {
                logMessage.add(indentation).add(messageParts[messagePartIndex]);
                if (arguments.length > messagePartIndex) {
                    appendFormattedArgument(logMessage, arguments[messagePartIndex], argumentIndentation);
                }
                if (messagePartIndex < messageParts.length - 1) {
                    logMessage.add(NEW_LINE);
                    if (!messageParts[messagePartIndex + 1].startsWith(" ")) {
                        logMessage.add(" ");
                    }
                }
            }
            return logMessage.toString();
        } finally {
            logMessage.release();
        }
    }

    /**
     * Writes to {@code writer} the text {@link #formatLogMessage(String, Object...)} returns, writing an argument whose
     * text is its JSON as it is serialised, so neither the message nor such an argument is held as a String. Where
     * formatLogMessage would show an argument that cannot be serialised by its fields, this throws an IOException.
     */
    public static void writeLogMessage(final Writer writer, final String message, final Object... arguments) throws IOException {
        final String[] messageParts = ARGUMENT_PLACEHOLDER.split(message);
        for (int messagePartIndex = 0; messagePartIndex < messageParts.length; messagePartIndex++) {
            writer.write(messageParts[messagePartIndex]);
            if (arguments.length > messagePartIndex) {
                writer.write(NEW_LINE);
                writer.write(NEW_LINE);
                writeArgument(new LineIndentingWriter(writer, INDENTS.get(1)), arguments[messagePartIndex]);
                writer.write(NEW_LINE);
            }
            if (messagePartIndex < messageParts.length - 1) {
                writer.write(NEW_LINE);
                if (!messageParts[messagePartIndex + 1].startsWith(" ")) {
                    writer.write(" ");
                }
            }
        }
    }

    private static void writeArgument(Writer writer, Object argument) throws IOException {
        if (argument != null && TO_STRING_IS_JSON.get(argument.getClass())) {
            writeJson(ArgumentWriter.INSTANCE, writer, argument);
        } else {
            writer.write(String.valueOf(argument));
        }
    }

    // writes the JSON ObjectWithJsonToString.toString gives, throwing where toString would fall back to the fields
    private static void writeJson(ObjectWriter jsonWriter, Writer writer, Object argument) throws IOException {
        UnquotingWriter unquoted = new UnquotingWriter(writer);
        try {
            jsonWriter.writeValue(unquoted, ((ObjectWithJsonToString) argument).toStringSubject());
        } catch (Exception e) {
            throw new IOException("could not write log message argument as JSON", e);
        }
        unquoted.finish();
    }

    public static String formatLogMessage(final String[] messageParts, final Object... arguments) {
        final StringBuilder logMessage = new StringBuilder();
        final StringBuilder[] formattedArguments = indentAndToString(arguments);
        for (int messagePartIndex = 0; messagePartIndex < messageParts.length; messagePartIndex++) {
            logMessage.append(messageParts[messagePartIndex]);
            if (formattedArguments.length > 0 &&
                formattedArguments.length > messagePartIndex) {
                logMessage.append(formattedArguments[messagePartIndex]);
            }
        }
        return logMessage.toString();
    }

    public static String formatCompactLogMessage(final String message, final Object... arguments) {
        final String[] messageParts = ARGUMENT_PLACEHOLDER.split(message);
        final StringBuilder logMessage = new StringBuilder();
        for (int i = 0; i < messageParts.length; i++) {
            String part = joinLinesAndEscapeControlCharacters(messageParts[i].trim()).trim();
            if (i > 0 && logMessage.length() > 0 && !part.isEmpty()) {
                logMessage.append(" ");
            }
            logMessage.append(part);
            if (arguments != null && i < arguments.length) {
                String compact = toCompactString(arguments[i]);
                if (!compact.isEmpty()) {
                    if (logMessage.length() > 0) {
                        logMessage.append(" ");
                    }
                    logMessage.append(compact);
                }
            }
        }
        return logMessage.toString();
    }

    @SuppressWarnings("rawtypes")
    public static String toCompactString(Object argument) {
        if (argument == null) {
            return "";
        }
        String shortForm = unescapedShortForm(argument);
        if (shortForm != null) {
            return joinLinesAndEscapeControlCharacters(shortForm).trim();
        }
        if (argument instanceof Expectation) {
            String id = joinLinesAndEscapeControlCharacters(((Expectation) argument).getId());
            return id == null ? null : id.trim();
        }
        if (argument instanceof Action) {
            Action<?> action = (Action<?>) argument;
            Action.Type type = action.getType();
            return type != null ? type.name().toLowerCase() : "action";
        }
        return compactValue(String.valueOf(argument));
    }

    /**
     * The short form of a response (its status) or request ({@code METHOD path}) as received, before
     * {@link #joinLinesAndEscapeControlCharacters(String)}: a credential is scrubbed from this form, since escaping
     * changes the text a scrub looks for. {@code null} for any other argument.
     */
    public static String unescapedShortForm(Object argument) {
        if (argument instanceof HttpResponse) {
            Integer statusCode = ((HttpResponse) argument).getStatusCode();
            return statusCode != null ? String.valueOf(statusCode) : "response";
        }
        if (argument instanceof HttpRequest) {
            HttpRequest request = (HttpRequest) argument;
            String method = request.getMethod("");
            String path = request.getPath() != null ? request.getPath().getValue() : "";
            if (isNotBlank(method) && isNotBlank(path)) {
                return method + " " + path;
            } else if (isNotBlank(path)) {
                return path;
            } else if (isNotBlank(method)) {
                return method;
            }
            return "request";
        }
        return null;
    }

    /**
     * Keeps a value on one compact log line: each run of whitespace holding a line break ({@code \n}, {@code \r},
     * NEL, LS or PS) becomes one space, as {@code \s*\n\s*} did, and each other control character is escaped as
     * {@link #escapeControlCharactersForLog(String)} escapes it. Returns the same instance when nothing changes.
     */
    public static String joinLinesAndEscapeControlCharacters(String value) {
        return value == null ? null : joinLinesAndEscape(value, 0, value.length(), false);
    }

    /*
     * The trimmed, joined and escaped value, cut to COMPACT_CUT_LENGTH characters and "..." when longer than
     * COMPACT_MAX_LENGTH. Only as much of the value is read and copied as the cut keeps, so a large body costs no
     * more than a short one; a cut never splits an escape or a surrogate pair.
     */
    private static String compactValue(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) <= ' ') {
            start++;
        }
        while (end > start && value.charAt(end - 1) <= ' ') {
            end--;
        }
        return joinLinesAndEscape(value, start, end, true);
    }

    private static String joinLinesAndEscape(String value, int start, int end, boolean compact) {
        int limit = compact ? COMPACT_WINDOW : Integer.MAX_VALUE;
        int first = start;
        while (first < end && !isLogControlCharacter(value.charAt(first))) {
            first++;
            // only behind a non-space is the prefix final: a later line break would join the spaces before it
            if (first - start > limit && value.charAt(first - 1) != ' ') {
                return cutCompact(value.substring(start, start + limit + 1), -1, -1);
            }
        }
        if (first == end) {
            String clean = start == 0 && end == value.length() ? value : value.substring(start, end);
            return compact ? cutCompact(clean, -1, -1) : clean;
        }
        // a run holding a line break may start with spaces already passed by the scan
        int runStart = first;
        while (runStart > start && value.charAt(runStart - 1) == ' ') {
            runStart--;
        }
        StringBuilder joined = new StringBuilder(Math.min(end - start, limit) + 16).append(value, start, runStart);
        // the last escape starting before the cut: the only one a cut can fall inside
        int escapeStart = -1;
        int escapeEnd = -1;
        int i = runStart;
        while (i < end && joined.length() <= limit) {
            char c = value.charAt(i);
            if (!isCompactWhitespace(c)) {
                int escape = appendTrackingEscape(joined, c, compact);
                if (escape >= 0) {
                    escapeStart = escape;
                    escapeEnd = joined.length();
                }
                i++;
                continue;
            }
            int runEnd = i;
            boolean lineBreak = false;
            while (runEnd < end && isCompactWhitespace(value.charAt(runEnd))) {
                lineBreak |= isLineBreak(value.charAt(runEnd));
                runEnd++;
            }
            if (lineBreak) {
                joined.append(' ');
            } else {
                for (int j = i; j < runEnd && joined.length() <= limit; j++) {
                    int escape = appendTrackingEscape(joined, value.charAt(j), compact);
                    if (escape >= 0) {
                        escapeStart = escape;
                        escapeEnd = joined.length();
                    }
                }
            }
            i = runEnd;
        }
        return compact ? cutCompact(joined.toString(), escapeStart, escapeEnd) : joined.toString();
    }

    // appends as appendForLog does; returns where it started when it wrote an escape a compact cut could split, else -1
    private static int appendTrackingEscape(StringBuilder joined, char c, boolean compact) {
        int before = joined.length();
        boolean beforeCut = compact && before < COMPACT_CUT_LENGTH + (before > 0 && joined.charAt(0) == ' ' ? 1 : 0);
        appendForLog(joined, c);
        return beforeCut && joined.length() - before > 1 ? before : -1;
    }

    private static String cutCompact(String joined, int escapeStart, int escapeEnd) {
        // a joined line break is the only space the output can start with, or end with when nothing was left out
        int shift = !joined.isEmpty() && joined.charAt(0) == ' ' ? 1 : 0;
        String text = joined.length() > COMPACT_WINDOW ? joined.substring(shift) : joined.trim();
        if (text.length() <= COMPACT_MAX_LENGTH) {
            return text;
        }
        int cut = COMPACT_CUT_LENGTH;
        if (escapeStart - shift < cut && cut < escapeEnd - shift) {
            cut = escapeStart - shift;
        }
        return prefixWithoutSplittingSurrogatePair(text, cut) + "...";
    }

    private static boolean isLineBreak(char c) {
        return c == '\n' || c == '\r' || c == 0x85 || c == 0x2028 || c == 0x2029;
    }

    // the characters of regex \s, and the line breaks it leaves out
    private static boolean isCompactWhitespace(char c) {
        return c == ' ' || c == '\t' || c == 0x0B || c == '\f' || isLineBreak(c);
    }

    private static boolean isLogControlCharacter(char c) {
        return c < 0x20 || (c >= 0x7F && c <= 0x9F) || c == 0x200E || c == 0x200F
            || (c >= 0x2028 && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
    }

    private static void appendForLog(StringBuilder escaped, char c) {
        if (!isLogControlCharacter(c)) {
            escaped.append(c);
            return;
        }
        switch (c) {
            case '\r':
                escaped.append("\\r");
                break;
            case '\n':
                escaped.append("\\n");
                break;
            case '\t':
                escaped.append("\\t");
                break;
            default:
                escaped.append("\\u")
                    .append(HEX_DIGITS[(c >> 12) & 0xF])
                    .append(HEX_DIGITS[(c >> 8) & 0xF])
                    .append(HEX_DIGITS[(c >> 4) & 0xF])
                    .append(HEX_DIGITS[c & 0xF]);
        }
    }

    /**
     * The first {@code maxCharacters} characters of {@code text}, one fewer if the last would be the first half
     * of a surrogate pair: a lone half is not valid text, and escaped into a JSON log line it is rejected.
     */
    public static String prefixWithoutSplittingSurrogatePair(String text, int maxCharacters) {
        if (text.length() <= maxCharacters) {
            return text;
        }
        int end = maxCharacters > 0 && Character.isHighSurrogate(text.charAt(maxCharacters - 1)) ? maxCharacters - 1 : maxCharacters;
        return text.substring(0, end);
    }

    public static String formatBytes(byte[] bytes) {
        return newLineJoiner.join(fixedLengthSplitter.split(ByteBufUtil.hexDump(bytes)));
    }

    /**
     * As {@link #formatBytes(byte[])}, of at most the first {@code maxBytes} bytes (maxLoggedBodyBytes; 0 means
     * all), followed, when bytes were left out, by {@link #bytesLeftOut(int, int)}.
     */
    public static String formatBytes(byte[] bytes, int maxBytes) {
        if (maxBytes <= 0 || bytes.length <= maxBytes) {
            return formatBytes(bytes);
        }
        return newLineJoiner.join(fixedLengthSplitter.split(ByteBufUtil.hexDump(bytes, 0, maxBytes))) + bytesLeftOut(bytes.length, maxBytes);
    }

    /**
     * As {@link #formatBytes(byte[], int)}, of the buffer's readable bytes, read in place: neither copied nor
     * consumed.
     */
    public static String formatBytes(ByteBuf buffer, int maxBytes) {
        int length = buffer.readableBytes();
        int shown = maxBytes <= 0 ? length : Math.min(length, maxBytes);
        String formatted = newLineJoiner.join(fixedLengthSplitter.split(ByteBufUtil.hexDump(buffer, buffer.readerIndex(), shown)));
        return shown < length ? formatted + bytesLeftOut(length, shown) : formatted;
    }

    /**
     * {@code ByteBufUtil.hexDump} of at most the first {@code maxBytes} bytes (maxLoggedBodyBytes; 0 means all),
     * followed, when bytes were left out, by {@link #bytesLeftOut(int, int)}.
     */
    public static String hexDumpForLog(byte[] bytes, int maxBytes) {
        if (maxBytes <= 0 || bytes.length <= maxBytes) {
            return ByteBufUtil.hexDump(bytes);
        }
        return ByteBufUtil.hexDump(bytes, 0, maxBytes) + bytesLeftOut(bytes.length, maxBytes);
    }

    /**
     * The bytes decoded as UTF-8, of at most the first {@code maxBytes} (maxLoggedBodyBytes; 0 means all), followed,
     * when bytes were left out, by {@link #bytesLeftOut(int, int)}.
     */
    public static String utf8ForLog(byte[] bytes, int maxBytes) {
        if (maxBytes <= 0 || bytes.length <= maxBytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return new String(bytes, 0, maxBytes, StandardCharsets.UTF_8) + bytesLeftOut(bytes.length, maxBytes);
    }

    /**
     * Escapes control characters in a value taken from a request or other untrusted source before it is written to a
     * log, so the value always stays on one log line. CR, LF and tab become {@code \r}, {@code \n} and {@code \t};
     * other C0/C1 controls, DEL, the Unicode line and paragraph separators and the bidirectional-text controls become a
     * Java-style unicode escape. Backslashes are not escaped, so the result is for reading, not for reversing.
     * Returns {@code null} for {@code null} and the same instance when nothing needs escaping.
     */
    public static String escapeControlCharactersForLog(String value) {
        if (value == null) {
            return null;
        }
        StringBuilder escaped = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped == null) {
                if (!isLogControlCharacter(c)) {
                    continue;
                }
                escaped = new StringBuilder(value.length() + 16).append(value, 0, i);
            }
            appendForLog(escaped, c);
        }
        return escaped == null ? value : escaped.toString();
    }

    /**
     * What follows a binary message cut to its first bytes: as a body cut by maxLoggedBodyBytes, it gives the
     * message's whole length.
     */
    static String bytesLeftOut(int length, int shown) {
        return "...(" + length + " bytes, only the first " + shown + " logged, maxLoggedBodyBytes)";
    }

    // loaded on first use: ObjectMapperFactory's own initialisation may format a log message
    private static final class ArgumentWriter {
        // the writer ObjectWithJsonToString.toString uses, leaving the target open
        private static final ObjectWriter INSTANCE = ObjectMapperFactory.createObjectMapper(true, false).without(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
    }

    /**
     * Writes each line it is given with {@code indent} before it, as a multiline {@code ^} replaced by the indent
     * does: before the first character and after each line terminator (a {@code \r\n} pair counting as one), but
     * not after a line terminator that ends the text.
     */
    static final class LineIndentingWriter extends Writer {

        private final Writer writer;
        private final String indent;
        private boolean lineStart = true;
        private char previous;

        LineIndentingWriter(Writer writer, String indent) {
            this.writer = writer;
            this.indent = indent;
        }

        @Override
        public void write(int c) throws IOException {
            if (startsLine((char) c)) {
                writer.write(indent);
            }
            writer.write(c);
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            final int end = offset + length;
            int unwritten = offset;
            boolean atLineStart = lineStart;
            char last = previous;
            for (int i = offset; i < end; i++) {
                final char c = chars[i];
                if (atLineStart && !(last == '\r' && c == '\n')) {
                    writer.write(chars, unwritten, i - unwritten);
                    writer.write(indent);
                    unwritten = i;
                }
                last = c;
                atLineStart = isLineTerminator(c);
            }
            writer.write(chars, unwritten, end - unwritten);
            lineStart = atLineStart;
            previous = last;
        }

        @Override
        public void write(String text, int offset, int length) throws IOException {
            final int end = offset + length;
            int unwritten = offset;
            boolean atLineStart = lineStart;
            char last = previous;
            for (int i = offset; i < end; i++) {
                final char c = text.charAt(i);
                if (atLineStart && !(last == '\r' && c == '\n')) {
                    writer.write(text, unwritten, i - unwritten);
                    writer.write(indent);
                    unwritten = i;
                }
                last = c;
                atLineStart = isLineTerminator(c);
            }
            writer.write(text, unwritten, end - unwritten);
            lineStart = atLineStart;
            previous = last;
        }

        // whether c, the next character written, needs the indent before it
        private boolean startsLine(char c) {
            final boolean indented = lineStart && !(previous == '\r' && c == '\n');
            previous = c;
            lineStart = isLineTerminator(c);
            return indented;
        }

        private static boolean isLineTerminator(char c) {
            return (c <= '\r' || c >= '\u0085') && (c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029');
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /**
     * Writes JSON as {@link ObjectWithJsonToString#toString()} gives it: a JSON string without its quotes.
     */
    static final class UnquotingWriter extends Writer {

        private final Writer writer;
        private boolean started;
        private boolean quoted;
        private int held = -1;

        UnquotingWriter(Writer writer) {
            this.writer = writer;
        }

        @Override
        public void write(int c) throws IOException {
            if (!started) {
                started = true;
                quoted = c == '"';
                if (quoted) {
                    return;
                }
            }
            if (quoted) {
                // the last character is the closing quote, so each is written once the next arrives
                if (held >= 0) {
                    writer.write(held);
                }
                held = c;
            } else {
                writer.write(c);
            }
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            if (length > 0 && !started) {
                write(chars[offset]);
                offset++;
                length--;
            }
            if (length <= 0) {
                return;
            }
            if (!quoted) {
                writer.write(chars, offset, length);
                return;
            }
            if (held >= 0) {
                writer.write(held);
            }
            writer.write(chars, offset, length - 1);
            held = chars[offset + length - 1];
        }

        @Override
        public void write(String text, int offset, int length) throws IOException {
            if (length > 0 && !started) {
                write(text.charAt(offset));
                offset++;
                length--;
            }
            if (length <= 0) {
                return;
            }
            if (!quoted) {
                writer.write(text, offset, length);
                return;
            }
            if (held >= 0) {
                writer.write(held);
            }
            writer.write(text, offset, length - 1);
            held = text.charAt(offset + length - 1);
        }

        void finish() throws IOException {
            if (quoted && held != '"') {
                throw new IOException("log message argument's JSON string did not end with a quote");
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /**
     * A message as it is built: unlike a StringBuilder holding Latin-1 text, it copies each char[] chunk in bulk.
     * Each thread reuses one array of at most {@link #RETAINED_CHARACTERS}, held as a plain char[] so no class of
     * this library is pinned by a container's threads; a message formatted while that array is in use, by an
     * argument's toString, gets an array of its own.
     */
    private static final class MessageBuffer extends Writer {

        private static final int INITIAL_CHARACTERS = 1024;
        private static final int RETAINED_CHARACTERS = 16 * 1024;
        private static final ThreadLocal<char[]> REUSED = new ThreadLocal<>();

        private char[] chars;
        private int length;

        private MessageBuffer(char[] chars) {
            this.chars = chars;
        }

        static MessageBuffer acquire() {
            char[] reused = REUSED.get();
            if (reused == null) {
                return new MessageBuffer(new char[INITIAL_CHARACTERS]);
            }
            REUSED.set(null);
            return new MessageBuffer(reused);
        }

        void release() {
            if (chars.length <= RETAINED_CHARACTERS) {
                REUSED.set(chars);
            }
        }

        MessageBuffer add(String text) {
            return add(text, 0, text.length());
        }

        MessageBuffer add(String text, int start, int end) {
            final int added = end - start;
            ensureCapacity(added);
            text.getChars(start, end, chars, length);
            length += added;
            return this;
        }

        int length() {
            return length;
        }

        void setLength(int length) {
            this.length = length;
        }

        @Override
        public void write(int c) {
            ensureCapacity(1);
            chars[length++] = (char) c;
        }

        @Override
        public void write(char[] source, int offset, int count) {
            ensureCapacity(count);
            System.arraycopy(source, offset, chars, length, count);
            length += count;
        }

        @Override
        public void write(String text, int offset, int count) {
            add(text, offset, offset + count);
        }

        @Override
        public void write(String text) {
            add(text);
        }

        private void ensureCapacity(int added) {
            if (length + added > chars.length) {
                chars = Arrays.copyOf(chars, Math.max(chars.length * 2, length + added));
            }
        }

        @Override
        public String toString() {
            return new String(chars, 0, length);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
