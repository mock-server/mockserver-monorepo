package org.mockserver.serialization.code;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads a .bru request file by the rules of Bruno's own grammar (bruToJson in @usebruno/lang) for the blocks an
 * export writes: dictionary pairs with bare or quoted keys and single-line or triple-quoted values, which Bruno
 * trims, and text blocks, which Bruno outdents by two spaces. It fails on every construct an export must never
 * write: an annotation, a disabled pair, a list value, a content type annotation, a repeated or any other block.
 */
final class BrunoFileReader {

    static final class Request {
        final Set<String> blocks = new LinkedHashSet<>();
        String name;
        String method;
        String url;
        final List<String[]> headers = new ArrayList<>();
        String body;
        String docs;
    }

    private static final Set<String> STANDARD_METHODS = Set.of("get", "post", "put", "delete", "patch", "options", "head", "connect", "trace");
    private static final Set<String> TEXT_BLOCKS = Set.of("body:json", "body:text", "docs");
    private static final String TRIPLE_QUOTE = "'''";

    private final String text;
    private int i;

    private BrunoFileReader(String text) {
        this.text = text;
    }

    static Request read(String text) {
        return new BrunoFileReader(text).file();
    }

    private Request file() {
        Request request = new Request();
        while (true) {
            // between blocks Bruno skips any whitespace
            while (i < text.length() && text.charAt(i) <= ' ') {
                i++;
            }
            if (i >= text.length()) {
                return request;
            }
            int start = i;
            while (i < text.length() && (Character.isLetter(text.charAt(i)) || text.charAt(i) == ':' || text.charAt(i) == '-')) {
                i++;
            }
            String block = text.substring(start, i);
            check(request.blocks.add(block), "block " + block + " appears once");
            if (TEXT_BLOCKS.contains(block)) {
                String content = textBlock();
                if (block.equals("docs")) {
                    request.docs = content;
                } else {
                    check(request.body == null, "one body block");
                    request.body = content;
                }
            } else if (block.equals("meta")) {
                for (String[] pair : dictionary()) {
                    if (pair[0].equals("name")) {
                        request.name = pair[1];
                    } else {
                        check(pair[0].equals("type") || pair[0].equals("seq"), "meta key " + pair[0]);
                    }
                }
            } else if (block.equals("headers")) {
                request.headers.addAll(dictionary());
            } else if (STANDARD_METHODS.contains(block) || block.equals("http")) {
                check(request.method == null, "one request block");
                request.method = block.equals("http") ? null : block;
                for (String[] pair : dictionary()) {
                    if (pair[0].equals("url")) {
                        request.url = pair[1];
                    } else {
                        check(block.equals("http") && pair[0].equals("method"), "request key " + pair[0]);
                        request.method = pair[1];
                    }
                }
                check(request.method != null, "a method");
            } else {
                throw new AssertionError("unexpected block " + block + " at " + start);
            }
        }
    }

    // dictionary = st* "{" st* pairlist? tagend
    private List<String[]> dictionary() {
        List<String[]> pairs = new ArrayList<>();
        skipSpacesAndTabs();
        expect("{");
        while (true) {
            check(i < text.length(), "dictionary is closed");
            if (atTagEnd()) {
                i = text.indexOf('}', i) + 1;
                return pairs;
            }
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || (c == '\r' && text.startsWith("\r\n", i))) {
                i++;
            } else {
                pairs.add(pair());
            }
        }
    }

    // pair = st* pairannotations st* (quoted_key | key) st* ":" st* value st*
    private String[] pair() {
        char first = text.charAt(i);
        check(first != '@', "no annotation at " + i);
        String key;
        if (first == '"' || (first == '~' && text.startsWith("~\"", i))) {
            i += first == '~' ? 2 : 1;
            StringBuilder quoted = new StringBuilder(first == '~' ? "~" : "");
            while (true) {
                check(i < text.length() && !atNewLine(), "quoted key is closed on its line");
                if (text.startsWith("\\\"", i)) {
                    quoted.append('"');
                    i += 2;
                } else if (text.charAt(i) == '"') {
                    i++;
                    break;
                } else {
                    quoted.append(text.charAt(i++));
                }
            }
            key = quoted.toString();
        } else {
            int start = i;
            while (i < text.length() && text.charAt(i) != ' ' && text.charAt(i) != '\t' && text.charAt(i) != ':' && !atNewLine()) {
                i++;
            }
            key = trimAsJavaScript(text.substring(start, i));
        }
        check(!key.startsWith("~"), "no disabled pair: " + key);
        check(!key.equals("__proto__"), "no key that Bruno's parser loses: " + key);
        skipSpacesAndTabs();
        expect(":");
        skipSpacesAndTabs();
        String value;
        int closing = text.startsWith(TRIPLE_QUOTE, i) ? text.indexOf(TRIPLE_QUOTE, i + 3) : -1;
        if (closing >= 0) {
            // multilinetextblock: every line of the content loses its first four characters
            List<String> lines = new ArrayList<>();
            for (String line : text.substring(i + 3, closing).split("\n", -1)) {
                lines.add(line.length() > 4 ? line.substring(4) : "");
            }
            value = String.join("\n", lines);
            i = closing + 3;
            skipSpacesAndTabs();
            check(!text.startsWith("@contentType(", i), "no content type annotation");
        } else {
            int start = i;
            while (i < text.length() && !atNewLine()) {
                i++;
            }
            value = text.substring(start, i);
            check(!trimAsJavaScript(value).equals("["), "no list value");
        }
        skipSpacesAndTabs();
        return new String[]{key, trimAsJavaScript(value)};
    }

    // block = name st* "{" nl* textblock tagend, outdented by two spaces
    private String textBlock() {
        skipSpacesAndTabs();
        expect("{");
        while (text.startsWith("\n", i) || text.startsWith("\r\n", i)) {
            i += text.charAt(i) == '\n' ? 1 : 2;
        }
        check(i < text.length() && text.charAt(i) != '}', "text block is not empty");
        int end = text.indexOf("\n}", i);
        check(end >= 0, "text block is closed");
        String content = text.substring(i, end > i && text.charAt(end - 1) == '\r' ? end - 1 : end);
        i = end + 2;
        List<String> lines = new ArrayList<>();
        for (String line : content.split("\r\n|\r|\n", -1)) {
            lines.add(line.startsWith("  ") ? line.substring(2) : line);
        }
        return String.join("\n", lines);
    }

    private boolean atTagEnd() {
        return text.startsWith("\n}", i) || text.startsWith("\r\n}", i);
    }

    private boolean atNewLine() {
        return text.charAt(i) == '\n' || text.startsWith("\r\n", i);
    }

    private void skipSpacesAndTabs() {
        while (i < text.length() && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
    }

    private void expect(String token) {
        check(text.startsWith(token, i), "expected " + token + " at " + i);
        i += token.length();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * {@code value} without the leading and trailing characters JavaScript's String.trim removes.
     */
    static String trimAsJavaScript(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isTrimmed(value.charAt(start))) {
            start++;
        }
        while (end > start && isTrimmed(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isTrimmed(char c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0xA0 || c == 0xFEFF
            || c == 0x2028 || c == 0x2029 || Character.getType(c) == Character.SPACE_SEPARATOR;
    }
}
