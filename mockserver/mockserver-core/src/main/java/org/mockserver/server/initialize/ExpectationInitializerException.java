package org.mockserver.server.initialize;

/**
 * Thrown when an expectation initializer (initialization JSON / OpenAPI file or initialization class)
 * fails to load and {@code failOnInitializationError} is enabled, so that the failure aborts server
 * startup instead of being logged at WARN and ignored.
 *
 * @author jamesdbloom
 */
public class ExpectationInitializerException extends RuntimeException {

    static final String OPENAPI_FILE = "OpenAPI file";

    private final String sourceType;
    private final String source;

    public ExpectationInitializerException(String message, Throwable cause) {
        this(message, null, null, cause);
    }

    public ExpectationInitializerException(String message, String sourceType, String source, Throwable cause) {
        super(message, cause);
        this.sourceType = sourceType;
        this.source = source;
    }

    /**
     * What did not load, such as "JSON file"; null when not known.
     */
    public String getSourceType() {
        return sourceType;
    }

    /**
     * The path, or class name, of what did not load; null when not known.
     */
    public String getSource() {
        return source;
    }

    public boolean isOpenAPI() {
        return OPENAPI_FILE.equals(sourceType);
    }
}
