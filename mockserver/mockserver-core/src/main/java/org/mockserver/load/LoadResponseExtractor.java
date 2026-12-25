package org.mockserver.load;

import org.mockserver.configuration.Configuration;
import org.mockserver.matchers.JsonPathRegexTimeout;
import org.mockserver.matchers.MatchingTimeoutExecutor;
import org.mockserver.model.HttpResponse;

import java.util.Collection;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared response-extraction primitives used by both {@link LoadCapture} (cross-step correlation) and
 * {@link LoadCheck} (per-step response assertions). Factored out so the two features share ONE
 * extraction implementation (JSONPath / header / body-regex / status) rather than each carrying its
 * own copy.
 *
 * <p>Every method is null-safe and returns {@code null} on "nothing to extract" (null response, blank
 * expression, empty body, no match). Callers decide what a {@code null} means (a capture falls back to
 * its default; a check treats it as the observed value for its comparator). A malformed JSONPath or
 * regex may still throw — the caller is expected to run these best-effort inside a {@code try/catch} so
 * a bad expression never breaks the load dispatch path.
 */
public final class LoadResponseExtractor {

    private LoadResponseExtractor() {
    }

    /**
     * Evaluate {@code expression} as a Jayway JSONPath over the response body and render the result as
     * a plain string (see {@link #stringifyJsonPath(Object)}). Returns {@code null} when the response,
     * expression or body is blank.
     */
    public static String jsonPath(HttpResponse response, String expression) {
        return jsonPath(response, expression, (Configuration) null);
    }

    /**
     * As {@link #jsonPath(HttpResponse, String)}, with a {@code =~} regex filter bounded by {@code configuration}'s
     * regex matching timeout, or the static default when {@code configuration} is null.
     */
    public static String jsonPath(HttpResponse response, String expression, Configuration configuration) {
        return jsonPath(response, expression, MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration));
    }

    /**
     * As {@link #jsonPath(HttpResponse, String)}, with a {@code =~} regex filter bounded by
     * {@code regexMatchingTimeoutMillis}; a read that passes it extracts nothing.
     */
    public static String jsonPath(HttpResponse response, String expression, long regexMatchingTimeoutMillis) {
        Object result = jsonPathOrUndecided(response, expression, regexMatchingTimeoutMillis);
        return result == UNDECIDED ? null : (String) result;
    }

    /**
     * Returned by {@link #jsonPathOrUndecided} when a {@code =~} filter passed the regex matching timeout.
     */
    static final Object UNDECIDED = new Object();

    /**
     * As {@link #jsonPath(HttpResponse, String, long)}, but {@link #UNDECIDED} rather than {@code null}
     * when a {@code =~} filter passed the timeout, so a check can fail instead of seeing an absent value.
     */
    static Object jsonPathOrUndecided(HttpResponse response, String expression, long regexMatchingTimeoutMillis) {
        if (response == null || isBlank(expression)) {
            return null;
        }
        String body = response.getBodyAsText();
        if (isBlank(body)) {
            return null;
        }
        Object result = JsonPathRegexTimeout.read(expression, regexMatchingTimeoutMillis, "load response jsonPath",
            () -> com.jayway.jsonpath.JsonPath.compile(expression).read(body), UNDECIDED);
        return result == UNDECIDED ? UNDECIDED : stringifyJsonPath(result);
    }

    /**
     * Return the first value of the named response header, or {@code null} when the response, name or
     * header value is blank.
     */
    public static String header(HttpResponse response, String name) {
        if (response == null || isBlank(name)) {
            return null;
        }
        String header = response.getFirstHeader(name);
        return isBlank(header) ? null : header;
    }

    /**
     * Match {@code pattern} as a regex over the response body string and return capture group 1, or
     * {@code null} when there is no match (or no group 1).
     */
    public static String regexGroup1(HttpResponse response, String pattern) {
        return regexGroup1(response, pattern, (Configuration) null);
    }

    /**
     * As {@link #regexGroup1(HttpResponse, String)}, bounded by {@code configuration}'s regex matching timeout,
     * or the static default when {@code configuration} is null.
     */
    public static String regexGroup1(HttpResponse response, String pattern, Configuration configuration) {
        return regexGroup1(response, pattern, MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration));
    }

    /**
     * As {@link #regexGroup1(HttpResponse, String)}, bounded by {@code regexMatchingTimeoutMillis}.
     */
    public static String regexGroup1(HttpResponse response, String pattern, long regexMatchingTimeoutMillis) {
        if (response == null || isBlank(pattern)) {
            return null;
        }
        return regexGroup1(response, Pattern.compile(pattern), regexMatchingTimeoutMillis);
    }

    /**
     * As {@link #regexGroup1(HttpResponse, String, long)}, with a pattern compiled once in advance.
     */
    public static String regexGroup1(HttpResponse response, Pattern compiled, long regexMatchingTimeoutMillis) {
        if (response == null || compiled == null) {
            return null;
        }
        String body = response.getBodyAsText();
        if (isBlank(body)) {
            return null;
        }
        // the body comes from the system under load, so the regex runs under the regex matching timeout
        return MatchingTimeoutExecutor.applyRegexWithTimeout(regexMatchingTimeoutMillis, "load response extractor", compiled, body,
            text -> {
                Matcher matcher = compiled.matcher(text);
                return matcher.find() && matcher.groupCount() >= 1 ? matcher.group(1) : null;
            }, null);
    }

    /** Return the response status code as a string, or {@code null} when absent. */
    public static String status(HttpResponse response) {
        if (response == null || response.getStatusCode() == null) {
            return null;
        }
        return String.valueOf(response.getStatusCode());
    }

    /**
     * Render a JSONPath result as a plain string: a scalar becomes its {@code String.valueOf}; a
     * single-element collection (the common definite-path-returning-a-list case) is unwrapped to its
     * element; an empty collection is treated as no match. Mirrors {@code CaptureProcessor}.
     */
    public static String stringifyJsonPath(Object result) {
        if (result == null) {
            return null;
        }
        if (result instanceof Collection) {
            Collection<?> collection = (Collection<?>) result;
            if (collection.isEmpty()) {
                return null;
            }
            if (collection.size() == 1) {
                Object only = collection.iterator().next();
                return only != null ? String.valueOf(only) : null;
            }
        }
        return String.valueOf(result);
    }

    static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
