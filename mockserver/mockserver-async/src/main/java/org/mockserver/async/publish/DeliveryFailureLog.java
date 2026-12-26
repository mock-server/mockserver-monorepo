package org.mockserver.async.publish;

import org.mockserver.async.ReportedText;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Logs failed Kafka deliveries from the producer callback: at most {@link ReportedText#MAX_REPORTED_FAILURES}
 * between two flushes, each cut, and then the count of the rest. Kafka puts the whole topic name in its error text.
 */
final class DeliveryFailureLog {

    static final int MAX_DETAIL_LENGTH = 100;

    private final String description;
    private final Consumer<String> warnings;
    private final AtomicInteger failures = new AtomicInteger();

    DeliveryFailureLog(String description, Consumer<String> warnings) {
        this.description = description;
        this.warnings = warnings;
    }

    void failed(String channel, Exception exception) {
        if (failures.incrementAndGet() <= ReportedText.MAX_REPORTED_FAILURES) {
            warnings.accept("Failed to deliver " + description + " to Kafka topic '" + ReportedText.name(channel) + "': "
                + ReportedText.cut(exception.getMessage(), MAX_DETAIL_LENGTH));
        }
    }

    /** Called after each flush: reports the failures not logged one by one, and starts counting again. */
    void flushed() {
        int unlogged = failures.getAndSet(0) - ReportedText.MAX_REPORTED_FAILURES;
        if (unlogged > 0) {
            warnings.accept("Failed to deliver " + unlogged + " more " + description + "s to Kafka, not logged"
                + " (ReportedText.MAX_REPORTED_FAILURES)");
        }
    }
}
