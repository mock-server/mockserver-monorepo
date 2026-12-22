package org.mockserver.openapi.examples;

/**
 * Thrown when generating an example from a schema would exceed the per-run
 * {@link GenerationBudget}, or the total for one OpenAPI import. It extends
 * {@link IllegalArgumentException} because the schema is the bad input, so a control-plane caller
 * that lets it propagate (an OpenAPI import over its total) answers {@code 400}.
 */
public class GeneratedExampleTooLargeException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final boolean importTotalExceeded;

    public GeneratedExampleTooLargeException(String message) {
        this(message, false);
    }

    public GeneratedExampleTooLargeException(String message, boolean importTotalExceeded) {
        super(message);
        this.importTotalExceeded = importTotalExceeded;
    }

    /**
     * @return {@code true} when the total for a whole OpenAPI import was exceeded, rather than the
     * limit for one example; the import then fails instead of skipping one example
     */
    public boolean isImportTotalExceeded() {
        return importTotalExceeded;
    }
}
