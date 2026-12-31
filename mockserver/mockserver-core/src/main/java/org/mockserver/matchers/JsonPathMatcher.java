package org.mockserver.matchers;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.JsonPathException;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.NottableDateTimeString;

import java.util.Collection;
import java.util.concurrent.Callable;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.slf4j.event.Level.DEBUG;

/**
 * See https://github.com/json-path/JsonPath
 *
 * @author jamesdbloom
 */
public class JsonPathMatcher extends BodyMatcher<String> {
    private static final String[] EXCLUDED_FIELDS = {"mockServerLogger", "jsonPath", "readsOnly", "mayRunRegex"};
    private final MockServerLogger mockServerLogger;
    private final String matcher;
    private JsonPath jsonPath;
    // Jayway's append() writes to the document it reads, so a path that may call it must never read a
    // document shared with other matchers; any mention of the name opts the path out of sharing.
    private final boolean readsOnly;
    // decided once here, so a path with no =~ filter pays nothing for the regex timeout
    private final boolean mayRunRegex;
    // null for a plain JSONPath body, which then runs exactly the code it did before date-time comparisons
    private final NottableDateTimeString dateTime;

    JsonPathMatcher(MockServerLogger mockServerLogger, String matcher) {
        this(mockServerLogger, matcher, null);
    }

    /**
     * @param dateTime when not null, the body matches only when a value the JSONPath selects is a
     *                 date-time that satisfies it
     */
    JsonPathMatcher(MockServerLogger mockServerLogger, String matcher, NottableDateTimeString dateTime) {
        this.mockServerLogger = mockServerLogger;
        this.matcher = matcher;
        this.dateTime = dateTime;
        this.readsOnly = matcher == null || !matcher.contains("append");
        this.mayRunRegex = JsonPathRegexTimeout.mayRunRegex(matcher);
        if (isNotBlank(matcher)) {
            try {
                jsonPath = JsonPath.compile(matcher);
            } catch (Throwable throwable) {
                if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(DEBUG)) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(DEBUG)
                            .setMessageFormat("error while creating xpath expression for [" + matcher + "] assuming matcher not xpath - " + throwable.getMessage())
                            .setArguments(throwable)
                    );
                }
            }
        }
    }

    public boolean matches(final MatchDifference context, final String matched) {
        return matches(context, matched, null);
    }

    /**
     * Match reading the document {@code parsedBodyCache} holds for the scan in progress, so a body
     * matched against many JSONPath expectations is parsed once rather than once per expectation.
     */
    boolean matches(final MatchDifference context, final String matched, final ParsedBodyCache parsedBodyCache) {
        boolean result = false;
        boolean alreadyLoggedMatchFailure = false;
        long undecidedMark = mayRunRegex ? MatchIndeterminacy.mark() : 0L;

        if (jsonPath == null) {
            if (context != null) {
                context.addDifference(mockServerLogger, "json path match failed expected:{}found:{}failed because:{}", "null", matched, "json path matcher was null");
                alreadyLoggedMatchFailure = true;
            }
        } else if (matcher.equals(matched) && dateTime == null) {
            result = true;
        } else if (matched != null) {
            try {
                Object jsonPathResult = evaluate(matched, parsedBodyCache);
                if (dateTime != null) {
                    result = anySelectedValueIsMatchingDateTime(jsonPathResult);
                    if (!result && context != null) {
                        context.addDifference(mockServerLogger, "json path match failed expected:{}found:{}failed because:{}", matcher, matched, "no value the json path selected is a date-time " + dateTime.getValue());
                        alreadyLoggedMatchFailure = true;
                    }
                } else if (jsonPathResult instanceof Collection) {
                    result = !((Collection<?>) jsonPathResult).isEmpty();
                } else {
                    result = jsonPathResult != null;
                }
            } catch (Throwable throwable) {
                // JsonPath reports a body that is not JSON, or a path it does not find, with its own exceptions
                if (!(throwable instanceof JsonPathException) && !(throwable instanceof IllegalArgumentException)) {
                    return CaughtMatchFailure.undecided(mockServerLogger, context, throwable, "json path", matcher, matched);
                }
                if (context != null) {
                    context.addDifference(mockServerLogger, throwable, "json path match failed expected:{}found:{}failed because:{}", matcher, matched, throwable.getMessage());
                    alreadyLoggedMatchFailure = true;
                }
            }
        }

        if (mayRunRegex && MatchIndeterminacy.since(undecidedMark)) {
            if (context != null) {
                context.addDifference(mockServerLogger, "json path match failed expected:{}found:{}failed because:{}", matcher, matched, "json path regex filter exceeded the regex matching timeout");
            }
            return false;
        }
        if (!result && !alreadyLoggedMatchFailure && context != null) {
            context.addDifference(mockServerLogger, "json path match failed expected:{}found:{}failed because:{}", matcher, matched, "json path did not evaluate to truthy");
        }

        return not != result;
    }

    /**
     * A definite path such as {@code $.created} selects one value and an indefinite one such as
     * {@code $..created} a list: the body matches when any selected value is a matching date-time. A
     * string is read as written and a whole number as epoch seconds or millis; any other value is not a
     * date-time.
     */
    private boolean anySelectedValueIsMatchingDateTime(Object jsonPathResult) {
        if (jsonPathResult instanceof Collection) {
            for (Object value : (Collection<?>) jsonPathResult) {
                if (isMatchingDateTime(value)) {
                    return true;
                }
            }
            return false;
        }
        return isMatchingDateTime(jsonPathResult);
    }

    private boolean isMatchingDateTime(Object value) {
        String text;
        if (value instanceof String) {
            text = (String) value;
        } else if (value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger) {
            text = value.toString();
        } else {
            return false;
        }
        return dateTime.matches(mockServerLogger, null, text);
    }

    /**
     * Read the path from {@code matched}; package-private so a test can make the read fail.
     */
    Object evaluate(String matched, ParsedBodyCache parsedBodyCache) throws Exception {
        return mayRunRegex ? readWithinRegexTimeout(matched, parsedBodyCache) : read(matched, parsedBodyCache);
    }

    private Object read(String matched, ParsedBodyCache parsedBodyCache) {
        // JsonPath.read(String) rejects an empty string, parses with the default configuration's
        // provider, then reads the document with that configuration: the same read, with the parse
        // shared. An empty body keeps the original call so it keeps its original error.
        if (parsedBodyCache == null || !readsOnly || matched.isEmpty()) {
            return jsonPath.read(matched);
        }
        Configuration configuration = Configuration.defaultConfiguration();
        return jsonPath.read(parsedBodyCache.jsonPathDocument(matched, configuration.jsonProvider()), configuration);
    }

    /**
     * {@link #read} under the regex matching timeout. A timed-out read is recorded as undecided and
     * returns {@code null}. The shared document is parsed on this thread, which owns the cache.
     */
    private Object readWithinRegexTimeout(String matched, ParsedBodyCache parsedBodyCache) throws Exception {
        long timeoutMillis = MatchingTimeoutExecutor.regexMatchingTimeoutMillis(mockServerLogger != null ? mockServerLogger.getConfiguration() : null);
        if (timeoutMillis <= 0) {
            return read(matched, parsedBodyCache);
        }
        Callable<Object> task;
        if (parsedBodyCache == null || !readsOnly || matched.isEmpty()) {
            task = () -> jsonPath.read(matched);
        } else {
            Configuration configuration = Configuration.defaultConfiguration();
            Object document = parsedBodyCache.jsonPathDocument(matched, configuration.jsonProvider());
            task = () -> jsonPath.read(document, configuration);
        }
        return MatchingTimeoutExecutor.callWithTimeout(task, timeoutMillis, null, fired -> {
            String abbreviated = MatchingTimeoutExecutor.abbreviatePattern(matcher);
            MatchingTimeoutExecutor.logRegexTimeout(mockServerLogger, "json path regex filter", fired, abbreviated, abbreviated);
        });
    }

    public boolean isBlank() {
        return StringUtils.isBlank(matcher);
    }

    @Override
    @JsonIgnore
    protected String[] fieldsExcludedFromEqualsAndHashCode() {
        return EXCLUDED_FIELDS;
    }

}
