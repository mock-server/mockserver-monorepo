package org.mockserver.grpc;

import java.util.concurrent.atomic.AtomicLong;

/**
 * What one conversion holds of the memory all gRPC conversions in progress may take together, its
 * {@link GrpcConversionBudget#inFlightLimit()}: the estimated decoded size of each message while it is decoded,
 * and the JSON while it is built. Amounts below {@link GrpcConversionBudget#reserveThreshold()} are not
 * reserved.
 */
class GrpcConversionReservation implements AutoCloseable {

    private static final AtomicLong IN_FLIGHT = new AtomicLong();

    private final GrpcConversionBudget budget;
    private long held;

    GrpcConversionReservation(GrpcConversionBudget budget) {
        this.budget = budget;
    }

    /**
     * Reserves {@code bytes} if it is not below the threshold, refusing the conversion if the conversions in
     * progress would then hold more than the limit.
     *
     * @return what was reserved, to pass to {@link #release}
     */
    long reserve(long bytes) {
        if (bytes < budget.reserveThreshold() || bytes <= 0) {
            return 0;
        }
        return reserveAlways(bytes);
    }

    /**
     * Reserves {@code bytes} whatever its size.
     */
    long reserveAlways(long bytes) {
        long total = IN_FLIGHT.addAndGet(bytes);
        if (total > budget.inFlightLimit()) {
            IN_FLIGHT.addAndGet(-bytes);
            throw GrpcConversionLimitException.exceeded("gRPC message conversions in progress", budget.inFlightLimit(), "bytes", GrpcConversionBudget.IN_FLIGHT_HEAP_SHARE);
        }
        held += bytes;
        return bytes;
    }

    void release(long bytes) {
        if (bytes > 0) {
            held -= bytes;
            IN_FLIGHT.addAndGet(-bytes);
        }
    }

    @Override
    public void close() {
        release(held);
    }

    long threshold() {
        return budget.reserveThreshold();
    }

    static long inFlight() {
        return IN_FLIGHT.get();
    }
}
