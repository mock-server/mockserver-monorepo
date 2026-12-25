package org.mockserver.grpc;

import org.junit.Test;
import org.mockserver.configuration.Configuration;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;

/**
 * The decompressed messages of one gRPC body, one received stream chunk, or (for HTTP/3) one
 * whole stream are bounded <em>together</em>, not only one by one: by the larger of
 * {@code maxGrpcMessageSize} and {@code maxRequestBodySize} for a request, and of
 * {@code maxGrpcMessageSize} and {@code maxResponseBodySize} for a response.
 * <p>
 * Every limit is set on a {@link Configuration} instance and kept to a few KB, so the inputs stay
 * small and no global state is touched.
 */
public class GrpcDecompressionTotalLimitTest {

    private static final int MESSAGE_LIMIT = 1000;
    private static final int BODY_LIMIT = 2000;
    private static final int MESSAGE_SIZE = 900;

    private static Configuration configuration() {
        return Configuration.configuration()
            .maxGrpcMessageSize(MESSAGE_LIMIT)
            .maxRequestBodySize(BODY_LIMIT)
            .maxResponseBodySize(3 * BODY_LIMIT);
    }

    private static byte[] message(int index) {
        byte[] message = new byte[MESSAGE_SIZE];
        Arrays.fill(message, (byte) ('a' + index));
        return message;
    }

    private static byte[] frames(int count, boolean compress) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            body.writeBytes(GrpcFrameCodec.encode(message(i), compress));
        }
        return body.toByteArray();
    }

    private static void assertMessages(List<byte[]> decoded, int count) {
        assertThat(decoded.size(), is(count));
        for (int i = 0; i < count; i++) {
            assertThat(decoded.get(i), is(message(i)));
        }
    }

    @Test
    public void shouldRefuseARequestBodyWhoseMessagesTogetherDecompressPastTheLimit() {
        // each message is under maxGrpcMessageSize, but three of them pass maxRequestBodySize
        byte[] body = frames(3, true);

        GrpcException exception = assertThrows(GrpcException.class,
            () -> GrpcFrameCodec.decode(body, "gzip", configuration()));

        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxRequestBodySize"));
        assertThat(exception.getMessage(), containsString(String.valueOf(BODY_LIMIT)));
    }

    @Test
    public void shouldDecodeCompressedMessagesWithinTheLimitExactlyAsUncompressedOnes() {
        List<byte[]> compressed = GrpcFrameCodec.decode(frames(2, true), "gzip", configuration());
        List<byte[]> uncompressed = GrpcFrameCodec.decode(frames(2, false), null, configuration());

        assertMessages(compressed, 2);
        assertMessages(uncompressed, 2);
    }

    @Test
    public void shouldNotCountUncompressedMessagesAgainstTheDecompressedTotal() {
        assertMessages(GrpcFrameCodec.decode(frames(5, false), null, configuration()), 5);
    }

    @Test
    public void shouldAlwaysAllowOneMessageUpToMaxGrpcMessageSizeEvenWhenTheBodyLimitIsSmaller() {
        // someone who raised maxGrpcMessageSize above maxRequestBodySize keeps receiving one such
        // compressed message, as before; a second one passes the larger of the two limits
        Configuration configuration = configuration().maxRequestBodySize(100);

        assertMessages(GrpcFrameCodec.decode(frames(1, true), "gzip", configuration), 1);

        GrpcException exception = assertThrows(GrpcException.class,
            () -> GrpcFrameCodec.decode(frames(2, true), "gzip", configuration));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxRequestBodySize"));
    }

    @Test
    public void shouldStillReportASingleOversizeMessageAgainstMaxGrpcMessageSize() {
        byte[] oversize = GrpcFrameCodec.encode(new byte[MESSAGE_LIMIT + 1], true);

        GrpcException exception = assertThrows(GrpcException.class,
            () -> GrpcFrameCodec.decode(oversize, "gzip", configuration()));

        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxGrpcMessageSize"));
    }

    @Test
    public void shouldBoundAResponseBodyByMaxResponseBodySize() {
        // three messages pass the request limit but fit the (larger) response limit
        assertMessages(GrpcFrameCodec.decodeResponse(frames(3, true), configuration()), 3);

        GrpcException exception = assertThrows(GrpcException.class,
            () -> GrpcFrameCodec.decodeResponse(frames(7, true), configuration()));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxResponseBodySize"));
    }

    /**
     * A stream's handler converts each feed's messages before it reads more, so only the messages of
     * one feed are held together: a compressed stream may pass the limit over many feeds.
     */
    @Test
    public void shouldNotLimitACompressedStreamAcrossFeeds() {
        IncrementalGrpcFrameDecoder decoder = new IncrementalGrpcFrameDecoder(configuration());
        for (int i = 0; i < 10; i++) {
            assertThat(decoder.feed(GrpcFrameCodec.encode(message(i), true)).get(0), is(message(i)));
        }
    }

    @Test
    public void shouldRefuseAWholeStreamBudgetStreamWhoseMessagesTogetherDecompressPastTheLimitAcrossFeeds() {
        IncrementalGrpcFrameDecoder decoder = IncrementalGrpcFrameDecoder.wholeStreamBudget(configuration());

        assertThat(decoder.feed(GrpcFrameCodec.encode(message(0), true)).get(0), is(message(0)));
        assertThat(decoder.feed(GrpcFrameCodec.encode(message(1), true)).get(0), is(message(1)));

        GrpcException exception = assertThrows(GrpcException.class,
            () -> decoder.feed(GrpcFrameCodec.encode(message(2), true)));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxRequestBodySize"));
    }

    @Test
    public void shouldStopInflatingOneByteAfterTheLimit() throws Exception {
        // about 1 KB of gzip that would inflate to 1 MiB, far past the 2000-byte total
        byte[] compressed = gzip(new byte[1024 * 1024]);
        GrpcDecompressionBudget budget = GrpcDecompressionBudget.forRequestBody(configuration());

        GrpcException exception = assertThrows(GrpcException.class, () -> budget.gunzip(compressed, Integer.MAX_VALUE));

        assertThat(exception.getMessage(), containsString("maxRequestBodySize"));
        assertThat(budget.decompressedBytes(), is((long) BODY_LIMIT + 1));
    }

    private static byte[] gzip(byte[] data) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gos = new java.util.zip.GZIPOutputStream(bos)) {
            gos.write(data);
        }
        return bos.toByteArray();
    }

    @Test
    public void shouldRefuseAStreamWhoseMessagesInOneFeedTogetherDecompressPastTheLimit() {
        IncrementalGrpcFrameDecoder decoder = new IncrementalGrpcFrameDecoder(configuration());

        GrpcException exception = assertThrows(GrpcException.class, () -> decoder.feed(frames(3, true)));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
        assertThat(exception.getMessage(), containsString("maxRequestBodySize"));
    }

    @Test
    public void shouldNotLimitAnUncompressedStream() {
        IncrementalGrpcFrameDecoder decoder = new IncrementalGrpcFrameDecoder(configuration());
        for (int i = 0; i < 10; i++) {
            assertThat(decoder.feed(GrpcFrameCodec.encode(message(i), false)).get(0), is(message(i)));
        }
    }

    @Test
    public void shouldReportAFullStreamBufferAsResourceExhausted() {
        IncrementalGrpcFrameDecoder decoder = new IncrementalGrpcFrameDecoder(16);

        GrpcException exception = assertThrows(GrpcException.class, () -> decoder.feed(new byte[17]));
        assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
    }
}
