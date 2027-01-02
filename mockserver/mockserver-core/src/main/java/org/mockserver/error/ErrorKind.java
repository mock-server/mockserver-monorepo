package org.mockserver.error;

/**
 * What went wrong, as a client or agent can test it: the {@code kind} of every MockServer error. A kind is never
 * renamed or removed once released; each has an anchor of the same name on the consumer errors page
 * ({@code mock_server/errors.html}), which {@link #docs()} links to.
 */
public enum ErrorKind {

    MALFORMED_JSON(400, "send valid JSON: check for a missing quote, comma or bracket near that position"),
    INVALID_EXPECTATION(400, "correct each problem listed and send the expectation again"),
    INVALID_VERIFICATION(400, "correct each problem listed and send the verification again"),
    INVALID_REQUEST(400, "correct each problem listed and send the request again"),
    UNKNOWN_SETTING(400, "check the setting's name against the configuration properties page"),
    INVALID_SETTING(400, "give the setting a value of the type and range it accepts"),
    UNAUTHORIZED(401, "send the credentials the control plane is configured to require"),
    FORBIDDEN(403, "use credentials or a namespace allowed to make this request"),
    FEATURE_DISABLED(403, "turn the feature on with the setting named, then try again"),
    NOT_FOUND(404, "check the id or name; list what exists, then try again"),
    UNKNOWN_ENDPOINT(404, "check the path against the REST API specification"),
    METHOD_NOT_ALLOWED(405, "use one of the methods the endpoint allows"),
    VERIFICATION_FAILED(406, "compare the closest match with the expected request, or retrieve what was received with PUT /mockserver/retrieve?type=REQUESTS"),
    CONFLICT(409, "change the request so it no longer conflicts with the current state, then try again"),
    TOO_LARGE(413, "send less, or raise the limit named"),
    TOO_MANY_REQUESTS(429, "wait, then try again"),
    NO_MATCH(404, "find the closest expectation with PUT /mockserver/explain and the correlation id"),
    INTERNAL_ERROR(500, "look up the correlation id in the MockServer log, and report the problem if it repeats"),
    TEMPLATE_FAILED(500, "correct the template at the line and column given"),
    NOT_SUPPORTED(501, "use a deployment or feature that supports this request"),
    UPSTREAM_FAILED(502, "check the upstream is running and reachable from MockServer"),
    CALLBACK_FAILED(502, "check the callback class is on the classpath, or that the client that registered the callback is still connected"),
    TIMED_OUT(503, "try again, or raise the timeout named"),
    UNAVAILABLE(503, "try again once MockServer is ready"),
    PORT_IN_USE(409, "stop the other process or choose another port");

    private static final String EACH_PROBLEM = "correct each problem listed";

    public static final String DOCS_URL = "https://www.mock-server.com/mock_server/errors.html";

    private final int status;
    private final String fix;

    ErrorKind(int status, String fix) {
        this.status = status;
        this.fix = fix;
    }

    /**
     * The HTTP status an error of this kind is answered with unless its builder sets another.
     */
    public int status() {
        return status;
    }

    /**
     * What to do about an error of this kind, used when its producer gives no more specific fix.
     */
    public String fix() {
        return fix;
    }

    /**
     * {@link #fix()} worded for {@code problems} problems: "correct it" rather than "correct each problem listed" when
     * there is at most one.
     */
    public String fix(long problems) {
        return problems <= 1 && fix.startsWith(EACH_PROBLEM) ? "correct it" + fix.substring(EACH_PROBLEM.length()) : fix;
    }

    /**
     * The consumer documentation for this kind.
     */
    public String docs() {
        return DOCS_URL + "#" + name();
    }
}
