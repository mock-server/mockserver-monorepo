package org.mockserver.mappers;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpObject;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.junit.Test;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.HttpResponse;
import org.slf4j.event.Level;

import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.model.ConnectionOptions.connectionOptions;
import static org.mockserver.model.HttpResponse.response;

/**
 * A chunked response is cut into slices of one body buffer, into at most {@link BodyDecoderEncoder#MAX_CHUNKS}
 * chunks, and is otherwise cut exactly as before: the same chunk boundaries and the same bytes on the wire.
 */
public class ChunkedResponseMappingTest {

    private final MockServerHttpResponseToFullHttpResponse mapper = new MockServerHttpResponseToFullHttpResponse(new MockServerLogger());

    @Test
    public void shouldCutBodiesAtTheSameBoundariesAsCopyingEachChunk() {
        Random random = new Random(8);
        for (int length = 0; length <= 300; length++) {
            byte[] body = new byte[length];
            random.nextBytes(body);
            for (int chunkSize = 1; chunkSize <= 40; chunkSize++) {
                List<byte[]> chunks = contentsOf(mapper.mapMockServerResponseToNettyResponse(chunked(body, chunkSize)));
                assertThat("length " + length + " chunkSize " + chunkSize, chunks.size(), is(copiedChunks(body, chunkSize).size()));
                for (int i = 0; i < chunks.size(); i++) {
                    assertThat("length " + length + " chunkSize " + chunkSize + " chunk " + i, Arrays.equals(chunks.get(i), copiedChunks(body, chunkSize).get(i)), is(true));
                }
            }
        }
    }

    @Test
    public void shouldWriteTheSameChunkedWireBytes() {
        String text = wireBytesOf(response("some_long_response_body_delivered_in_chunks")
            .withConnectionOptions(connectionOptions().withChunkSize(10)));

        assertThat(text, startsWith("HTTP/1.1 200 OK\r\n"));
        assertThat(text, containsString("transfer-encoding: chunked\r\n"));
        assertThat(text, not(containsString("content-length")));
        assertThat(text.substring(text.indexOf("\r\n\r\n") + 4), is(
            "a\r\nsome_long_\r\n" +
                "a\r\nresponse_b\r\n" +
                "a\r\nody_delive\r\n" +
                "a\r\nred_in_chu\r\n" +
                "3\r\nnks\r\n" +
                "0\r\n\r\n"));
    }

    @Test
    public void shouldSendTheWholeBodyAsOneChunkForAChunkSizeOfZeroOrLess() {
        for (int chunkSize : new int[]{0, -1}) {
            String text = wireBytesOf(response("some_long_response_body_delivered_in_chunks")
                .withConnectionOptions(connectionOptions().withChunkSize(chunkSize)));

            assertThat("chunkSize " + chunkSize, text, startsWith("HTTP/1.1 200 OK\r\n"));
            assertThat("chunkSize " + chunkSize, text, containsString("transfer-encoding: chunked\r\n"));
            assertThat("chunkSize " + chunkSize, text, not(containsString("content-length")));
            assertThat("chunkSize " + chunkSize, text.substring(text.indexOf("\r\n\r\n") + 4), is(
                "2b\r\nsome_long_response_body_delivered_in_chunks\r\n0\r\n\r\n"));
        }
    }

    @Test
    public void shouldSliceTheBodyWithoutCopyingIt() {
        byte[] body = new byte[1000];
        new Random(3).nextBytes(body);

        ByteBuf[] chunks = BodyDecoderEncoder.chunks(Unpooled.wrappedBuffer(body), 64);
        try {
            assertThat(chunks.length, is(16));
            for (int i = 0; i < chunks.length; i++) {
                assertThat("chunk " + i + " is a view of the body's own array", chunks[i].array(), sameInstance(body));
                assertThat(chunks[i].arrayOffset() + chunks[i].readerIndex(), is(i * 64));
            }
        } finally {
            for (ByteBuf chunk : chunks) {
                chunk.release();
            }
        }
    }

    @Test
    public void shouldFreeTheBodyOnceEveryChunkIsReleased() {
        ByteBuf body = Unpooled.buffer(100).writeBytes(new byte[100]);

        ByteBuf[] chunks = BodyDecoderEncoder.chunks(body, 7);

        assertThat(chunks.length, is(15));
        for (int i = 0; i < chunks.length; i++) {
            assertThat(body.refCnt(), is(chunks.length - i));
            chunks[i].release();
        }
        assertThat(body.refCnt(), is(0));
    }

    @Test
    public void shouldKeepTheChunkSizeUpToTheChunkLimit() {
        int limit = BodyDecoderEncoder.MAX_CHUNKS;
        assertThat(BodyDecoderEncoder.effectiveChunkSize(limit, 1), is(1));
        assertThat(BodyDecoderEncoder.effectiveChunkSize(limit * 10, 10), is(10));
        assertThat(BodyDecoderEncoder.effectiveChunkSize(limit * 10, 4096), is(4096));
        assertThat(BodyDecoderEncoder.effectiveChunkSize(Integer.MAX_VALUE, Integer.MAX_VALUE), is(Integer.MAX_VALUE));
    }

    @Test
    public void shouldRaiseTheChunkSizeOnlyAsFarAsTheChunkLimitNeeds() {
        int limit = BodyDecoderEncoder.MAX_CHUNKS;
        assertThat(BodyDecoderEncoder.effectiveChunkSize(limit + 1, 1), is(2));
        assertThat(BodyDecoderEncoder.effectiveChunkSize(limit * 10 + 1, 10), is(11));
        assertThat(BodyDecoderEncoder.effectiveChunkSize(Integer.MAX_VALUE, 1), is((int) ((Integer.MAX_VALUE + (long) limit - 1) / limit)));
    }

    @Test
    public void shouldCutALargeBodyWithASmallChunkSizeIntoNoMoreThanTheChunkLimit() {
        byte[] body = new byte[1024 * 1024];
        new Random(5).nextBytes(body);

        List<DefaultHttpObject> messages = mapper.mapMockServerResponseToNettyResponse(chunked(body, 1));
        List<byte[]> chunks = contentsOf(messages);

        assertThat(chunks.size(), is(BodyDecoderEncoder.MAX_CHUNKS));
        assertThat(chunks.stream().allMatch(chunk -> chunk.length == 64), is(true));
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        chunks.forEach(joined::writeBytes);
        assertThat(Arrays.equals(joined.toByteArray(), body), is(true));
    }

    @Test
    public void shouldBoundWhatMappingALargeBodyWithASmallChunkSizeAllocates() {
        byte[] body = new byte[10 * 1024 * 1024];
        new Random(7).nextBytes(body);
        HttpResponse response = chunked(body, 1);
        releaseAll(mapper.mapMockServerResponseToNettyResponse(response));

        List<List<DefaultHttpObject>> mapped = new ArrayList<>();
        long allocated = allocatedBy(() -> mapped.add(mapper.mapMockServerResponseToNettyResponse(response)));
        try {
            assertThat(mapped.get(0).size(), is(BodyDecoderEncoder.MAX_CHUNKS + 1));
            // cutting a 10 MiB body copied into 10,485,760 one-byte chunks allocated well over 1 GB
            assertThat("allocated " + allocated, allocated, lessThan(8L * 1024 * 1024));
        } finally {
            releaseAll(mapped.get(0));
        }
    }

    @Test
    public void shouldWarnWhenTheChunkSizeIsRaised() {
        MockServerLogger logger = mock(MockServerLogger.class);
        when(logger.isEnabledForInstance(any(Level.class))).thenReturn(true);
        MockServerHttpResponseToFullHttpResponse warningMapper = new MockServerHttpResponseToFullHttpResponse(logger);

        releaseAll(warningMapper.mapMockServerResponseToNettyResponse(chunked(new byte[BodyDecoderEncoder.MAX_CHUNKS], 1)));
        verify(logger, never()).logEvent(any(LogEntry.class));

        releaseAll(warningMapper.mapMockServerResponseToNettyResponse(chunked(new byte[BodyDecoderEncoder.MAX_CHUNKS + 1], 1)));
        verify(logger).logEvent(argThat(entry -> entry.getLogLevel() == Level.WARN
            && entry.getMessageFormat().startsWith("chunkSize {} would cut the {} byte response body into more than {} chunks")
            && Arrays.equals(entry.getArguments(), new Object[]{1, BodyDecoderEncoder.MAX_CHUNKS + 1, BodyDecoderEncoder.MAX_CHUNKS, 2})));
    }

    @Test
    public void shouldSendAResponseWithTrailersAsChunksWithTheTrailersOnTheLast() {
        HttpResponse response = response("abcdefghij")
            .withTrailer("x-checksum", "123")
            .withConnectionOptions(connectionOptions().withChunkSize(4));

        List<DefaultHttpObject> messages = mapper.mapMockServerResponseToNettyResponse(response);
        try {
            assertThat(messages.size(), is(4));
            LastHttpContent last = (LastHttpContent) messages.get(3);
            assertThat(last.trailingHeaders().get("x-checksum"), is("123"));
            assertThat(new String(bytesOf(last), StandardCharsets.UTF_8), is("ij"));
        } finally {
            releaseAll(messages);
        }
    }

    private static HttpResponse chunked(byte[] body, int chunkSize) {
        return response().withBody(new BinaryBody(body)).withConnectionOptions(connectionOptions().withChunkSize(chunkSize));
    }

    /**
     * How a body was cut before: a new array for each chunk, the last one shorter, and the whole body as one
     * chunk when it is no longer than the chunk size.
     */
    private static List<byte[]> copiedChunks(byte[] body, int chunkSize) {
        List<byte[]> chunks = new ArrayList<>();
        if (chunkSize >= body.length) {
            chunks.add(body);
            return chunks;
        }
        for (int start = 0; start < body.length; start += chunkSize) {
            chunks.add(Arrays.copyOfRange(body, start, Math.min(body.length, start + chunkSize)));
        }
        return chunks;
    }

    /**
     * The contents of the messages after the head, releasing them; the last must end the response.
     */
    private static List<byte[]> contentsOf(List<DefaultHttpObject> messages) {
        try {
            assertThat(messages.get(0), not(instanceOf(HttpContent.class)));
            assertThat(messages.get(messages.size() - 1), instanceOf(LastHttpContent.class));
            List<byte[]> contents = new ArrayList<>();
            for (DefaultHttpObject message : messages.subList(1, messages.size())) {
                contents.add(bytesOf((HttpContent) message));
            }
            return contents;
        } finally {
            releaseAll(messages);
        }
    }

    /**
     * The bytes an HTTP/1.1 encoder writes for {@code response}.
     */
    private String wireBytesOf(HttpResponse response) {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpResponseEncoder());
        try {
            for (DefaultHttpObject message : mapper.mapMockServerResponseToNettyResponse(response)) {
                channel.writeOutbound(message);
            }
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            for (ByteBuf out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
                byte[] bytes = new byte[out.readableBytes()];
                out.readBytes(bytes);
                wire.writeBytes(bytes);
                out.release();
            }
            return wire.toString(StandardCharsets.ISO_8859_1);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static byte[] bytesOf(HttpContent content) {
        ByteBuf buffer = content.content();
        byte[] bytes = new byte[buffer.readableBytes()];
        buffer.getBytes(buffer.readerIndex(), bytes);
        return bytes;
    }

    private static void releaseAll(List<DefaultHttpObject> messages) {
        messages.forEach(ReferenceCountUtil::release);
    }

    private static long allocatedBy(Runnable runnable) {
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat("this JVM measures the bytes a thread allocates", threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(), is(true));
        long before = threads.getCurrentThreadAllocatedBytes();
        runnable.run();
        return threads.getCurrentThreadAllocatedBytes() - before;
    }
}
