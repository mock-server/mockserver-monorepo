package org.mockserver.error;

import org.mockserver.validator.SchemaProblem;

import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns MockServer's own wording for a refused argument, such as {@code 'limit' must be between 1 and 500} or
 * {@code $.expectedTools[0].name is required}, into a {@link SchemaProblem} located at that argument, so an MCP tool or
 * an agent-run check can answer with the problem's location in the caller's own argument names.
 * <p>
 * Only MockServer's own messages are read, never a library's: each caller passes text it wrote itself.
 */
public final class ArgumentProblems {

    // 'name' ..., 'a.b' ..., or 'headers.Content-Type' ...
    private static final Pattern QUOTED_FIRST = Pattern.compile("'([^'\\s][^']{0,99})' (.+)", Pattern.DOTALL);
    // $.a.b[0] ...
    private static final Pattern JSON_PATH_FIRST = Pattern.compile("(\\$(?:\\.[A-Za-z_][\\w-]*|\\[\\d+])*) (.+)", Pattern.DOTALL);
    // a.b[0].c must ..., turns[].x is ... : a path with a dot or an index, then a verb
    private static final Pattern BARE_PATH_FIRST = Pattern.compile("([A-Za-z_]\\w*(?:(?:\\.[A-Za-z_]\\w*)|\\[\\d*])+) ((?:must|is|has|requires|needs|cannot) .+)", Pattern.DOTALL);
    // unknown field 'x': did you mean 'y'? ..., or $.a has unknown field 'x'; it takes ...
    private static final Pattern UNKNOWN_FIELD = Pattern.compile("(?:(\\$\\S*) has )?(unknown field '([^']{1,100})'.*)", Pattern.DOTALL);
    private static final Pattern DID_YOU_MEAN = Pattern.compile("did you mean '([^']{1,100})'\\?");
    private static final Pattern QUOTED = Pattern.compile("'([A-Za-z_][\\w]{0,99})'");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");

    private ArgumentProblems() {
    }

    /**
     * The problem {@code message} describes, located at the argument it opens with; a message that opens with none
     * is located at the first quoted name in it that is one of {@code arguments} (when given), and otherwise not located.
     */
    public static SchemaProblem problem(String message, Collection<String> arguments) {
        String text = message == null ? "" : message;
        Matcher unknown = UNKNOWN_FIELD.matcher(text);
        if (unknown.matches()) {
            String location = RequestErrors.child(unknown.group(1) != null ? unknown.group(1) : "$", unknown.group(3));
            Matcher meant = DID_YOU_MEAN.matcher(unknown.group(2));
            return SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, unknown.group(2))
                .location(location)
                .pointer(RequestErrors.pointer(location))
                .found(unknown.group(3))
                .hint(meant.find() ? "did you mean '" + meant.group(1) + "'?" : null)
                .build();
        }
        Matcher quoted = QUOTED_FIRST.matcher(text);
        if (quoted.matches()) {
            return located(location(quoted.group(1)), quoted.group(2), text);
        }
        Matcher path = JSON_PATH_FIRST.matcher(text);
        if (path.matches() && path.group(1).length() > 1) {
            return located(path.group(1), path.group(2), text);
        }
        Matcher bare = BARE_PATH_FIRST.matcher(text);
        if (bare.matches()) {
            return located(location(bare.group(1).replace("[]", "[*]")), bare.group(2), text);
        }
        if (arguments != null) {
            Matcher named = QUOTED.matcher(text);
            while (named.find()) {
                if (arguments.contains(named.group(1))) {
                    return located("$." + named.group(1), text, text);
                }
            }
        }
        return SchemaProblem.problem(kindOf(text), text).build();
    }

    /**
     * The problem {@code message} describes, located at {@code location}, a JSONPath such as {@code $.chaos.latency}.
     */
    public static SchemaProblem problemAt(String location, String message) {
        String text = message == null ? "" : message;
        return SchemaProblem.problem(kindOf(text), text).location(location).pointer(RequestErrors.pointer(location)).build();
    }

    /**
     * {@code problem} with its location moved under {@code argument}: {@code $.httpRequest.path} becomes
     * {@code $.expectation.httpRequest.path}, for a document the caller gave as that argument.
     */
    public static SchemaProblem under(String argument, SchemaProblem problem) {
        String location = problem.getLocation();
        String moved;
        if (location == null || location.equals("$")) {
            moved = "$." + argument;
        } else if (location.startsWith("$")) {
            moved = "$." + argument + location.substring(1);
        } else {
            return problem;
        }
        return problem.toBuilder().location(moved).pointer(RequestErrors.pointer(moved)).build();
    }

    // the problem's own words, after its location; the whole message when the location is not at its start
    private static SchemaProblem located(String location, String rest, String whole) {
        // "'atLeast' and 'atMost' must ..." is about both, so it keeps its own words
        String words = rest.isBlank() || rest.startsWith("and ") || rest.startsWith("or ") ? whole : rest;
        return SchemaProblem.problem(kindOf(words), words).location(location).pointer(RequestErrors.pointer(location)).build();
    }

    // a dotted name as a JSONPath: each part an identifier, or quoted when it is not one (a header name)
    private static String location(String name) {
        if (name.startsWith("$")) {
            return name;
        }
        String location = "$";
        for (String part : name.split("\\.", -1)) {
            int index = part.indexOf('[');
            String field = index < 0 ? part : part.substring(0, index);
            String indexes = index < 0 ? "" : part.substring(index);
            location = IDENTIFIER.matcher(field).matches() ? location + "." + field : RequestErrors.child(location, field);
            location += indexes;
        }
        return location;
    }

    static SchemaProblem.Kind kindOf(String message) {
        String text = message.toLowerCase(Locale.ROOT);
        if (text.startsWith("is required") || text.contains(" is required") || text.startsWith("required")) {
            return SchemaProblem.Kind.REQUIRED;
        }
        if (text.contains("must be one of") || text.contains("one of:") || text.startsWith("unknown ") || text.contains("is not a provider")) {
            return SchemaProblem.Kind.ENUM;
        }
        if (text.contains("between") || text.contains(">=") || text.contains("at least") || text.contains("negative")
            || text.contains("positive") || text.contains("greater than")) {
            return SchemaProblem.Kind.RANGE;
        }
        if (text.contains("not a valid regex") || text.contains("format")) {
            return SchemaProblem.Kind.FORMAT;
        }
        if (text.matches("(?s).*must be an? (?:string|integer|number|object|array|boolean|json|non-empty array|non-blank string|whole number).*")) {
            return SchemaProblem.Kind.TYPE;
        }
        if (text.contains("unknown field") || text.contains("does not accept")) {
            return SchemaProblem.Kind.NOT_ALLOWED;
        }
        return SchemaProblem.Kind.OTHER;
    }
}
