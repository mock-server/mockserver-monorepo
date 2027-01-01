package org.mockserver.openapi;

/**
 * An OpenAPI spec that would grow past its expansion limits, or take more CPU time to load than it may; see
 * {@link OpenAPIExpansionLimits}.
 */
final class OpenAPISpecTooLargeException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    OpenAPISpecTooLargeException(String message) {
        super(message);
    }

    OpenAPISpecTooLargeException(String message, Throwable cause) {
        super(message, cause);
    }
}
