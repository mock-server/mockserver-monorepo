package org.mockserver.stop;

import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import static org.mockserver.log.model.LogEntry.LogMessageType.SERVER_CONFIGURATION;
import static org.slf4j.event.Level.WARN;

/**
 * The requests a server is still serving, so its stop can wait up to {@code stopDrainMillis} for them before it stops
 * the state that records them. The Netty server, the WAR servlets and the in-process server all stop this way.
 */
public final class InFlightRequests {

    private final AtomicInteger count = new AtomicInteger();

    public void started() {
        count.incrementAndGet();
    }

    public void finished() {
        count.decrementAndGet();
    }

    public void drain(Configuration configuration, MockServerLogger mockServerLogger) {
        drain(configuration, count::get, mockServerLogger);
    }

    /**
     * Wait up to {@code stopDrainMillis} for in-flight requests to complete. When the timeout is 0
     * draining is disabled and this returns immediately (pre-7.2 behaviour). If the timeout elapses
     * with requests still in flight a warning is logged and shutdown proceeds anyway.
     */
    public static void drain(Configuration configuration, IntSupplier requestsInFlight, MockServerLogger mockServerLogger) {
        long drainMillis = configuration != null
            ? configuration.stopDrainMillis()
            : ConfigurationProperties.stopDrainMillis();
        if (drainMillis <= 0 || requestsInFlight.getAsInt() <= 0) {
            return;
        }
        long deadline = System.currentTimeMillis() + drainMillis;
        while (requestsInFlight.getAsInt() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int remaining = requestsInFlight.getAsInt();
        if (remaining > 0 && mockServerLogger != null && mockServerLogger.isEnabledForInstance(WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(SERVER_CONFIGURATION)
                    .setLogLevel(WARN)
                    .setMessageFormat("graceful shutdown drain timeout of " + drainMillis + "ms elapsed with " + remaining + " request(s) still in flight, proceeding with shutdown")
            );
        }
    }
}
