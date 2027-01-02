package org.mockserver.validator;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.networknt.schema.InvalidSchemaException;
import com.networknt.schema.InvalidSchemaRefException;
import com.networknt.schema.SchemaException;
import org.mockserver.fixture.FixtureRedactor;

import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;
import static org.mockserver.validator.jsonschema.JsonSchemaValidator.JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY;

/**
 * Producers of {@link SchemaProblem}s that do not depend on one schema library (a document that is not JSON, a check
 * that could not decide) and the rules every producer uses to show a value: shortened, quoted and redacted.
 */
public final class SchemaProblems {

    /**
     * Longest value, property name or schema fragment a problem quotes; a longer value is described by its length.
     */
    public static final int MAX_VALUE_CHARACTERS = 80;
    /**
     * Longest location a problem gives.
     */
    public static final int MAX_LOCATION_CHARACTERS = 200;
    /**
     * Longest message a problem passes through from its library unchanged.
     */
    public static final int MAX_MESSAGE_CHARACTERS = 200;
    /**
     * Most allowed values an enum problem lists.
     */
    public static final int MAX_ENUM_VALUES = 10;
    /**
     * Longest schema text a match difference repeats.
     */
    public static final int MAX_SCHEMA_CHARACTERS = 200;

    /**
     * Shows every value.
     */
    public static final UnaryOperator<String> SHOW_VALUES = UnaryOperator.identity();
    /**
     * Shows no value: a redactor returns null for a value that must not be shown.
     */
    public static final UnaryOperator<String> HIDE_VALUES = value -> null;

    private static final String NEVER_MATCHES = "so it never matches, even when negated";
    private static final String[] JACKSON_EXPECTED_VALUES = {
        "(JSON String, Number (or 'NaN'/'+INF'/'-INF'), Array, Object or token 'null', 'true' or 'false')",
        "(JSON String, Number, Array, Object or token 'null', 'true' or 'false')"
    };
    private static final Pattern QUOTED = Pattern.compile("'([^']{2,})'");
    private static final Pattern UNRECOGNIZED_TOKEN = Pattern.compile("^Unrecognized token '(.*?)'(?:: was expecting (.+))?$", Pattern.DOTALL);
    private static final Pattern UNEXPECTED_CHARACTER = Pattern.compile("^Unexpected character \\(.*?\\(code (\\d+)\\)\\)(?: in numeric value)?: ?(.*)$", Pattern.DOTALL);
    private static final Pattern UNEXPECTED_CLOSE_MARKER = Pattern.compile("^Unexpected close marker '([\\]}])': expected '([\\]}])'");
    private static final Pattern CONTROL_CHARACTER = Pattern.compile("^Illegal unquoted character \\(\\(CTRL-CHAR, code (\\d+)\\)\\)");
    private static final String CANNOT_BE_PARSED = "it cannot be parsed";
    private static final Set<String> SENSITIVE_NAMES = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    static {
        SENSITIVE_NAMES.addAll(FixtureRedactor.defaultSensitiveHeaders());
        SENSITIVE_NAMES.addAll(FixtureRedactor.defaultSensitiveQueryParams());
    }

    private SchemaProblems() {
    }

    /**
     * The redactor for the value of a header, query parameter or cookie called {@code name}: hides every value of a
     * credential such as {@code Authorization}, {@code Cookie} or {@code api_key}, and shows the others.
     */
    public static UnaryOperator<String> redactorFor(String name) {
        return name != null && SENSITIVE_NAMES.contains(name) ? HIDE_VALUES : SHOW_VALUES;
    }

    /**
     * A string value as a problem shows it: quoted and escaped as JSON when it is short enough and the redactor shows
     * it, otherwise described without its content, so a shortened value can never leak the start of a secret.
     */
    public static String showString(String value, UnaryOperator<String> redactor) {
        if (value == null) {
            return "null";
        }
        String shown = redactor.apply(value);
        if (shown == null) {
            return "a redacted value";
        }
        if (shown.length() > MAX_VALUE_CHARACTERS) {
            return "a string of " + shown.length() + " characters";
        }
        return quote(shown);
    }

    /**
     * A number, boolean or null as a problem shows it, given its JSON text.
     */
    public static String showScalar(String json, UnaryOperator<String> redactor) {
        String shown = redactor.apply(json);
        if (shown == null) {
            return "a redacted value";
        }
        return shown.length() > MAX_VALUE_CHARACTERS ? "a number of " + shown.length() + " characters" : escapeControlCharactersForLog(shown);
    }

    /**
     * {@code value} quoted and escaped as a JSON string, with the C1 control and bidirectional formatting characters
     * JSON leaves alone also written as Unicode escapes, so a value cannot reorder or hide the text around it.
     */
    public static String quote(String value) {
        return "\"" + escapeControlCharactersForLog(new String(JsonStringEncoder.getInstance().quoteAsString(value))) + "\"";
    }

    /**
     * Text from a schema, which is configuration rather than request data, cut to {@code maxCharacters}.
     */
    public static String shorten(String text, int maxCharacters) {
        if (text == null || text.length() <= maxCharacters) {
            return text;
        }
        return prefixWithoutSplittingSurrogatePair(text, maxCharacters) + "...";
    }

    /**
     * A schema as a match difference repeats it: its first {@link #MAX_SCHEMA_CHARACTERS} characters, then how many
     * were left out.
     */
    public static String abbreviateSchema(String schema) {
        if (schema == null || schema.length() <= MAX_SCHEMA_CHARACTERS) {
            return schema;
        }
        return prefixWithoutSplittingSurrogatePair(schema, MAX_SCHEMA_CHARACTERS) + "... (" + schema.length() + " characters)";
    }

    // the parser quotes what it could not read, often a value sent without its quotes, such as a token; it is described
    private static String withoutUnquotedToken(String message) {
        Matcher token = UNRECOGNIZED_TOKEN.matcher(message);
        if (token.matches()) {
            return "found " + described(token.group(1)) + (token.group(2) != null ? " where " + token.group(2) + " was expected" : "") + "; put a string in double quotes";
        }
        Matcher quoted = QUOTED.matcher(message);
        StringBuilder described = new StringBuilder();
        while (quoted.find()) {
            quoted.appendReplacement(described, Matcher.quoteReplacement(described(quoted.group(1))));
        }
        return quoted.appendTail(described).toString();
    }

    private static String described(String word) {
        int characters = word.codePointCount(0, word.length());
        return "an unquoted word of " + characters + " character" + (characters == 1 ? "" : "s");
    }

    private static String withoutJacksonJargon(String message) {
        for (String expectedValue : JACKSON_EXPECTED_VALUES) {
            message = message.replace("a valid value " + expectedValue, "a JSON value").replace(expectedValue, "a JSON value");
        }
        return message;
    }

    /**
     * The problem for a document that is not JSON, with where the parser stopped and, when {@code foundValues}
     * shows the parser's message, why; that message can quote the document, so a hidden value gives only where.
     */
    public static SchemaProblem notJson(JsonProcessingException exception, UnaryOperator<String> foundValues) {
        JsonLocation location = exception.getLocation();
        String where = location != null && location.getLineNr() > 0 ? " at line " + location.getLineNr() + ", column " + location.getColumnNr() : "";
        if (exception instanceof JsonEOFException) {
            return SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, "not valid JSON" + where + ": it ends before it is complete").build();
        }
        String original = exception.getOriginalMessage();
        if (original != null && foundValues.apply(original) == null) {
            return SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, "not valid JSON" + where).build();
        }
        return SchemaProblem.problem(SchemaProblem.Kind.NOT_JSON, "not valid JSON" + where + ": " + parserReason(original)).build();
    }

    /**
     * Why the parser stopped reading {@code exception}'s document, in MockServer's words, as {@link #notJson} gives it
     * after the position.
     */
    public static String notJsonReason(JsonProcessingException exception) {
        return exception instanceof JsonEOFException ? "it ends before it is complete" : parserReason(exception.getOriginalMessage());
    }

    /**
     * Why the parser stopped, in MockServer's words: the parser's own message names its classes and features, and
     * quotes the document, so none of it is passed on. A reason not recognised here is given as "it cannot be parsed".
     */
    static String parserReason(String original) {
        if (original == null) {
            return CANNOT_BE_PARSED;
        }
        Matcher token = UNRECOGNIZED_TOKEN.matcher(original);
        if (token.matches()) {
            return withoutUnquotedToken(withoutJacksonJargon(original));
        }
        Matcher character = UNEXPECTED_CHARACTER.matcher(original);
        if (character.find()) {
            String found = "found " + describedCharacter(Integer.parseInt(character.group(1)));
            String expected = character.group(2);
            if (expected.contains("colon to separate field name and value")) {
                return found + " where a colon was expected after a field name";
            } else if (expected.contains("double-quote to start field name")) {
                return found + " where a field name in double quotes was expected";
            } else if (expected.contains("comma to separate Object entries")) {
                return found + " where a comma or the end of the object was expected";
            } else if (expected.contains("comma to separate Array entries")) {
                return found + " where a comma or the end of the array was expected";
            } else if (expected.contains("expected a value") || expected.contains("expected a valid value") || expected.contains("was expecting a JSON value")) {
                return found + " where a JSON value was expected";
            } else if (original.contains("in numeric value")) {
                return found + " in a number";
            }
            return found;
        }
        Matcher closing = UNEXPECTED_CLOSE_MARKER.matcher(original);
        if (closing.find()) {
            return "found a closing '" + closing.group(1) + "' where '" + closing.group(2) + "' was expected";
        }
        Matcher control = CONTROL_CHARACTER.matcher(original);
        if (control.find()) {
            return "found a control character (code " + control.group(1) + ") in a string; write it as an escape, such as \\n or \\u0000";
        }
        if (original.startsWith("Unrecognized character escape")) {
            return "found a backslash escape JSON does not have in a string; a backslash starts one of \\\\ \\\" \\/ \\b \\f \\n \\r \\t \\uXXXX";
        }
        if (original.startsWith("Invalid numeric value") || original.startsWith("Numeric value") || original.startsWith("Non-standard token")) {
            return "found a number JSON does not allow";
        }
        if (original.startsWith("Unexpected end-of-input")) {
            return "it ends before it is complete";
        }
        if (original.startsWith("Duplicate field")) {
            return "a field name appears twice in one object";
        }
        if (original.startsWith("Invalid UTF-8") || original.contains("Invalid UTF-8")) {
            return "it is not valid UTF-8";
        }
        return CANNOT_BE_PARSED;
    }

    private static String describedCharacter(int code) {
        if (code < 0x20 || code == 0x7F) {
            return "a control character (code " + code + ")";
        }
        String structural = "{}[]:,\"'\\";
        if (structural.indexOf(code) >= 0) {
            return "'" + (char) code + "'";
        }
        return "an unexpected character";
    }

    /**
     * The problem for a check that failed without deciding whether the document is valid, said in words and without
     * a Java class name: what in the schema stopped the check, and what to change.
     */
    public static SchemaProblem undecided(Throwable throwable) {
        String reason;
        String hint;
        if (throwable instanceof InvalidSchemaRefException) {
            String reference = argument((SchemaException) throwable);
            // networknt gives a local reference without its leading #
            reference = reference != null && reference.startsWith("/") ? "#" + reference : reference;
            reason = "its $ref " + quote(shorten(String.valueOf(reference), MAX_VALUE_CHARACTERS)) + " does not resolve to anything in the schema";
            hint = "correct the $ref or add what it refers to";
        } else if (throwable instanceof InvalidSchemaException && argument((SchemaException) throwable) != null && ((SchemaException) throwable).getError().getKeyword() == null) {
            String reference = quote(shorten(argument((SchemaException) throwable), MAX_VALUE_CHARACTERS));
            if (Boolean.parseBoolean(System.getProperty(JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY, "false"))) {
                reason = "its $ref " + reference + " could not be loaded";
                hint = "check the referenced schema can be fetched, or include it in the schema";
            } else {
                reason = "its $ref " + reference + " is remote, and remote $refs are not loaded";
                hint = "include the referenced schema in the schema, or set " + JSON_SCHEMA_ALLOW_REMOTE_REFS_PROPERTY + "=true";
            }
        } else if (throwable instanceof SchemaException && throwable.getCause() instanceof PatternSyntaxException) {
            PatternSyntaxException invalidPattern = (PatternSyntaxException) throwable.getCause();
            reason = "its pattern " + quote(shorten(invalidPattern.getPattern(), MAX_VALUE_CHARACTERS)) + " is not a valid regular expression ("
                + invalidPattern.getDescription().toLowerCase(java.util.Locale.ROOT) + (invalidPattern.getIndex() >= 0 ? " at position " + invalidPattern.getIndex() : "") + ")";
            hint = "correct the pattern";
        } else if (throwable instanceof StackOverflowError) {
            reason = "it is nested too deeply, or refers to itself without end";
            hint = "simplify the schema";
        } else {
            String description = description(throwable);
            reason = description == null ? "the check stopped with an error" : "the check stopped: " + description;
            hint = "correct the schema";
        }
        return SchemaProblem.problem(SchemaProblem.Kind.UNDECIDED, "the schema cannot be checked, because " + reason + ", " + NEVER_MATCHES)
            .hint(hint)
            .build();
    }

    private static String argument(SchemaException exception) {
        Object[] arguments = exception.getError() != null ? exception.getError().getArguments() : null;
        return arguments != null && arguments.length > 0 && arguments[0] != null ? String.valueOf(arguments[0]) : null;
    }

    /**
     * The innermost message that is not just the name of its cause, without a class name.
     */
    private static String description(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 10; depth++) {
            Throwable cause = current.getCause();
            String message = current.getMessage();
            if (message != null && !message.isBlank() && (cause == null || !message.equals(cause.toString()))) {
                return escapeControlCharactersForLog(shorten(message, MAX_MESSAGE_CHARACTERS));
            }
            if (cause == current) {
                break;
            }
            current = cause;
        }
        return null;
    }
}
