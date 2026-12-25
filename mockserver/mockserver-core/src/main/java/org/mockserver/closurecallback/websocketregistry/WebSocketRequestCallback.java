package org.mockserver.closurecallback.websocketregistry;

import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

/**
 * @author jamesdbloom
 */
public interface WebSocketRequestCallback {

    void handle(HttpRequest httpRequest);

    void handleError(HttpResponse httpResponse);

    /**
     * Called instead of {@link #handle} when the client this callback waits on has gone and will never reply.
     */
    default void clientGone() {
        handleError(HttpResponse.badGatewayResponse());
    }

}
