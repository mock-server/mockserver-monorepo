package org.mockserver.grpc;

import org.mockserver.configuration.Configuration;
import org.mockserver.matchers.MatchIndeterminacy;
import org.mockserver.matchers.MatchingTimeoutExecutor;
import org.mockserver.model.GrpcBidiRule;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Transport-neutral helper that matches an inbound gRPC bidi message (as JSON)
 * against a {@link GrpcBidiRule}'s {@code matchJson} pattern.
 * <p>
 * Shared by the HTTP/2 bidi handler ({@code GrpcBidiStreamHandler}) and the HTTP/3
 * bidi handler ({@code Http3GrpcBidiStreamHandler}) so the matching semantics are
 * identical across transports:
 * <ul>
 *   <li>a {@code null}/empty pattern matches everything;</li>
 *   <li>exact string equality is tried first;</li>
 *   <li>then a regex match using {@link Pattern#DOTALL} (so {@code '.'} matches the
 *       newlines that protobuf's {@code JsonFormat.printer()} emits in multiline JSON);</li>
 *   <li>an invalid regex never matches (rather than throwing);</li>
 *   <li>a regex that exceeds {@code regexMatchingTimeoutMillis} is stopped and does not match;</li>
 *   <li>{@link org.mockserver.model.NottableString#isNot()} inverts the result.</li>
 * </ul>
 */
public final class GrpcBidiRuleMatcher {

    private GrpcBidiRuleMatcher() {
        // utility class
    }

    /**
     * @param rule        the bidi rule whose {@code matchJson} pattern is evaluated
     * @param inboundJson the inbound message converted to JSON
     * @return {@code true} if the rule matches the inbound message
     */
    public static boolean matches(GrpcBidiRule rule, String inboundJson) {
        return matches(rule, inboundJson, null);
    }

    /**
     * As {@link #matches(GrpcBidiRule, String)}, reading {@code regexMatchingTimeoutMillis} from
     * {@code configuration}, or from the static store when it is {@code null}.
     */
    public static boolean matches(GrpcBidiRule rule, String inboundJson, Configuration configuration) {
        if (rule.getMatchJson() == null) {
            return true; // null matcher matches everything
        }
        String pattern = rule.getMatchJson().getValue();
        if (pattern == null || pattern.isEmpty()) {
            return true;
        }
        boolean matched;
        if (inboundJson.equals(pattern)) {
            matched = true;
        } else {
            long undecidedMark = MatchIndeterminacy.mark();
            try {
                // matchJson is a user-supplied regex on inbound data: bound it with the shared regex matching timeout
                matched = MatchingTimeoutExecutor.matchesWithRegexTimeout(MatchingTimeoutExecutor.regexMatchingTimeoutMillis(configuration), null, "grpc bidi matchJson",
                    Pattern.compile(pattern, Pattern.DOTALL), inboundJson, true);
            } catch (PatternSyntaxException e) {
                matched = false;
            }
            if (MatchIndeterminacy.since(undecidedMark)) {
                // a regex that could not be decided is a non-match, negated or not
                return false;
            }
        }
        if (rule.getMatchJson().isNot()) {
            matched = !matched;
        }
        return matched;
    }
}
