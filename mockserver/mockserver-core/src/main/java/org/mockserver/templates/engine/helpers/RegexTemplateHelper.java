package org.mockserver.templates.engine.helpers;

import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.matchers.MatchingTimeoutExecutor;

import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Regular expression helpers for templates: test for a match, replace all
 * matches, and extract a capture group from the first match.
 * <p>
 * The pattern and the input can both come from the request, so each helper runs
 * under the regex matching timeout: a regex that exceeds it is stopped, and the
 * helper returns its no-match result.
 */
public class RegexTemplateHelper {

    private final LongSupplier timeoutMillis;

    public RegexTemplateHelper() {
        this(ConfigurationProperties::regexMatchingTimeoutMillis);
    }

    public RegexTemplateHelper(LongSupplier timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    /**
     * Returns {@code true} if the pattern is found anywhere within the input, and
     * {@code false} when it is not or the regex exceeds the matching timeout.
     */
    public boolean matches(String input, String pattern) {
        if (input == null || pattern == null) {
            return false;
        }
        Pattern compiled = Pattern.compile(pattern);
        return MatchingTimeoutExecutor.applyRegexWithTimeout(timeoutMillis.getAsLong(), "template regex.matches", compiled, input,
            text -> compiled.matcher(text).find(), Boolean.FALSE);
    }

    /**
     * Replaces every match of the pattern in the input with the replacement. When the
     * regex exceeds the matching timeout the input is returned unchanged.
     */
    public String replaceAll(String input, String pattern, String replacement) {
        if (input == null || pattern == null) {
            return input != null ? input : "";
        }
        Pattern compiled = Pattern.compile(pattern);
        String replacementOrEmpty = replacement != null ? replacement : "";
        return MatchingTimeoutExecutor.applyRegexWithTimeout(timeoutMillis.getAsLong(), "template regex.replaceAll", compiled, input,
            text -> compiled.matcher(text).replaceAll(replacementOrEmpty), input);
    }

    /**
     * Returns the given capture group from the first match of the pattern in the
     * input, or an empty string if there is no match, the group is absent, or the
     * regex exceeds the matching timeout. Group {@code 0} is the entire match.
     */
    public String group(String input, String pattern, int group) {
        if (input == null || pattern == null || group < 0) {
            return "";
        }
        Pattern compiled = Pattern.compile(pattern);
        return MatchingTimeoutExecutor.applyRegexWithTimeout(timeoutMillis.getAsLong(), "template regex.group", compiled, input,
            text -> {
                Matcher matcher = compiled.matcher(text);
                if (matcher.find() && group <= matcher.groupCount()) {
                    String result = matcher.group(group);
                    return result != null ? result : "";
                }
                return "";
            }, "");
    }

    @Override
    public String toString() {
        return "RegexTemplateHelper";
    }
}
