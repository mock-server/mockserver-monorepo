package org.mockserver.closurecallback.websocketregistry;

import org.mockserver.model.HttpResponse;

/**
 * @author jamesdbloom
 */
public interface WebSocketResponseCallback {

    void handle(HttpResponse httpResponse);

    /**
     * Called instead of {@link #handle} when the client this callback waits on has gone and will never reply.
     */
    default void clientGone() {
        handle(HttpResponse.notFoundResponse());
    }

}
