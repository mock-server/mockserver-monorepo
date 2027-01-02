package org.mockserver.client;

/**
 * The {@link AssertionError} an agent-run verify method raises when the run or check did not pass. The message is
 * MockServer's {@code text}, or its whole answer when the answer has none; {@link #getBody()} is the answer as sent.
 */
public class AgentRunAssertionError extends AssertionError {

    private static final long serialVersionUID = 1L;

    private final int statusCode;
    private final String body;

    public AgentRunAssertionError(String message, int statusCode, String body) {
        super(message);
        this.statusCode = statusCode;
        this.body = body;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getBody() {
        return body;
    }
}
