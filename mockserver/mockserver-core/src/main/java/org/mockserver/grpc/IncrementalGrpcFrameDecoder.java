package org.mockserver.grpc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Incremental gRPC length-prefixed frame decoder that accumulates across multiple
 * {@code feed()} calls, retaining any trailing partial bytes for the next call.
 * <p>
 * Unlike {@link GrpcFrameCodec#decode(byte[])}, which operates on a complete buffer
 * and discards trailing partial frames (line ~49), this decoder preserves partial frames
 * across feeds so that a gRPC message split across multiple HTTP/2 DATA frames is
 * reassembled correctly.
 * <p>
 * Each gRPC frame has a 5-byte header: {@code [1-byte compressed flag][4-byte big-endian length][payload]}.
 * <p>
 * Thread-safety: NOT thread-safe. Expected to be used by a single Netty I/O thread
 * (per-stream handler, NOT {@code @Sharable}).
 */
public class IncrementalGrpcFrameDecoder {

    private static final int HEADER_LENGTH = 5;
    /**
     * Buffer headroom above the configured message size, so a single maximum-size message plus its
     * 5-byte header always fits. Previously hard-coded at 8 MiB, which silently defeated any
     * {@code maxGrpcMessageSize} above that: the streaming decoder rejected the message on buffer
     * capacity before the (raised) size limit was ever consulted.
     */
    private static int defaultMaxBufferSize(org.mockserver.configuration.Configuration configuration) {
        return Math.max(8 * 1024 * 1024, GrpcFrameCodec.maxMessageSize(configuration) * 2);
    }

    private final int maxBufferSize;
    /** Live configuration, when available; null falls back to the static property store. */
    private final org.mockserver.configuration.Configuration configuration;
    private byte[] buffer;
    private int position;
    /** True: the decompression budget covers one {@link #feed(byte[])}; false: the whole stream. */
    private final boolean budgetPerFeed;
    /** Bounds decompressed bytes held together; created on the first compressed frame it covers. */
    private GrpcDecompressionBudget decompressionBudget;

    /**
     * Creates a decoder with the default max buffer size (at least 8 MiB, and always above maxGrpcMessageSize).
     */
    public IncrementalGrpcFrameDecoder() {
        this((org.mockserver.configuration.Configuration) null);
    }

    /**
     * Preferred constructor: carries the live {@link org.mockserver.configuration.Configuration} so
     * {@code maxGrpcMessageSize} set on an instance (or via the DTO / {@code PUT /mockserver/config})
     * reaches the bidi streaming decoder too, not only the unary path.
     */
    public IncrementalGrpcFrameDecoder(org.mockserver.configuration.Configuration configuration) {
        this(defaultMaxBufferSize(configuration), configuration);
    }

    /**
     * Creates a decoder with a custom max buffer size.
     *
     * @param maxBufferSize maximum number of bytes that may be buffered; if exceeded a
     *                      {@link GrpcException} is thrown from {@link #feed(byte[])}
     */
    public IncrementalGrpcFrameDecoder(int maxBufferSize) {
        this(maxBufferSize, null);
    }

    public IncrementalGrpcFrameDecoder(int maxBufferSize, org.mockserver.configuration.Configuration configuration) {
        this(maxBufferSize, configuration, true);
    }

    /**
     * A decoder whose decompression budget covers the whole stream rather than one
     * {@link #feed(byte[])}, for a caller that does not stop reading while it processes a feed's
     * messages, so the messages of several feeds can be held at once.
     */
    public static IncrementalGrpcFrameDecoder wholeStreamBudget(org.mockserver.configuration.Configuration configuration) {
        return new IncrementalGrpcFrameDecoder(defaultMaxBufferSize(configuration), configuration, false);
    }

    private IncrementalGrpcFrameDecoder(int maxBufferSize, org.mockserver.configuration.Configuration configuration, boolean budgetPerFeed) {
        this.configuration = configuration;
        this.budgetPerFeed = budgetPerFeed;
        if (maxBufferSize < HEADER_LENGTH) {
            throw new IllegalArgumentException("maxBufferSize must be at least " + HEADER_LENGTH);
        }
        this.maxBufferSize = maxBufferSize;
        this.buffer = new byte[256];
        this.position = 0;
    }

    /**
     * Feeds a chunk of bytes into the decoder and returns a list of complete gRPC
     * message payloads (after stripping the 5-byte header and decompressing if needed).
     * <p>
     * Any trailing partial bytes are retained internally for the next feed.
     *
     * @param chunk bytes to append (may be empty or {@code null})
     * @return list of complete message payloads (never {@code null}; may be empty)
     * @throws GrpcException if the total buffered bytes exceed the configured cap,
     *                       if a frame header has invalid flag bits or exceeds
     *                       {@link GrpcFrameCodec#maxMessageSize()}, or if the messages
     *                       decompressed by this feed (or, with {@link #wholeStreamBudget},
     *                       by the whole stream) together exceed {@code maxRequestBodySize}
     */
    public List<byte[]> feed(byte[] chunk) {
        if (chunk == null || chunk.length == 0) {
            return Collections.emptyList();
        }
        if (budgetPerFeed) {
            decompressionBudget = null;
        }

        // use a long to compute the new total so a near-Integer.MAX_VALUE sum cannot overflow
        // negative and slip past the cap check
        long newTotalLong = (long) position + chunk.length;
        if (newTotalLong > maxBufferSize) {
            throw new GrpcException("gRPC frame decoder buffer exceeded maximum of " + maxBufferSize + " bytes",
                GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
        }
        int newTotal = (int) newTotalLong;

        ensureCapacity(newTotal);
        System.arraycopy(chunk, 0, buffer, position, chunk.length);
        position = newTotal;

        List<byte[]> messages = new ArrayList<>();
        int offset = 0;

        while (offset + HEADER_LENGTH <= position) {
            byte compressedFlag = buffer[offset];
            if ((compressedFlag & ~1) != 0) {
                throw new GrpcException("gRPC frame has reserved flag bits set: " + compressedFlag);
            }

            int length = ((buffer[offset + 1] & 0xFF) << 24)
                | ((buffer[offset + 2] & 0xFF) << 16)
                | ((buffer[offset + 3] & 0xFF) << 8)
                | (buffer[offset + 4] & 0xFF);

            int maxMessageSize = GrpcFrameCodec.maxMessageSize(configuration);
            if (length < 0 || length > maxMessageSize) {
                throw new GrpcException(
                    "gRPC message size " + length + " exceeds maximum allowed " + maxMessageSize,
                    GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED);
            }

            if (offset + HEADER_LENGTH + length > position) {
                break;
            }

            byte[] payload = new byte[length];
            System.arraycopy(buffer, offset + HEADER_LENGTH, payload, 0, length);

            if (compressedFlag == 1) {
                if (decompressionBudget == null) {
                    decompressionBudget = budgetPerFeed
                        ? GrpcDecompressionBudget.forRequestStreamChunk(configuration)
                        : GrpcDecompressionBudget.forRequestStream(configuration);
                }
                try {
                    payload = decompressionBudget.gunzip(payload, maxMessageSize);
                } catch (java.io.IOException e) {
                    throw new GrpcException("Failed to gzip decompress gRPC message", e);
                }
            }

            messages.add(payload);
            offset += HEADER_LENGTH + length;
        }

        // Compact: move any leftover bytes to the front of the buffer
        int remaining = position - offset;
        if (remaining > 0 && offset > 0) {
            System.arraycopy(buffer, offset, buffer, 0, remaining);
        }
        position = remaining;

        return messages;
    }

    /**
     * Returns {@code true} if there are buffered bytes awaiting more data to form a
     * complete frame.
     */
    public boolean hasBufferedBytes() {
        return position > 0;
    }

    private void ensureCapacity(int needed) {
        if (needed > buffer.length) {
            int newSize = Math.max(buffer.length * 2, needed);
            if (newSize > maxBufferSize) {
                newSize = maxBufferSize;
            }
            byte[] newBuffer = new byte[newSize];
            System.arraycopy(buffer, 0, newBuffer, 0, position);
            buffer = newBuffer;
        }
    }
}
