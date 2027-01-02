package org.mockserver.error;

import io.netty.handler.codec.http.HttpResponseStatus;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * A {@link MockServerError} as the data plane answers it: always in its plain-text form, whatever the request's
 * {@code Accept} header asks for, because the answer goes to the system under test rather than to a MockServer
 * client. The {@value #ERROR_KIND_HEADER} header tells it apart from a mocked response with the same status, and
 * {@value #CORRELATION_ID_HEADER} names the request for {@code PUT /mockserver/explain?correlationId=...} and the log.
 * <p>
 * No data-plane error shows a value from an expectation, a class name, a server path or a credential: each message
 * names the expectation by its id and says what failed, and the detail stays in the log under the correlation id.
 */
public final class DataPlaneError {

    public static final String ERROR_KIND_HEADER = "x-mockserver-error-kind";
    public static final String CORRELATION_ID_HEADER = "x-mockserver-correlation-id";

    private DataPlaneError() {
    }

    /**
     * Starts an error of {@code kind} for {@code request}: its message is {@code summary}, and it carries the request's
     * correlation id.
     */
    public static MockServerError.Builder error(ErrorKind kind, String summary, HttpRequest request) {
        return MockServerError.error(kind, summary).correlationId(request == null ? null : request.getLogCorrelationId());
    }

    /**
     * {@code "expectation <id> matched, but <what>"}, or {@code "the matched expectation ..."} when the id is not known.
     */
    public static String matchedBut(String expectationId, String what) {
        return (isNotBlank(expectationId) ? "expectation " + expectationId : "the matched expectation") + " matched, but " + what;
    }

    /**
     * The response for {@code error}: its status, its text as a {@code text/plain} body, and its kind and correlation id
     * as headers.
     */
    public static HttpResponse response(MockServerError error) {
        HttpResponse response = HttpResponse.response()
            .withStatusCode(error.getStatus())
            .withReasonPhrase(HttpResponseStatus.valueOf(error.getStatus()).reasonPhrase())
            .withHeader(ERROR_KIND_HEADER, error.getKind().name())
            .withHeader(CONTENT_TYPE.toString(), ErrorForm.TEXT.contentType());
        if (error.getCorrelationId() != null) {
            response.withHeader(CORRELATION_ID_HEADER, error.getCorrelationId());
        }
        return response.withBody(error.text());
    }

    /**
     * The first line of {@code response}'s body when it is a data-plane error, for a protocol such as gRPC that carries
     * one line of status text; {@code null} for any other response.
     */
    public static String firstLine(HttpResponse response) {
        if (response == null || response.getFirstHeader(ERROR_KIND_HEADER).isEmpty()) {
            return null;
        }
        String body = response.getBodyAsString();
        if (body == null || body.isEmpty()) {
            return null;
        }
        int lineEnd = body.indexOf('\n');
        return lineEnd < 0 ? body : body.substring(0, lineEnd);
    }
}
