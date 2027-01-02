package org.mockserver.client;

/**
 * A failure the client raises about a call it made. An error response from MockServer is the subclass
 * {@link ServerErrorException}. It is an {@link IllegalArgumentException} so that a 400 from MockServer, which is one,
 * is still caught as one; a failure to reach MockServer is a
 * {@link org.mockserver.httpclient.SocketConnectionException} instead.
 *
 * @author jamesdbloom
 */
public class ClientException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    ClientException(String message, Throwable cause) {
        super(message, cause);
    }

    ClientException(String message) {
        super(message);
    }

}
