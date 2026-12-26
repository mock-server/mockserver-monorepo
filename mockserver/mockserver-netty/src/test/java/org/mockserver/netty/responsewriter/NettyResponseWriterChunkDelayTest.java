package org.mockserver.netty.responsewriter;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.GenericFutureListener;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.Delay;
import org.mockserver.model.HttpResponse;
import org.mockserver.netty.InFlightRequest;
import org.mockserver.scheduler.Scheduler;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.ConnectionOptions.connectionOptions;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A response with a {@code chunkDelay} is written one chunk at a time, each due {@code chunkDelay} after the one
 * before, counted from when its head was written; only the next chunk is ever scheduled, and a client that goes
 * away has every chunk not yet written released.
 */
public class NettyResponseWriterChunkDelayTest {

    @Test
    public void shouldWriteEachChunkWhenItIsDue() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), new ChannelOutboundHandlerAdapter());
        channel.freezeTime();
        try {
            writer(channel.pipeline().lastContext()).writeResponse(request("/chunked").withKeepAlive(true), chunked("abcdefghij", 4, 100), false);
            channel.runPendingTasks();
            String head = written(channel);
            assertThat(head, startsWith("HTTP/1.1 200 OK\r\n"));
            assertThat(head, endsWith("\r\n\r\n"));

            assertThat(writtenAfter(channel, 99), is(""));
            assertThat(writtenAfter(channel, 1), is("4\r\nabcd\r\n"));
            assertThat(writtenAfter(channel, 99), is(""));
            assertThat(writtenAfter(channel, 1), is("4\r\nefgh\r\n"));
            assertThat(writtenAfter(channel, 100), is("2\r\nij\r\n0\r\n\r\n"));
            assertThat(channel.isOpen(), is(true));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldWriteEveryOverdueChunkAtOnce() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpServerCodec(), new ChannelOutboundHandlerAdapter());
        channel.freezeTime();
        try {
            writer(channel.pipeline().lastContext()).writeResponse(request("/chunked").withKeepAlive(true), chunked("abcdefghij", 4, 100), false);
            channel.runPendingTasks();
            written(channel);

            assertThat(writtenAfter(channel, 250), is("4\r\nabcd\r\n4\r\nefgh\r\n"));
            assertThat(writtenAfter(channel, 50), is("2\r\nij\r\n0\r\n\r\n"));
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldScheduleOnlyTheNextChunk() throws Exception {
        MockTicker ticker = Ticker.newMockTicker();
        List<Runnable> tasks = new ArrayList<>();
        List<Long> waitNanos = new ArrayList<>();
        EventExecutor executor = mock(EventExecutor.class);
        when(executor.ticker()).thenReturn(ticker);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            tasks.add(invocation.getArgument(0));
            waitNanos.add(invocation.<TimeUnit>getArgument(2).toNanos(invocation.getArgument(1)));
            return null;
        });
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        ChannelFuture future = mock(ChannelFuture.class);
        when(future.isSuccess()).thenReturn(true);
        when(future.channel()).thenReturn(channel);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<GenericFutureListener<ChannelFuture>> listeners = ArgumentCaptor.forClass(GenericFutureListener.class);
        when(future.addListener(listeners.capture())).thenReturn(future);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.executor()).thenReturn(executor);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.writeAndFlush(any())).thenReturn(future);
        int chunks = 1_000;

        writer(ctx).writeResponse(request("/chunked").withKeepAlive(true), chunked("x".repeat(chunks), 1, 100), false);
        verify(ctx).writeAndFlush(any());
        listeners.getValue().operationComplete(future);

        for (int chunk = 0; chunk < chunks; chunk++) {
            assertThat("tasks scheduled before chunk " + chunk + " is written", tasks.size(), is(chunk + 1));
            // chunk 10 is written 30ms late, so chunk 11 waits 70ms: each is due a delay after the one before was due
            assertThat("wait before chunk " + chunk, waitNanos.get(chunk), is(MILLISECONDS.toNanos(chunk == 11 ? 70 : 100)));
            ticker.advance(chunk == 10 ? 130 : chunk == 11 ? 70 : 100, MILLISECONDS);
            tasks.get(chunk).run();
        }
        assertThat(tasks.size(), is(chunks));
        verify(ctx, times(chunks + 1)).writeAndFlush(any());
    }

    @Test
    public void shouldReleaseEveryUnwrittenChunkAndCompleteOnceWhenTheClientDisconnects() {
        List<ByteBuf> writtenChunks = new ArrayList<>();
        ChannelOutboundHandlerAdapter chunkCapture = new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                if (msg instanceof HttpContent) {
                    writtenChunks.add(((HttpContent) msg).content().retain());
                }
                super.write(ctx, msg, promise);
            }
        };
        DisconnectableChannel channel = new DisconnectableChannel(new HttpServerCodec(), chunkCapture, new ChannelOutboundHandlerAdapter());
        channel.freezeTime();
        LifeCycle server = mock(LifeCycle.class);
        try {
            new NettyResponseWriter(configuration(), new MockServerLogger(), channel.pipeline().lastContext(), mock(Scheduler.class), InFlightRequest.started(server))
                .writeResponse(request("/chunked").withKeepAlive(true), response().withBody(new BinaryBody(new byte[50]))
                    .withConnectionOptions(connectionOptions().withChunkSize(5).withChunkDelay(new Delay(MILLISECONDS, 100))), false);
            channel.runPendingTasks();
            written(channel);
            writtenAfter(channel, 200);
            assertThat(writtenChunks.size(), is(2));
            ByteBuf body = writtenChunks.get(0);
            // every chunk is a slice sharing the body's count: two held here and eight not yet written
            assertThat(body.refCnt(), is(10));
            verify(server, never()).requestProcessingComplete();

            channel.active = false;
            assertThat(writtenAfter(channel, 100), is(""));

            assertThat(writtenChunks.size(), is(2));
            assertThat(body.refCnt(), is(2));
            verify(server, times(1)).requestProcessingComplete();
            channel.advanceTimeBy(10_000, MILLISECONDS);
            assertThat("a chunk task is still scheduled", channel.runScheduledPendingTasks(), is(-1L));
            writtenChunks.forEach(ByteBuf::release);
            assertThat(body.refCnt(), is(0));
            verify(server, times(1)).requestProcessingComplete();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    /**
     * An embedded channel that can look disconnected while it stays registered, as a socket does between the peer
     * going away and Netty closing it.
     */
    private static class DisconnectableChannel extends EmbeddedChannel {
        private boolean active = true;

        DisconnectableChannel(ChannelHandler... handlers) {
            super(handlers);
        }

        @Override
        public boolean isActive() {
            return active && super.isActive();
        }
    }

    private static NettyResponseWriter writer(ChannelHandlerContext ctx) {
        return new NettyResponseWriter(configuration(), new MockServerLogger(), ctx, mock(Scheduler.class));
    }

    private static HttpResponse chunked(String body, int chunkSize, long chunkDelayMillis) {
        return response(body).withConnectionOptions(connectionOptions().withChunkSize(chunkSize).withChunkDelay(new Delay(MILLISECONDS, chunkDelayMillis)));
    }

    private static String writtenAfter(EmbeddedChannel channel, long millis) {
        channel.advanceTimeBy(millis, MILLISECONDS);
        channel.runScheduledPendingTasks();
        return written(channel);
    }

    private static String written(EmbeddedChannel channel) {
        StringBuilder written = new StringBuilder();
        for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
            ByteBuf buffer = (ByteBuf) out;
            written.append(buffer.toString(StandardCharsets.ISO_8859_1));
            buffer.release();
        }
        return written.toString();
    }
}
