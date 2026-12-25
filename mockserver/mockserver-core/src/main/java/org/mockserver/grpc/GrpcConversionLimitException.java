package org.mockserver.grpc;

/**
 * A gRPC message whose conversion between protobuf and JSON would pass a {@link GrpcConversionBudget}
 * limit. It is reported to the client as {@code RESOURCE_EXHAUSTED}, the status for a message over the
 * receive-size limit, when the client sent the message; see {@link #asResponseFailure()}.
 */
public class GrpcConversionLimitException extends GrpcException {

    // a share of the heap names no size the client is told
    private static final String HEAP_REMEDY = "; raise the JVM maximum heap (-Xmx)";

    private final String limitDetail;

    public GrpcConversionLimitException(String message) {
        this(message, null);
    }

    private GrpcConversionLimitException(String message, String limitDetail) {
        super(message, GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
        this.limitDetail = limitDetail;
    }

    /**
     * The refusal of {@code what} for passing {@code limit} {@code unit}, set by {@code source}. A limit set by
     * a share of the heap is reported with its remedy and without its size, which only the server's log shows.
     */
    static GrpcConversionLimitException exceeded(String what, long limit, String unit, String source) {
        if (source.contains(GrpcConversionBudget.HEAP)) {
            return new GrpcConversionLimitException(what + " exceeded the limit set by " + source + HEAP_REMEDY, "maximum of " + limit + " " + unit);
        }
        return new GrpcConversionLimitException(what + " exceeded maximum of " + limit + " " + unit + ", set by " + source);
    }

    /**
     * The size of a limit set by a share of the heap, for the server's log, or {@code null}.
     */
    public String limitDetail() {
        return limitDetail;
    }

    /**
     * The same refusal for a message the server was to send, which is the server's failure, not the
     * client's, so it is reported as {@code INTERNAL}.
     */
    public GrpcException asResponseFailure() {
        return new GrpcException(getMessage(), this, GrpcStatusMapper.GrpcStatusCode.INTERNAL);
    }
}
