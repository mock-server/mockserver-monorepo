package org.mockserver.grpc;

import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPInputStream;

/**
 * Inflates the gzip-compressed messages of one gRPC request or response body, one received chunk
 * of a request stream, or a whole request stream, bounding each message by
 * {@code maxGrpcMessageSize} and all of them together by the larger of {@code maxGrpcMessageSize}
 * and the body-size property ({@code maxRequestBodySize} or {@code maxResponseBodySize}).
 * Inflation stops as soon as either limit is passed.
 * <p>
 * Not thread-safe: one instance per body or stream, used from its event loop.
 */
final class GrpcDecompressionBudget {

    private static final int READ_BUFFER_SIZE = 4096;

    private final long limit;
    private final String subject;
    private final String property;
    private long decompressedBytes;

    private GrpcDecompressionBudget(long limit, String subject, String property) {
        this.limit = limit;
        this.subject = subject;
        this.property = property;
    }

    static GrpcDecompressionBudget forRequestBody(Configuration configuration) {
        return forRequest(configuration, "request body");
    }

    static GrpcDecompressionBudget forRequestStream(Configuration configuration) {
        return forRequest(configuration, "request stream");
    }

    static GrpcDecompressionBudget forRequestStreamChunk(Configuration configuration) {
        return forRequest(configuration, "request stream chunk");
    }

    static GrpcDecompressionBudget forResponseBody(Configuration configuration) {
        int maxBodySize = configuration != null ? configuration.maxResponseBodySize() : ConfigurationProperties.maxResponseBodySize();
        return new GrpcDecompressionBudget(Math.max(maxBodySize, GrpcFrameCodec.maxMessageSize(configuration)), "response body", "the larger of maxResponseBodySize and maxGrpcMessageSize");
    }

    private static GrpcDecompressionBudget forRequest(Configuration configuration, String subject) {
        int maxBodySize = configuration != null ? configuration.maxRequestBodySize() : ConfigurationProperties.maxRequestBodySize();
        return new GrpcDecompressionBudget(Math.max(maxBodySize, GrpcFrameCodec.maxMessageSize(configuration)), subject, "the larger of maxRequestBodySize and maxGrpcMessageSize");
    }

    long decompressedBytes() {
        return decompressedBytes;
    }

    byte[] gunzip(byte[] compressed, int maxMessageSize) throws IOException {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[READ_BUFFER_SIZE];
            long messageBytes = 0;
            while (true) {
                // ask for one byte more than either limit still allows, so passing it is seen
                // without inflating any further
                long allowed = Math.min(maxMessageSize - messageBytes, limit - decompressedBytes);
                int len = gis.read(buf, 0, (int) Math.max(1, Math.min(buf.length, allowed + 1)));
                if (len == -1) {
                    return bos.toByteArray();
                }
                messageBytes += len;
                if (messageBytes > maxMessageSize) {
                    throw new GrpcException(
                        "decompressed gRPC message size exceeds maximum allowed " + maxMessageSize + " (maxGrpcMessageSize)",
                        GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
                }
                decompressedBytes += len;
                if (decompressedBytes > limit) {
                    throw new GrpcException(
                        "decompressed gRPC " + subject + " size exceeds maximum allowed " + limit + " (" + property + ")",
                        GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
                }
                bos.write(buf, 0, len);
            }
        }
    }
}
