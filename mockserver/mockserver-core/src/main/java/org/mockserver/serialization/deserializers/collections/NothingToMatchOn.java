package org.mockserver.serialization.deserializers.collections;

import com.fasterxml.jackson.core.JsonStreamContext;
import com.fasterxml.jackson.databind.DeserializationContext;
import org.mockserver.error.RequestErrors;
import org.mockserver.model.NottableSchemaString;
import org.mockserver.model.NottableString;
import org.mockserver.validator.SchemaProblem;

import static org.mockserver.serialization.deserializers.string.NottableStringDeserializer.NEEDS_A_VALUE;

/**
 * Where a matcher with nothing to match on, such as {@code {"not": true}}, is in the body, and the problem that refuses
 * it, located as the schema check locates a schema that cannot work.
 */
public final class NothingToMatchOn {

    /**
     * Where the value read with this attribute set starts: a body's form parameters are read on their own.
     */
    public static final String LOCATION_PREFIX = "org.mockserver.nothingToMatchOnLocation";

    private static final String HINT = "give the value, schema or date-time comparison to match, or remove it";

    private NothingToMatchOn() {
    }

    /**
     * A refusal whose problem says where the value is and how to fix it; its message, for a caller that reads only
     * that, names the value as {@code what} does, such as {@code header "X" value 1}.
     */
    public static final class RefusedException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final transient SchemaProblem problem;

        RefusedException(String message, SchemaProblem problem) {
            super(message);
            this.problem = problem;
        }

        public SchemaProblem getProblem() {
            return problem;
        }
    }

    public static RefusedException refused(String location, String what, String because) {
        return new RefusedException(what + NEEDS_A_VALUE + because,
            SchemaProblem.problem(SchemaProblem.Kind.REQUIRED, NEEDS_A_VALUE.trim() + because).location(location).pointer(RequestErrors.pointer(location)).hint(HINT).build());
    }

    /**
     * The location of the value whose own context is {@code context}, such as {@code $.httpRequest.headers}.
     */
    public static String location(JsonStreamContext context, DeserializationContext ctxt) {
        StringBuilder location = new StringBuilder();
        for (JsonStreamContext parent = context == null ? null : context.getParent(); parent != null && !parent.inRoot(); parent = parent.getParent()) {
            location.insert(0, parent.inArray() ? "[" + Math.max(0, parent.getCurrentIndex()) + "]" : "." + parent.getCurrentName());
        }
        Object prefix = ctxt.getAttribute(LOCATION_PREFIX);
        return (prefix instanceof String ? (String) prefix : "$") + location;
    }

    // as the schema check names an entry
    static String key(NottableString name) {
        String text = name instanceof NottableSchemaString ? "(schema)" : name != null && name.getValue() != null ? name.getValue() : "";
        return "[\"" + text.replace("\"", "\\\"") + "\"]";
    }
}
