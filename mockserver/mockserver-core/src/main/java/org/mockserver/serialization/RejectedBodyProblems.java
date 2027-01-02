package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.core.exc.InputCoercionException;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.mockserver.error.Credentials;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.error.MockServerFaultException;
import org.mockserver.serialization.deserializers.collections.NothingToMatchOn;
import org.mockserver.validator.SchemaProblem;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The problems of a body that the schema accepted but that could not be read, and clearer wording for the schema's
 * "must match exactly one of" at the top of a verification: each says where the problem is and what to send instead,
 * and never names a class.
 */
final class RejectedBodyProblems {

    private static final Pattern OUT_OF_RANGE = Pattern.compile("\\((-?\\d{1,80})\\) out of range of (int|long)");

    private RejectedBodyProblems() {
    }

    /**
     * The exception for {@code document}, which the schema accepted but {@code throwable} stopped being read: the
     * caller's mistake, with its problem, when the reader says what in the document is wrong; otherwise a fault.
     */
    static RuntimeException bindingFailure(ErrorKind kind, String summary, Throwable throwable, String document) {
        Credentials credentials = Credentials.in(document);
        SchemaProblem problem = bindingProblem(throwable, credentials.isComplete());
        if (problem == null) {
            return new MockServerFaultException(MockServerError.error(ErrorKind.INTERNAL_ERROR, "the body could not be read").build(), throwable);
        }
        return new MockServerErrorException(MockServerError.error(kind, summary).problem(problem).credentials(credentials).build());
    }

    static SchemaProblem bindingProblem(Throwable throwable) {
        return bindingProblem(throwable, true);
    }

    /**
     * What is wrong with a body that {@code throwable} stopped being read: a number too large, a value of the wrong
     * type or not among those allowed, at its location; otherwise that it could not be read, with the reason only when
     * {@code showReason}, as it can quote a value. Null when the caller did nothing wrong, such as a mapping MockServer
     * cannot make.
     */
    static SchemaProblem bindingProblem(Throwable throwable, boolean showReason) {
        SchemaProblem refused = refusedProblem(throwable);
        if (refused != null) {
            return refused;
        }
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof InputCoercionException) {
                SchemaProblem problem = outOfRange((InputCoercionException) cause);
                if (problem != null) {
                    return problem;
                }
            } else if (cause instanceof InvalidFormatException) {
                InvalidFormatException invalid = (InvalidFormatException) cause;
                String found = String.valueOf(invalid.getValue());
                Class<?> type = invalid.getTargetType();
                // the value found ends the message, as a credential found is then hidden there
                String message = type != null && type.isEnum()
                    ? "expected one of " + Arrays.stream(type.getEnumConstants()).map(String::valueOf).collect(Collectors.joining(", ")) + ", found " + found
                    : "expected " + described(type) + ", found " + found;
                return located(SchemaProblem.problem(type != null && type.isEnum() ? SchemaProblem.Kind.ENUM : SchemaProblem.Kind.TYPE, message).found(found), path(invalid));
            } else if (cause instanceof MismatchedInputException) {
                MismatchedInputException mismatched = (MismatchedInputException) cause;
                return located(SchemaProblem.problem(SchemaProblem.Kind.TYPE, "expected " + described(mismatched.getTargetType())), path(mismatched));
            }
        }
        Throwable root = throwable;
        boolean invalidDefinition = false;
        while (root.getCause() != null && root.getCause() != root) {
            invalidDefinition |= root instanceof InvalidDefinitionException;
            root = root.getCause();
        }
        invalidDefinition |= root instanceof InvalidDefinitionException;
        if (root instanceof IllegalArgumentException) {
            return SchemaProblem.problem(SchemaProblem.Kind.OTHER, "it could not be read" + (showReason ? ExpectationSerializer.rootCauseMessage(throwable) : "")).build();
        }
        if (root instanceof JsonProcessingException && !invalidDefinition) {
            return SchemaProblem.problem(SchemaProblem.Kind.OTHER, "it could not be read").build();
        }
        return null;
    }

    /**
     * The located problem of a matcher refused as it was read, such as one with nothing to match on; null for any other.
     */
    static SchemaProblem refusedProblem(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof NothingToMatchOn.RefusedException) {
                return ((NothingToMatchOn.RefusedException) cause).getProblem();
            }
        }
        return null;
    }

    /**
     * Rewords the schema's "must match exactly one of" at the top of {@code document} when it holds both {@code either}
     * and {@code or}; leaves it out when the document is not an object, as its type problem says so already.
     */
    static Function<SchemaProblem, SchemaProblem> oneOf(JsonNode document, String either, String or) {
        return problem -> {
            if (problem.getKind() != SchemaProblem.Kind.ONE_OF || problem.getPointer() == null || !problem.getPointer().isEmpty()) {
                return problem;
            }
            if (document == null || !document.isObject()) {
                return null;
            }
            return document.has(either) && document.has(or) ? problem.toBuilder().message("give " + either + " or " + or + ", not both").build() : problem;
        };
    }

    private static SchemaProblem outOfRange(InputCoercionException exception) {
        Matcher matcher = OUT_OF_RANGE.matcher(String.valueOf(exception.getOriginalMessage()));
        if (!matcher.find()) {
            return null;
        }
        String found = matcher.group(1);
        boolean isLong = "long".equals(matcher.group(2));
        String message = found.startsWith("-")
            ? found + " is too small; the smallest allowed is " + (isLong ? Long.MIN_VALUE : Integer.MIN_VALUE)
            : found + " is too large; the largest allowed is " + (isLong ? Long.MAX_VALUE : Integer.MAX_VALUE);
        return located(SchemaProblem.problem(SchemaProblem.Kind.RANGE, message).found(found), path(exception));
    }

    private static String described(Class<?> type) {
        if (type == null) {
            return "a value of the type this field takes";
        }
        if (type == Integer.class || type == int.class || type == Long.class || type == long.class || type == Short.class || type == short.class) {
            return "a whole number";
        }
        if (Number.class.isAssignableFrom(type) || type == double.class || type == float.class) {
            return "a number";
        }
        if (type == Boolean.class || type == boolean.class) {
            return "true or false";
        }
        if (type == String.class) {
            return "a string";
        }
        if (List.class.isAssignableFrom(type) || type.isArray()) {
            return "an array";
        }
        return "a value of the type this field takes";
    }

    private static SchemaProblem located(SchemaProblem.Builder problem, Deque<Object> path) {
        StringBuilder location = new StringBuilder("$");
        StringBuilder pointer = new StringBuilder();
        for (Object step : path) {
            if (step instanceof Integer) {
                location.append('[').append(step).append(']');
            } else {
                location.append('.').append(step);
            }
            pointer.append('/').append(String.valueOf(step).replace("~", "~0").replace("/", "~1"));
        }
        return problem.location(location.toString()).pointer(pointer.toString()).build();
    }

    private static Deque<Object> path(JsonMappingException exception) {
        Deque<Object> path = new ArrayDeque<>();
        for (JsonMappingException.Reference reference : exception.getPath()) {
            if (reference.getFieldName() != null) {
                path.add(reference.getFieldName());
            } else if (reference.getIndex() >= 0) {
                path.add(reference.getIndex());
            }
        }
        return path;
    }

    // a number out of range is reported by the parser, which still knows where it stopped
    private static Deque<Object> path(StreamReadException exception) {
        Deque<Object> path = new ArrayDeque<>();
        JsonParser parser = exception.getProcessor();
        JsonStreamContext context = parser == null ? null : parser.getParsingContext();
        while (context != null && !context.inRoot()) {
            if (context.inArray()) {
                path.addFirst(Math.max(0, context.getCurrentIndex()));
            } else if (context.getCurrentName() != null) {
                path.addFirst(context.getCurrentName());
            }
            context = context.getParent();
        }
        return path;
    }
}
