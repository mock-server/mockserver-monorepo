package org.mockserver.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;

/**
 * A message sent in fragments is joined copying each byte of its small fragments about once, and none of its large
 * ones, and a message over the limit closes the WebSocket with 1009.
 */
public class MessageTooBigClosingAggregatorTest {

    /** Counts the bytes of every buffer the aggregator allocates, which are its copies. */
    private static final class CountingAllocator extends AbstractByteBufAllocator {
        private final AtomicLong allocated = new AtomicLong();

        private CountingAllocator() {
            super(false);
        }

        @Override
        protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
            allocated.addAndGet(initialCapacity);
            return Unpooled.buffer(initialCapacity, maxCapacity);
        }

        @Override
        protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
            allocated.addAndGet(initialCapacity);
            return Unpooled.directBuffer(initialCapacity, maxCapacity);
        }

        @Override
        public boolean isDirectBufferPooled() {
            return false;
        }
    }

    private static EmbeddedChannel channel(MessageTooBigClosingAggregator aggregator, CountingAllocator allocator) {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.config().setAllocator(allocator);
        channel.pipeline().addLast(aggregator);
        return channel;
    }

    private static long joinFragments(int limit, int fragments, int fragmentBytes, CountingAllocator allocator) {
        EmbeddedChannel channel = channel(new MessageTooBigClosingAggregator(limit), allocator);
        byte[] fragment = "a".repeat(fragmentBytes).getBytes(StandardCharsets.UTF_8);
        channel.writeInbound(new TextWebSocketFrame(false, 0, Unpooled.wrappedBuffer(fragment)));
        for (int i = 1; i < fragments; i++) {
            channel.writeInbound(new ContinuationWebSocketFrame(i == fragments - 1, 0, Unpooled.wrappedBuffer(fragment)));
        }
        TextWebSocketFrame joined = channel.readInbound();
        // read before the checks below, which copy the message to decode it
        long copied = allocator.allocated.get();
        try {
            assertThat(joined, notNullValue());
            assertThat(joined.content().readableBytes(), is(fragments * fragmentBytes));
            assertThat(joined.text().chars().allMatch(c -> c == 'a'), is(true));
        } finally {
            joined.release();
            channel.finishAndReleaseAll();
        }
        return copied;
    }

    @Test
    public void shouldCopyEachByteOfAMessageSentInOneByteFragmentsAboutOnce() {
        int fragments = 200_000;

        long copied = joinFragments(16 * 1024 * 1024, fragments, 1, new CountingAllocator());

        assertThat(copied, lessThan(2L * fragments));
    }

    @Test
    public void shouldNotCopyAMessageSentInLargeFragments() {
        int fragmentBytes = 8 * 1024;
        int fragments = 2 * MessageTooBigClosingAggregator.MERGE_RUN + 10;

        long copied = joinFragments(32 * 1024 * 1024, fragments, fragmentBytes, new CountingAllocator());

        assertThat(copied, lessThan((long) fragmentBytes));
    }

    @Test
    public void shouldCloseWith1009AMessageOverTheLimit() {
        AtomicReference<CorruptedWebSocketFrameException> raised = new AtomicReference<>();
        EmbeddedChannel channel = channel(new MessageTooBigClosingAggregator(10) {
            @Override
            protected void messageTooBig(ChannelHandlerContext ctx, CorruptedWebSocketFrameException cause) {
                raised.set(cause);
            }
        }, new CountingAllocator());

        channel.writeInbound(new TextWebSocketFrame(false, 0, Unpooled.wrappedBuffer("123456".getBytes(StandardCharsets.UTF_8))));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, Unpooled.wrappedBuffer("789012".getBytes(StandardCharsets.UTF_8))));

        CloseWebSocketFrame close = channel.readOutbound();
        try {
            assertThat(close.statusCode(), is(1009));
            assertThat(close.reasonText(), is("Max message length of 10 has been exceeded."));
            assertThat(raised.get().closeStatus().code(), is(1009));
        } finally {
            close.release();
            channel.finishAndReleaseAll();
        }
    }
}
