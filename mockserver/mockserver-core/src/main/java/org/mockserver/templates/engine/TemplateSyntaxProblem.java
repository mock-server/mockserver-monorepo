package org.mockserver.templates.engine;

/**
 * Where a template fails to parse: its line, and its column when the engine gives one, each counted from 1, or 0 when
 * unknown. It never holds the engine's message, which can quote the template.
 */
public record TemplateSyntaxProblem(int line, int column) {

    /**
     * A longer template is not checked when it is saved; it still fails, as before, when it is rendered.
     */
    public static final int MAX_CHECKED_CHARACTERS = 512 * 1024;

    public static final TemplateSyntaxProblem UNLOCATED = new TemplateSyntaxProblem(0, 0);

    public TemplateSyntaxProblem {
        line = Math.max(0, line);
        column = Math.max(0, column);
    }

    /**
     * The first {@code line N} and {@code column N} an engine's message states, such as {@code at line 3, column 7} or
     * {@code @ line 3}; read without a regex, so linear in the length of the message.
     */
    public static TemplateSyntaxProblem fromMessage(String message) {
        if (message == null) {
            return UNLOCATED;
        }
        return new TemplateSyntaxProblem(numberAfter(message, "line "), numberAfter(message, "column "));
    }

    private static int numberAfter(String message, String word) {
        int at = message.indexOf(word);
        if (at < 0) {
            return 0;
        }
        int number = 0;
        for (int i = at + word.length(); i < message.length() && i < at + word.length() + 9 && message.charAt(i) >= '0' && message.charAt(i) <= '9'; i++) {
            number = number * 10 + (message.charAt(i) - '0');
        }
        return number;
    }

    /**
     * {@code at line 3, column 7}, {@code at line 3}, or empty when the line is unknown.
     */
    public String where() {
        if (line == 0) {
            return "";
        }
        return " at line " + line + (column > 0 ? ", column " + column : "");
    }
}
