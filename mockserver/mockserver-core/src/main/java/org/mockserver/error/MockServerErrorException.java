package org.mockserver.error;

import java.util.Objects;

/**
 * Carries a client mistake, a 4xx {@link MockServerError}, from where it is found to the control plane's failure
 * handler, which writes it in the form the request asks for, or else in its endpoint's form. It is an
 * {@link IllegalArgumentException}, as every client mistake has always been, so existing handlers still answer it, and
 * it records no stack trace: a client mistake is not a fault to debug. A fault in MockServer, a 5xx, is a
 * {@link MockServerFaultException} instead.
 */
public class MockServerErrorException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final transient MockServerError error;
    private final ErrorForm endpointForm;
    private final String message;

    /**
     * For an endpoint that answers in plain text; its message is the error's {@link MockServerError#text()}, rendered
     * only when it is read.
     */
    public MockServerErrorException(MockServerError error) {
        this(error, ErrorForm.TEXT);
    }

    /**
     * For an endpoint whose answers are in {@code endpointForm}, the form its errors keep when the request's
     * {@code Accept} header prefers neither.
     */
    public MockServerErrorException(MockServerError error, ErrorForm endpointForm) {
        this(null, error, endpointForm);
    }

    /**
     * For an exception whose message, which in-process callers read, must stay as it was while its response uses
     * {@code error}.
     */
    protected MockServerErrorException(String message, MockServerError error, ErrorForm endpointForm) {
        this.error = Objects.requireNonNull(error, "error");
        this.endpointForm = Objects.requireNonNull(endpointForm, "endpointForm");
        if (error.getStatus() >= 500) {
            throw new IllegalStateException("a " + error.getStatus() + " " + error.getKind() + " is a fault in MockServer: raise it as a MockServerFaultException");
        }
        this.message = message;
    }

    @Override
    public String getMessage() {
        return message != null ? message : error.text();
    }

    public MockServerError getError() {
        return error;
    }

    public ErrorForm getEndpointForm() {
        return endpointForm;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
