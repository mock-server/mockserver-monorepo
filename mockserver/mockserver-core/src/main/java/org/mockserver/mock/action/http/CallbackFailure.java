package org.mockserver.mock.action.http;

import org.mockserver.error.DataPlaneError;
import org.mockserver.error.ErrorKind;
import org.mockserver.model.Action;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

/**
 * The 502 a matched callback action answers with when it could not produce a response, so the failure is not taken
 * for a request that matched nothing. Each names the expectation and what failed, never the callback's class or
 * client id, nor its exception's text, which stay in the log under the request's correlation id.
 */
final class CallbackFailure {

    private static final String SEE_THE_LOG = "see the MockServer log entry with this correlation id for the exception";

    private CallbackFailure() {
    }

    static HttpResponse clientNotConnected(Action action, HttpRequest request) {
        return response(action, request, "its callback client is not connected",
            "keep the client that registered the callback running, or register it again");
    }

    static HttpResponse clientDisconnected(Action action, HttpRequest request) {
        return response(action, request, "its callback client disconnected before it replied",
            "keep the client that registered the callback running until its requests are answered");
    }

    static HttpResponse clientFailed(Action action, HttpRequest request) {
        return response(action, request, "its callback client reported an error instead of a response",
            "see the exception the callback raised in the callback client's own log");
    }

    static HttpResponse callbackThrew(Action action, HttpRequest request) {
        return response(action, request, "its callback threw an exception", SEE_THE_LOG);
    }

    static HttpResponse classNotUsable(Action action, HttpRequest request) {
        return response(action, request, "its callback class could not be loaded or created",
            "check the class is on MockServer's classpath, implements the callback interface for its action and has a public no-argument constructor; " + SEE_THE_LOG);
    }

    private static HttpResponse response(Action action, HttpRequest request, String what, String fix) {
        return DataPlaneError.response(
            DataPlaneError.error(ErrorKind.CALLBACK_FAILED, DataPlaneError.matchedBut(action != null ? action.getExpectationId() : null, what), request)
                .fix(fix)
                .build()
        );
    }
}
