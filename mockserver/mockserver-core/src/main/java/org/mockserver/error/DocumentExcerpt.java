package org.mockserver.error;

import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;

/**
 * The line of a document where parsing stopped, with a caret under the position, as {@link MockServerError.Builder#excerpt}
 * quotes it. Text that does not parse cannot be masked reliably, so nothing inside the line is masked: the line is
 * cut first, then it and a bounded stretch before it are looked at, and the line is left out when they show any sign
 * of a credential. Every step reads a bounded number of characters around the position, with no regular expression
 * and no recursion, whatever the document's size.
 */
final class DocumentExcerpt {

    /** Longest part of the line shown; a longer line is cut around the caret. */
    static final int MAX_LINE_CHARACTERS = 120;
    static final int BEFORE_CARET = 80;
    /** Most characters, and most lines, before the shown part that are looked at for a credential. */
    static final int MAX_CHARACTERS_BEFORE = 2_000;
    static final int MAX_LINES_BEFORE = 30;
    private static final String CUT = "...";
    // authentication schemes and other credential words that none of the name lists has
    private static final String[] MORE_CREDENTIAL_WORDS = {
        "bearer", "basic", "digest", "negotiate", "ntlm", "oauth", "scram", "hoba", "vapid", "aws4", "pass", "auth", "jwt"
    };

    private DocumentExcerpt() {
    }

    /** What is shown: the line and its caret line, or nothing, because the line may hold a credential. */
    static final class Result {
        final String text;
        final boolean withheld;

        private Result(String text, boolean withheld) {
            this.text = text;
            this.withheld = withheld;
        }
    }

    /** The characters read, so a test can check the work stays bounded. */
    static final class Work {
        long characters;
    }

    /**
     * The excerpt for line {@code lineNumber}, column {@code columnNumber} (both from 1) of {@code document}, or null
     * when the position is not in the document or anything goes wrong: an excerpt never changes the error it is for.
     */
    static Result quietly(String document, int lineNumber, int columnNumber, Set<String> credentialNames) {
        try {
            return of(document, lineNumber, columnNumber, credentialNames, new Work());
        } catch (RuntimeException | StackOverflowError failure) {
            return null;
        }
    }

    static Result of(String document, int lineNumber, int columnNumber, Set<String> credentialNames, Work work) {
        if (document == null || lineNumber < 1) {
            return null;
        }
        int caret = caretPosition(document, lineNumber, Math.max(1, columnNumber), work);
        if (caret < 0) {
            return null;
        }
        // up to BEFORE_CARET characters of the line before the caret, and the rest of MAX_LINE_CHARACTERS after it
        int earliest = Math.max(0, caret - MAX_LINE_CHARACTERS);
        int start = caret;
        while (start > earliest && document.charAt(start - 1) != '\n') {
            start--;
            work.characters++;
        }
        int latest = Math.min(document.length(), caret + MAX_LINE_CHARACTERS);
        int end = caret;
        while (end < latest && document.charAt(end) != '\n') {
            end++;
            work.characters++;
        }
        int from = Math.max(start, caret - BEFORE_CARET);
        int to = Math.min(end, from + MAX_LINE_CHARACTERS);
        from = Math.max(start, to - MAX_LINE_CHARACTERS);
        if (to > from && document.charAt(to - 1) == '\r' && endsLine(document, to)) {
            to--;
        }
        from = withoutSplittingSurrogatePair(document, from, from + 1);
        to = withoutSplittingSurrogatePair(document, to, to - 1);
        if (isBlank(document, from, to)) {
            return null;
        }
        boolean cutBefore = from > 0 && document.charAt(from - 1) != '\n';
        boolean cutAfter = to < document.length() && document.charAt(to) != '\n' && !(document.charAt(to) == '\r' && endsLine(document, to + 1));

        if (mayHoldCredential(document, lookedAtFrom(document, from, work), to, credentialNames, work)) {
            return new Result(null, true);
        }
        String shown = (cutBefore ? CUT + " " : "") + document.substring(from, to) + (cutAfter ? " " + CUT : "");
        int caretInShown = Math.min(shown.length(), Math.max(0, Math.min(caret, to) - from) + (cutBefore ? CUT.length() + 1 : 0));
        int caretColumn = escapeControlCharactersForLog(shown.substring(0, caretInShown)).length();
        return new Result(escapeControlCharactersForLog(shown) + "\n" + " ".repeat(caretColumn) + "^", false);
    }

    /**
     * Whether {@code text}, such as a parser's explanation, shows any sign of a credential, by the same rule as the
     * line; {@code text} is expected to be short.
     */
    static boolean mayHoldCredential(String text, Set<String> credentialNames) {
        return text != null && mayHoldCredential(text, 0, text.length(), credentialNames, new Work());
    }

    // the index of the caret, or -1 when the position is not on a line of the document; a position on a blank line at
    // the end of the document (or past its end) moves to just after the last text before it
    private static int caretPosition(String document, int lineNumber, int columnNumber, Work work) {
        int lineStart = 0;
        for (int line = 1; line < lineNumber && lineStart >= 0; line++) {
            int next = document.indexOf('\n', lineStart);
            work.characters += (next < 0 ? document.length() : next + 1) - lineStart;
            lineStart = next < 0 ? -1 : next + 1;
        }
        if (lineStart < 0 || blankToTheEnd(document, lineStart, work)) {
            int blankFrom = lineStart < 0 ? document.length() : lineStart;
            if (document.length() - blankFrom > MAX_CHARACTERS_BEFORE) {
                return -1;
            }
            int last = blankFrom;
            int earliest = Math.max(0, blankFrom - MAX_CHARACTERS_BEFORE);
            while (last > earliest && Character.isWhitespace(document.charAt(last - 1))) {
                last--;
                work.characters++;
            }
            return last > 0 && !Character.isWhitespace(document.charAt(last - 1)) ? last : -1;
        }
        long caret = (long) lineStart + columnNumber - 1;
        if (caret > document.length()) {
            return -1;
        }
        // the parser's column must be on its line: no line break between the caret and the last characters before it
        int earliest = (int) Math.max(lineStart, caret - MAX_LINE_CHARACTERS);
        for (int i = (int) caret - 1; i >= earliest; i--) {
            work.characters++;
            if (document.charAt(i) == '\n') {
                return -1;
            }
        }
        return (int) caret;
    }

    // the rest of the document from lineStart is blank, looking no further than MAX_CHARACTERS_BEFORE characters
    private static boolean blankToTheEnd(String document, int lineStart, Work work) {
        int limit = Math.min(document.length(), lineStart + MAX_CHARACTERS_BEFORE + 1);
        for (int i = lineStart; i < limit; i++) {
            work.characters++;
            if (!Character.isWhitespace(document.charAt(i))) {
                return false;
            }
        }
        return limit == document.length();
    }

    // the start of what is looked at before the shown part: at most MAX_CHARACTERS_BEFORE characters and MAX_LINES_BEFORE lines
    private static int lookedAtFrom(String document, int from, Work work) {
        int earliest = Math.max(0, from - MAX_CHARACTERS_BEFORE);
        int lines = 0;
        int start = from;
        while (start > earliest) {
            work.characters++;
            if (document.charAt(start - 1) == '\n' && ++lines > MAX_LINES_BEFORE) {
                break;
            }
            start--;
        }
        return start;
    }

    private static boolean isBlank(String document, int from, int to) {
        for (int i = from; i < to; i++) {
            if (!Character.isWhitespace(document.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean endsLine(String document, int index) {
        return index >= document.length() || document.charAt(index) == '\n';
    }

    private static int withoutSplittingSurrogatePair(String text, int index, int inside) {
        if (index > 0 && index < text.length() && Character.isHighSurrogate(text.charAt(index - 1)) && Character.isLowSurrogate(text.charAt(index))) {
            return inside > index ? index + 1 : index - 1;
        }
        return index;
    }

    // a credential name anywhere (as a key, a value or part of a longer name), an authentication scheme, user info such
    // as user:password@ or a YAML anchor, in the text as written or decoded, spelled in any case and with -, _, . or
    // nothing between its words
    private static boolean mayHoldCredential(String document, int from, int to, Set<String> credentialNames, Work work) {
        String text = document.substring(from, to);
        work.characters += text.length();
        if (hasUserInfoOrAnchor(text, work)) {
            return true;
        }
        String decoded = text;
        for (int pass = 0; pass < 3; pass++) {
            String next = decoded(decoded, work);
            if (next.equals(decoded)) {
                break;
            }
            decoded = next;
            if (hasUserInfoOrAnchor(decoded, work)) {
                return true;
            }
        }
        Set<String> names = credentialNames(credentialNames);
        return namesACredential(normalised(text, work), names, work) || namesACredential(normalised(decoded, work), names, work);
    }

    private static Set<String> credentialNames(Set<String> configured) {
        Set<String> names = new LinkedHashSet<>();
        for (Set<String> list : List.of(FixtureRedactor.defaultSensitiveHeaders(), FixtureRedactor.defaultSensitiveQueryParams(), configured == null ? Set.<String>of() : configured)) {
            for (String name : list) {
                String normalised = withoutSeparators(name.toLowerCase(Locale.ROOT));
                if (!normalised.isEmpty()) {
                    names.add(normalised);
                }
            }
        }
        names.addAll(List.of(MORE_CREDENTIAL_WORDS));
        return names;
    }

    private static boolean namesACredential(String normalised, Set<String> names, Work work) {
        work.characters += (long) normalised.length() * (names.size() + 1);
        for (String name : names) {
            if (normalised.contains(name)) {
                return true;
            }
        }
        return ConfigurationProperties.isSensitivePropertyName(normalised);
    }

    // lower case, accents and compatibility forms folded, and -, _, . and invisible characters dropped
    private static String normalised(String text, Work work) {
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        work.characters += folded.length();
        StringBuilder out = new StringBuilder(folded.length());
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            int type = Character.getType(c);
            if (c != '-' && c != '_' && c != '.' && type != Character.NON_SPACING_MARK && type != Character.FORMAT) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String withoutSeparators(String name) {
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '-' && c != '_' && c != '.') {
                out.append(c);
            }
        }
        return out.toString();
    }

    // %hh, \\uhhhh, \\xhh, &#d; and &#xh; decoded, and any other backslash escape reduced to its character
    private static String decoded(String text, Work work) {
        work.characters += text.length();
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            int value;
            if (c == '%' && (value = hex(text, i + 1, 2)) >= 0) {
                out.append((char) value);
                i += 3;
            } else if (c == '\\' && i + 1 < text.length() && (text.charAt(i + 1) == 'u' || text.charAt(i + 1) == 'U') && (value = hex(text, i + 2, 4)) >= 0) {
                out.append((char) value);
                i += 6;
            } else if (c == '\\' && i + 1 < text.length() && text.charAt(i + 1) == 'x' && (value = hex(text, i + 2, 2)) >= 0) {
                out.append((char) value);
                i += 4;
            } else if (c == '\\' && i + 1 < text.length()) {
                out.append(text.charAt(i + 1));
                i += 2;
            } else if (c == '&' && i + 2 < text.length() && text.charAt(i + 1) == '#') {
                int end = i + 2;
                boolean hexadecimal = end < text.length() && (text.charAt(end) == 'x' || text.charAt(end) == 'X');
                int digitsFrom = hexadecimal ? end + 1 : end;
                int digitsTo = digitsFrom;
                while (digitsTo < text.length() && digitsTo - digitsFrom < 6 && Character.digit(text.charAt(digitsTo), hexadecimal ? 16 : 10) >= 0) {
                    digitsTo++;
                }
                if (digitsTo > digitsFrom && digitsTo < text.length() && text.charAt(digitsTo) == ';') {
                    int codePoint = Integer.parseInt(text.substring(digitsFrom, digitsTo), hexadecimal ? 16 : 10);
                    if (Character.isValidCodePoint(codePoint)) {
                        out.appendCodePoint(codePoint);
                        i = digitsTo + 1;
                        continue;
                    }
                }
                out.append(c);
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static int hex(String text, int from, int digits) {
        if (from + digits > text.length()) {
            return -1;
        }
        int value = 0;
        for (int i = from; i < from + digits; i++) {
            int digit = Character.digit(text.charAt(i), 16);
            if (digit < 0) {
                return -1;
            }
            value = value * 16 + digit;
        }
        return value;
    }

    // user info, as in scheme://user:password@host or user:password@host, and a YAML anchor (&name), whose value
    // can be used under a credential key elsewhere in the document
    private static boolean hasUserInfoOrAnchor(String text, Work work) {
        work.characters += text.length();
        boolean colon = false;
        boolean tokenStart = true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == '"' || c == '\'' || c == ',' || c == '[' || c == ']' || c == '{' || c == '}' || c == '<' || c == '>' || c == '(' || c == ')') {
                colon = false;
                tokenStart = true;
                continue;
            }
            if (c == '&' && tokenStart && i + 1 < text.length() && Character.isLetterOrDigit(text.charAt(i + 1))) {
                return true;
            }
            if (c == '@' && colon) {
                return true;
            }
            colon |= c == ':';
            tokenStart = false;
        }
        return false;
    }
}
