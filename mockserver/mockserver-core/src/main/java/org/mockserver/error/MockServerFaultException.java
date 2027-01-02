package org.mockserver.error;

import java.util.Objects;

/**
 * Carries a fault in MockServer, a 5xx {@link MockServerError} such as {@link ErrorKind#INTERNAL_ERROR} or
 * {@link ErrorKind#UPSTREAM_FAILED}, to the control plane's failure handler. Unlike a client mistake it keeps its stack
 * trace and cause: the handler logs them once at {@code ERROR} under the request's correlation id, and answers with the
 * error and that id, never the cause's text.
 */
public class MockServerFaultException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient MockServerError error;
    private final ErrorForm endpointForm;

    /**
     * For an endpoint that answers in plain text.
     */
    public MockServerFaultException(MockServerError error, Throwable cause) {
        this(error, cause, ErrorForm.TEXT);
    }

    /**
     * For an endpoint whose answers are in {@code endpointForm}.
     */
    public MockServerFaultException(MockServerError error, Throwable cause, ErrorForm endpointForm) {
        super(Objects.requireNonNull(error, "error").getMessage(), cause);
        if (error.getStatus() < 500) {
            throw new IllegalStateException("a " + error.getStatus() + " " + error.getKind() + " is a client mistake: raise it as a MockServerErrorException");
        }
        this.error = error;
        this.endpointForm = Objects.requireNonNull(endpointForm, "endpointForm");
    }

    public MockServerError getError() {
        return error;
    }

    public ErrorForm getEndpointForm() {
        return endpointForm;
    }
}
