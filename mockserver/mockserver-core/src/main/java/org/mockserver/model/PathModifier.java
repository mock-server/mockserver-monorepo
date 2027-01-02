package org.mockserver.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.mockserver.configuration.Configuration;
import org.mockserver.matchers.MatchingTimeoutExecutor;

import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.mockserver.model.NottableString.string;

public class PathModifier extends ObjectWithJsonToString {

    private int hashCode;
    private String regex;
    @JsonIgnore
    private Pattern pattern;
    private String substitution;

    public String getRegex() {
        return regex;
    }

    /**
     * <p>
     * The regex value to use to modify matching substrings, if multiple matches are found they will all be modified with the substitution
     * for full details of supported regex syntax see: http://docs.oracle.com/javase/7/docs/technotes/guides/security/SunProviders.html
     * </p>
     * <p>
     * If a null or empty substitution string is provided the regex pattern will be used to remove any substring matching the regex
     * </p>
     * <p>
     * For example:
     * </p>
     * <pre>
     * regex: ^/(.+)/(.+)$
     * substitution: /prefix/$1/infix/$2/postfix
     * then: /some/path &#61;&gt; /prefix/some/infix/path/postfix
     * or: /some/longer/path &#61;&gt; /prefix/some/infix/longer/path/postfix
     * </pre>
     *
     * @param regex regex value to match on
     */
    public PathModifier withRegex(String regex) {
        this.regex = regex;
        this.hashCode = 0;
        return this;
    }

    public String getSubstitution() {
        return substitution;
    }

    /**
     * <p>
     * The pattern to substitute for the matched regex, matching groups are supported using $ followed by the group number for example $1
     * </p>
     * <p>
     * If a null or empty substitution string is provided the regex pattern will be used to remove any substring matching the regex
     * </p>
     *
     * @param substitution the value to substitute for the regex
     */
    public PathModifier withSubstitution(String substitution) {
        this.substitution = substitution;
        this.hashCode = 0;
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        if (hashCode() != o.hashCode()) {
            return false;
        }
        if (!super.equals(o)) {
            return false;
        }
        PathModifier that = (PathModifier) o;
        return Objects.equals(regex, that.regex) &&
            Objects.equals(substitution, that.substitution);
    }

    @Override
    public int hashCode() {
        if (hashCode == 0) {
            hashCode = Objects.hash(super.hashCode(), regex, substitution);
        }
        return hashCode;
    }

    /**
     * Why {@link #getRegex()} does not compile, or null when it compiles or is not set. A regex that compiles is kept,
     * so matching a request does not compile it again.
     */
    @JsonIgnore
    public PatternSyntaxException regexProblem() {
        try {
            getPattern();
            return null;
        } catch (PatternSyntaxException invalid) {
            return invalid;
        }
    }

    @JsonIgnore
    private Pattern getPattern() {
        if (pattern == null && regex != null) {
            pattern = Pattern.compile(regex);
        }
        return pattern;
    }

    public NottableString update(NottableString path) {
        return string(update(path.getValue()), path.isNot());
    }

    public NottableString update(NottableString path, long timeoutMillis) {
        return string(update(path.getValue(), timeoutMillis), path.isNot());
    }

    public String update(String path) {
        return update(path, (Configuration) null);
    }

    /**
     * As {@link #update(String)}, under {@code configuration}'s regex matching timeout, or the static default
     * when {@code configuration} is null.
     */
    public String update(String path, Configuration configuration) {
        return update(path, MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration));
    }

    /**
     * As {@link #update(String)}, under the regex matching timeout {@code timeoutMillis}: a regex that
     * exceeds it is stopped and the path is left unchanged.
     */
    public String update(String path, long timeoutMillis) {
        Pattern pattern = getPattern();
        if (pattern != null && path != null) {
            String replacement = substitution != null ? substitution : "";
            return MatchingTimeoutExecutor.applyRegexWithTimeout(timeoutMillis, "path modifier", pattern, path,
                text -> pattern.matcher(text).replaceAll(replacement), path);
        }
        return path;
    }

}
