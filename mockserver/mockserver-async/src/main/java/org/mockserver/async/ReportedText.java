package org.mockserver.async;

/**
 * Cuts text a spec controls, such as channel and message names, before it goes into a response, a failure message or
 * a log line, so that text repeated once per message cannot make them grow with the spec's size times its messages.
 */
public final class ReportedText {

    /** Longest channel, message or context name kept in a report, failure message or log line. */
    public static final int MAX_NAME_LENGTH = 200;
    /** Longest validation-issue context kept: a short prefix and a name already cut to {@link #MAX_NAME_LENGTH}. */
    public static final int MAX_CONTEXT_LENGTH = MAX_NAME_LENGTH + 100;
    /** Most failed publishes or deliveries reported one by one per publish cycle; the rest are counted. */
    public static final int MAX_REPORTED_FAILURES = 10;

    private ReportedText() {
    }

    /** {@code value} cut to at most {@code limit} characters, followed by its full length when cut. */
    public static String cut(String value, int limit) {
        if (value == null || value.length() <= limit) {
            return value;
        }
        return value.substring(0, limit) + "...(" + value.length() + " chars)";
    }

    /** {@code name} cut to {@link #MAX_NAME_LENGTH}. */
    public static String name(String name) {
        return cut(name, MAX_NAME_LENGTH);
    }
}
