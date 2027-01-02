package org.mockserver.error;

import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiPredicate;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;

/**
 * The line of a document where parsing stopped, with a caret under the position, as {@link MockServerError.Builder#excerpt}
 * quotes it. Text that does not parse cannot be masked reliably, so nothing inside the line is masked: the line is
 * cut first, then it and a bounded stretch before it are looked at, and the line is left out when it shows any sign
 * of a credential, sits inside a PEM block, or can be part of the value of an earlier line that shows one. Every step
 * reads a bounded number of characters around the position, with no regular expression and no recursion, whatever
 * the document's size.
 */
final class DocumentExcerpt {

    /** Longest part of the line shown; a longer line is cut around the caret. */
    static final int MAX_LINE_CHARACTERS = 120;
    static final int BEFORE_CARET = 80;
    /** Most characters, and most lines, before the shown part that are looked at for a credential. */
    static final int MAX_CHARACTERS_BEFORE = 2_000;
    static final int MAX_LINES_BEFORE = 30;
    static final int SECRET_RUN_CHARACTERS = 64;
    private static final String CUT = "...";
    private static final String PEM_BEGIN = "-----BEGIN";
    private static final String PEM_END = "-----END";
    // a name shorter than this is matched only as a whole word or name part
    private static final int SHORT_NAME_CHARACTERS = 5;
    // authentication schemes and other credential words that none of the name lists has
    private static final Set<String> MORE_CREDENTIAL_NAMES = Set.of("bearer", "oauth", "negotiate", "passcode");
    private static final Set<String> WHOLE_WORD_NAMES = Set.of(
        "basic", "digest", "scram", "hoba", "vapid", "ntlm", "aws4", "pass", "auth", "authn", "authz", "jwt", "totp", "hotp"
    );
    private static final Set<String> HARMLESS_KEY_QUALIFIERS = Set.of(
        "a", "an", "the", "this", "that", "its", "each", "every", "any", "no", "same", "one", "by", "per", "of", "as", "or",
        "and", "with", "is", "partition", "partitioning", "message", "record", "event", "routing", "sort", "sorting",
        "primary", "foreign", "composite", "compound", "unique", "natural", "surrogate", "cache", "lookup", "map", "object",
        "hash", "range", "group", "grouping", "idempotency", "dedup", "deduplication", "correlation", "ordering", "shard",
        "sharding", "index", "schema", "json", "yaml", "property", "field", "column", "row", "table", "entry", "dictionary"
    );
    // ordinary words that start or end with a short credential name
    private static final List<String> ORDINARY_WORD_STARTS = List.of(
        "passe", "passag", "passin", "passiv", "passio", "passov", "passab", "passth", "author", "sign", "sigh", "sigm",
        "sigil", "salty", "hotpo", "hotpl"
    );
    private static final List<String> ORDINARY_WORDS_WITH_A_NAME = List.of(
        "bypass", "compass", "overpass", "underpass", "surpass", "trespass", "repass", "outpass", "impass", "basalt", "desalt"
    );
    private static final Set<String> ONLY_AT_AN_END = Set.of("sig", "otp");
    // a line naming one of these shows a hash, so exactly 64 hex digits on it are taken as a SHA-256
    private static final Set<String> HASH_NAMES = Set.of(
        "sha", "sha2", "sha3", "sha256", "hash", "hashes", "checksum", "fingerprint", "integrity", "etag", "commit"
    );
    private static final Set<String> WORDS_ENDING_IN_KEY = Set.of(
        "monkey", "donkey", "turkey", "hockey", "jockey", "whiskey", "lackey", "hotkey", "turnkey"
    );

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
        return text != null && (text.contains(PEM_BEGIN) || text.contains(PEM_END)
            || lineMayHoldCredential(text, 0, text.length(), credentialNames(credentialNames), new Work()));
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

    // whether the shown part of the failing line, or the lines looked at before it, show a sign of a credential: a sign
    // on the failing line, or inside a PEM block, always counts; a sign on an earlier line counts only when the failing
    // line can be part of that line's value
    private static boolean mayHoldCredential(String document, int from, int to, Set<String> configured, Work work) {
        Names names = credentialNames(configured);
        List<int[]> lines = new ArrayList<>();
        int start = from;
        for (int i = from; i < to; i++) {
            work.characters++;
            if (document.charAt(i) == '\n') {
                lines.add(new int[]{start, i});
                start = i + 1;
            }
        }
        lines.add(new int[]{start, to});
        int failing = lines.size() - 1;
        int failingStart = lines.get(failing)[0];
        if (insidePemBlock(document, from, failingStart, to, work) || lineMayHoldCredential(document, failingStart, to, names, work)) {
            return true;
        }
        Scan scan = null;
        for (int line = failing - 1; line >= 0; line--) {
            if (lineMayHoldCredential(document, lines.get(line)[0], lines.get(line)[1], names, work)) {
                if (scan == null) {
                    scan = Scan.of(document, from, failingStart, work);
                }
                if (partOfTheValueOf(document, lines, line, scan, work)) {
                    return true;
                }
            }
        }
        return false;
    }

    // a credential name (as a key, a value or part of a longer name), an authentication scheme, user info such as
    // user:password@, a YAML anchor or a long secret-like run, in the text as written or decoded
    private static boolean lineMayHoldCredential(String document, int from, int to, Names names, Work work) {
        String text = document.substring(from, to);
        work.characters += text.length();
        if (hasUserInfoOrAnchor(text, work) || hasSecretLikeRun(document, from, to, text, work) || namesACredential(text, names, work)) {
            return true;
        }
        String decoded = text;
        for (int pass = 0; pass < 3; pass++) {
            String next = decoded(decoded, work);
            if (next.equals(decoded)) {
                break;
            }
            decoded = next;
            if (hasUserInfoOrAnchor(decoded, work) || hasSecretLikeRun(decoded, 0, decoded.length(), decoded, work) || namesACredential(decoded, names, work)) {
                return true;
            }
        }
        return false;
    }

    // a "-----BEGIN" looked at with no "-----END" after it before the failing line, or either on the failing line
    private static boolean insidePemBlock(String document, int from, int failingStart, int to, Work work) {
        int begin = -1;
        int end = -1;
        for (int i = from; i < to; i++) {
            work.characters++;
            if (document.startsWith(PEM_BEGIN, i)) {
                begin = i;
            } else if (document.startsWith(PEM_END, i)) {
                end = i;
            }
        }
        return begin >= 0 && (end < begin || begin >= failingStart) || end >= failingStart;
    }

    /**
     * A run of base64, base64url, base32 or hex characters at least {@link #SECRET_RUN_CHARACTERS} long with upper case
     * letters and digits, a longer run of hex digits alone, or exactly that many hex digits on a line that names no hash.
     * 64 is the length of a PEM body line, so a line inside a key is caught even when the key's name is out of reach; a
     * UUID (36) or a SHA-1 (40), a SHA-256 (64) named as one, and long words and lower-case paths stay out. A run that
     * reaches an end of the part looked at is followed into the document, a bounded distance.
     */
    private static boolean hasSecretLikeRun(String text, int from, int to, String line, Work work) {
        int start = from;
        int earliest = Math.max(0, from - SECRET_RUN_CHARACTERS);
        while (start > earliest && isRunCharacter(text.charAt(start - 1))) {
            start--;
        }
        int end = to;
        int latest = Math.min(text.length(), to + SECRET_RUN_CHARACTERS);
        while (end < latest && isRunCharacter(text.charAt(end))) {
            end++;
        }
        work.characters += end - start;
        int length = 0;
        boolean upper = false;
        boolean digit = false;
        boolean hexOnly = true;
        for (int i = start; i <= end; i++) {
            char c = i < end ? text.charAt(i) : ' ';
            if (isRunCharacter(c)) {
                length++;
                upper |= c >= 'A' && c <= 'Z';
                digit |= c >= '0' && c <= '9';
                hexOnly &= c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
            } else {
                if (hexOnly && length == SECRET_RUN_CHARACTERS) {
                    if (!namesAHash(line, work)) {
                        return true;
                    }
                } else if (length >= SECRET_RUN_CHARACTERS && upper && digit || length > SECRET_RUN_CHARACTERS && hexOnly) {
                    return true;
                }
                length = 0;
                upper = digit = false;
                hexOnly = true;
            }
        }
        return false;
    }

    private static boolean isRunCharacter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '+' || c == '/' || c == '=' || c == '-' || c == '_' || c == '.';
    }

    // whether the failing line can be part of the value that starts on line `line`: a quote or bracket opened on that
    // line is still open, or no line after it, up to the failing one, ends the value: a key indented no more than that
    // line's content (after any "- "), or a list item indented less, unless that line's value starts on the next
    // line; a less-indented value, such as a secret pasted with the wrong indentation, does not end it
    private static boolean partOfTheValueOf(String document, List<int[]> lines, int line, Scan scan, Work work) {
        int start = lines.get(line)[0];
        int end = lines.get(line)[1];
        if (scan.quoteOpenedAt >= 0 && scan.quoteOpenedAt <= end) {
            return true;
        }
        for (int i = 0; i < scan.depth; i++) {
            if (scan.open[i] >= start && scan.open[i] <= end) {
                return true;
            }
        }
        // the first line looked at may start in the middle of a line, whose indentation is unknown
        boolean wholeLine = start == 0 || document.charAt(start - 1) == '\n';
        int column = 0;
        if (wholeLine) {
            column = indentation(document, start, end, work);
            while (isListItem(document, start + column, end)) {
                column += 1 + indentation(document, start + column + 1, end, work);
            }
        }
        boolean valueBelow = wholeLine && valueStartsOnTheNextLine(document, start, end);
        int failing = lines.size() - 1;
        for (int next = line + 1; next <= failing; next++) {
            int nextStart = lines.get(next)[0];
            int nextEnd = lines.get(next)[1];
            int indentation = indentation(document, nextStart, nextEnd, work);
            int content = nextStart + indentation;
            if (next < failing && (content >= nextEnd || document.charAt(content) == '#' || document.charAt(content) == '\r')) {
                continue;
            }
            if (indentation <= column && startsAKey(document, content, nextEnd, work) || !valueBelow && indentation < column && isListItem(document, content, nextEnd)) {
                return false;
            }
        }
        return true;
    }

    // the line ends in a colon, or a colon and a | or > block indicator, with only a comment after it
    private static boolean valueStartsOnTheNextLine(String document, int start, int end) {
        int last = end;
        for (int i = start + 1; i < end; i++) {
            if (document.charAt(i) == '#' && Character.isWhitespace(document.charAt(i - 1))) {
                last = i;
                break;
            }
        }
        while (last > start && Character.isWhitespace(document.charAt(last - 1))) {
            last--;
        }
        int indicators = 0;
        while (last > start && indicators < 2 && "+-0123456789".indexOf(document.charAt(last - 1)) >= 0) {
            last--;
            indicators++;
        }
        if (last > start && (document.charAt(last - 1) == '|' || document.charAt(last - 1) == '>')) {
            last--;
            while (last > start && Character.isWhitespace(document.charAt(last - 1))) {
                last--;
            }
        } else if (indicators > 0) {
            return false;
        }
        return last > start && document.charAt(last - 1) == ':';
    }

    private static int indentation(String document, int start, int end, Work work) {
        int i = start;
        while (i < end && (document.charAt(i) == ' ' || document.charAt(i) == '\t')) {
            i++;
        }
        work.characters += i - start;
        return i - start;
    }

    private static boolean isListItem(String document, int content, int end) {
        return content < end && document.charAt(content) == '-' && (content + 1 == end || Character.isWhitespace(document.charAt(content + 1)));
    }

    // a YAML or JSON key at the start of the line's content: "name": , 'name': , name: or a ? complex key
    private static boolean startsAKey(String document, int content, int end, Work work) {
        if (content >= end) {
            return false;
        }
        char first = document.charAt(content);
        if (first == '?') {
            return content + 1 == end || Character.isWhitespace(document.charAt(content + 1));
        }
        int i = content;
        if (first == '"' || first == '\'') {
            i++;
            while (i < end && document.charAt(i) != first) {
                i += first == '"' && document.charAt(i) == '\\' ? 2 : 1;
            }
            i++;
            while (i < end && (document.charAt(i) == ' ' || document.charAt(i) == '\t')) {
                i++;
            }
            work.characters += i - content;
            return i < end && document.charAt(i) == ':';
        }
        if ("-:,[]{}#&*!|>%@`".indexOf(first) >= 0) {
            return false;
        }
        for (; i < end; i++) {
            work.characters++;
            char c = document.charAt(i);
            if (c == ':' && (i + 1 == end || Character.isWhitespace(document.charAt(i + 1)))) {
                return true;
            }
            if (",[]{}".indexOf(c) >= 0 || c == '#' && Character.isWhitespace(document.charAt(i - 1))) {
                return false;
            }
        }
        return false;
    }

    // the quote and brackets still open where the failing line starts, read from the start of what is looked at
    private static final class Scan {
        int quoteOpenedAt = -1;
        int[] open = new int[16];
        int depth;

        static Scan of(String document, int from, int to, Work work) {
            Scan scan = new Scan();
            char quote = 0;
            boolean tokenStart = true;
            char previous = '\n';
            for (int i = from; i < to; i++) {
                work.characters++;
                char c = document.charAt(i);
                if (quote == '"') {
                    if (c == '\\') {
                        i++;
                    } else if (c == '"') {
                        quote = 0;
                    }
                    previous = c;
                    tokenStart = false;
                    continue;
                }
                if (quote == '\'') {
                    if (c == '\'' && i + 1 < to && document.charAt(i + 1) == '\'') {
                        i++;
                    } else if (c == '\'') {
                        quote = 0;
                    }
                    previous = c;
                    tokenStart = false;
                    continue;
                }
                if (c == '#' && Character.isWhitespace(previous)) {
                    while (i + 1 < to && document.charAt(i + 1) != '\n') {
                        i++;
                        work.characters++;
                    }
                    continue;
                }
                if ((c == '"' || c == '\'') && tokenStart) {
                    quote = c;
                    scan.quoteOpenedAt = i;
                    continue;
                }
                if (c == '[' || c == '{') {
                    if (scan.depth == scan.open.length) {
                        scan.open = Arrays.copyOf(scan.open, scan.depth * 2);
                    }
                    scan.open[scan.depth++] = i;
                } else if ((c == ']' || c == '}') && scan.depth > 0) {
                    scan.depth--;
                }
                tokenStart = Character.isWhitespace(c) || c == ':' || c == ',' || c == '[' || c == '{' || c == '?';
                previous = c;
            }
            if (quote == 0) {
                scan.quoteOpenedAt = -1;
            }
            return scan;
        }
    }

    // the credential names: those matched anywhere in a name, and the short ones matched only as a whole word or a
    // part of a camelCase, snake_case, kebab-case or dotted name, so "sig" does not match "design"
    private static final class Names {
        final Set<String> anywhere = new LinkedHashSet<>();
        final Set<String> wholeWords = new LinkedHashSet<>(WHOLE_WORD_NAMES);
    }

    private static Names credentialNames(Set<String> configured) {
        Names names = new Names();
        for (Set<String> list : List.of(FixtureRedactor.defaultSensitiveHeaders(), FixtureRedactor.defaultSensitiveQueryParams(), ConfigurationProperties.sensitiveNameSubstrings(), MORE_CREDENTIAL_NAMES, configured == null ? Set.<String>of() : configured)) {
            for (String name : list) {
                String normalised = withoutSeparators(name.toLowerCase(Locale.ROOT));
                if (normalised.isEmpty() || normalised.equals("key") || names.wholeWords.contains(normalised)) {
                    continue;
                }
                (normalised.length() < SHORT_NAME_CHARACTERS ? names.wholeWords : names.anywhere).add(normalised);
            }
        }
        return names;
    }

    private static boolean namesACredential(String text, Names names, Work work) {
        String folded = folded(text, work);
        String joined = withoutSeparators(folded.toLowerCase(Locale.ROOT));
        work.characters += (long) joined.length() * (names.anywhere.size() + 1);
        for (String name : names.anywhere) {
            if (joined.contains(name)) {
                return true;
            }
        }
        return anyPart(folded, (part, previous) -> isCredentialWord(part, previous, names));
    }

    private static boolean namesAHash(String line, Work work) {
        return anyPart(folded(line, work), (part, previous) -> HASH_NAMES.contains(part));
    }

    // each word, split into the parts of a camelCase name; the word before is kept across spaces and -, _ or .
    private static boolean anyPart(String folded, BiPredicate<String, String> test) {
        String previous = null;
        int i = 0;
        while (i < folded.length()) {
            char c = folded.charAt(i);
            if (!Character.isLetterOrDigit(c)) {
                if (c != ' ' && c != '\t' && c != '-' && c != '_' && c != '.') {
                    previous = null;
                }
                i++;
                continue;
            }
            int end = i + 1;
            while (end < folded.length() && Character.isLetterOrDigit(folded.charAt(end)) && !startsANamePart(folded, end)) {
                end++;
            }
            String part = folded.substring(i, end).toLowerCase(Locale.ROOT);
            if (test.test(part, previous)) {
                return true;
            }
            previous = part;
            i = end;
        }
        return false;
    }

    private static boolean startsANamePart(String text, int i) {
        char c = text.charAt(i);
        char before = text.charAt(i - 1);
        return Character.isUpperCase(c) && (Character.isLowerCase(before) || Character.isDigit(before)
            || Character.isUpperCase(before) && i + 1 < text.length() && Character.isLowerCase(text.charAt(i + 1)));
    }

    // "key" counts after a word that makes it a secret (api key, privateKey, x-api-key), but not alone or after a word
    // that names what it keys (Kafka's message key, a partition key); a word ending in "key" counts unless it is such
    // a word too, or an ordinary word like "monkey"
    private static boolean isCredentialWord(String part, String previous, Names names) {
        if (names.wholeWords.contains(part)) {
            return true;
        }
        // a short name also inside a lower-case compound, such as dbpass, urlsig or dbpassval, but not inside an
        // ordinary word such as passenger or bypass; sig and otp, common inside words (design, footprint), only at an end
        boolean[] ordinary = null;
        for (String name : names.wholeWords) {
            if (name.length() >= SHORT_NAME_CHARACTERS || part.length() <= name.length()) {
                continue;
            }
            for (int at = part.indexOf(name); at >= 0; at = part.indexOf(name, at + 1)) {
                if (at == 0 || at + name.length() == part.length() || !ONLY_AT_AN_END.contains(name)) {
                    if (ordinary == null) {
                        ordinary = ordinaryWordsIn(part);
                    }
                    if (!allTrue(ordinary, at, at + name.length())) {
                        return true;
                    }
                }
            }
        }
        String singular = part.endsWith("keys") ? part.substring(0, part.length() - 1) : part;
        if (singular.equals("key")) {
            return previous != null && !HARMLESS_KEY_QUALIFIERS.contains(previous);
        }
        return singular.endsWith("key") && !WORDS_ENDING_IN_KEY.contains(singular)
            && !HARMLESS_KEY_QUALIFIERS.contains(singular.substring(0, singular.length() - 3));
    }

    // which characters of the word belong to an ordinary word that holds a short name
    private static boolean[] ordinaryWordsIn(String part) {
        boolean[] ordinary = new boolean[part.length()];
        for (List<String> words : List.of(ORDINARY_WORD_STARTS, ORDINARY_WORDS_WITH_A_NAME)) {
            for (String word : words) {
                for (int at = part.indexOf(word); at >= 0; at = part.indexOf(word, at + 1)) {
                    Arrays.fill(ordinary, at, at + word.length(), true);
                }
            }
        }
        return ordinary;
    }

    private static boolean allTrue(boolean[] values, int from, int to) {
        for (int i = from; i < to; i++) {
            if (!values[i]) {
                return false;
            }
        }
        return true;
    }

    // accents and compatibility forms folded, and invisible characters dropped, keeping the case of each letter
    private static String folded(String text, Work work) {
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKD);
        work.characters += folded.length();
        StringBuilder out = new StringBuilder(folded.length());
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            int type = Character.getType(c);
            if (type != Character.NON_SPACING_MARK && type != Character.FORMAT) {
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
