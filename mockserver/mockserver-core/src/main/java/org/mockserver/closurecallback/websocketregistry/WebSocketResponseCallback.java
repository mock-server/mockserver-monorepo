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

    /**
     * Called instead of {@link #handle} when the client replied with an error, whose text is {@code message}; by
     * default handles {@code clientError}, the 404 with that text a client error was answered with before.
     */
    default void clientFailed(String message, HttpResponse clientError) {
        handle(clientError);
    }

}
