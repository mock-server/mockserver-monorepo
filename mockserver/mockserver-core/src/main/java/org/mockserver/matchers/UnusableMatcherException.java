package org.mockserver.matchers;

import org.mockserver.model.RequestDefinition;

/**
 * A request matcher that cannot be built, such as one holding a schema that does not compile. Its message is the
 * message of the failure it wraps, so a caller that reads it sees the same text as before.
 */
public final class UnusableMatcherException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final transient RequestDefinition requestDefinition;

    UnusableMatcherException(RequestDefinition requestDefinition, IllegalArgumentException cause) {
        this(requestDefinition, cause.getMessage(), cause);
    }

    UnusableMatcherException(RequestDefinition requestDefinition, String message, Throwable cause) {
        super(message, cause);
        this.requestDefinition = requestDefinition;
    }

    /**
     * The request matcher that could not be built.
     */
    public RequestDefinition getRequestDefinition() {
        return requestDefinition;
    }
}
