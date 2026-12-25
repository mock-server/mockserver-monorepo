package org.mockserver.matchers;

import java.util.function.Supplier;

/**
 * Bounds a Jayway JSONPath evaluation by the regex matching timeout when the path can run a regex.
 * Jayway evaluates a {@code =~} filter with {@link java.util.regex.Pattern} on the strings it reads from
 * the document, so the regex cannot be stopped part-way: the caller gets its answer at the timeout,
 * and the evaluator thread runs on to the end, as for XPath. A path with no {@code =~} runs inline.
 */
public final class JsonPathRegexTimeout {

    private JsonPathRegexTimeout() {
    }

    /**
     * @return {@code true} when {@code path} may contain a regex filter; {@code =~} is the only JSONPath
     * operator that runs a regex, and Jayway reads it only as those two adjacent characters
     */
    public static boolean mayRunRegex(String path) {
        return path != null && path.contains("=~");
    }

    /**
     * Run {@code read}, the JSONPath {@code path} read outside request matching, under {@code timeoutMillis}
     * when the path may run a regex.
     *
     * @return the read's result, or {@code null} when the timeout fires or the evaluator pool stays saturated
     */
    public static Object read(String path, long timeoutMillis, String description, Supplier<Object> read) {
        return read(path, timeoutMillis, description, read, null);
    }

    /**
     * As {@link #read(String, long, String, Supplier)}, returning {@code onTimeout} when the timeout fires
     * or the evaluator pool stays saturated, so a caller can tell an undecided read from an empty one.
     */
    public static Object read(String path, long timeoutMillis, String description, Supplier<Object> read, Object onTimeout) {
        if (timeoutMillis <= 0 || !mayRunRegex(path)) {
            return read.get();
        }
        return MatchingTimeoutExecutor.callOutsideMatchingWithTimeout(timeoutMillis, description, path, read::get, onTimeout);
    }
}
