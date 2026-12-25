package org.mockserver.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;

/**
 * Joins a fragmented WebSocket message; one larger than the limit closes the WebSocket with 1009, as a single frame
 * over the limit does, where Netty's aggregator would only raise an exception no handler after it takes.
 * <p>
 * Each run of {@link #MERGE_RUN} fragments that together hold under {@link #MERGE_RUN_BYTES} is merged into one
 * component, so each byte of small fragments is copied once and no merge copies more than that; Netty's own
 * consolidation, which copies the whole message each time the component limit is reached, never runs.
 */
public class MessageTooBigClosingAggregator extends WebSocketFrameAggregator {

    static final int MERGE_RUN = 1024;
    static final int MERGE_RUN_BYTES = MERGE_RUN * HttpObjectAggregators.AVERAGE_CHUNK_BYTES;

    private int settledComponents;
    private long runBytes;

    public MessageTooBigClosingAggregator(int maxContentLength) {
        super(maxContentLength);
        // a merged run holds at least MERGE_RUN bytes and a settled run averages at least AVERAGE_CHUNK_BYTES per
        // component, so a message never has more components than this
        setMaxCumulationBufferComponents(HttpObjectAggregators.componentLimit(maxContentLength) + 2 * MERGE_RUN);
    }

    @Override
    protected WebSocketFrame beginAggregation(WebSocketFrame start, ByteBuf content) throws Exception {
        settledComponents = 0;
        runBytes = content.readableBytes();
        return super.beginAggregation(start, content);
    }

    @Override
    protected void aggregate(WebSocketFrame aggregated, ContinuationWebSocketFrame content) {
        runBytes += content.content().readableBytes();
        CompositeByteBuf composite = (CompositeByteBuf) aggregated.content();
        int run = composite.numComponents() - settledComponents;
        if (run >= MERGE_RUN) {
            if (runBytes < MERGE_RUN_BYTES) {
                composite.consolidate(settledComponents, run);
                settledComponents++;
            } else {
                settledComponents = composite.numComponents();
            }
            runBytes = 0;
        }
    }

    @Override
    protected final void handleOversizedMessage(ChannelHandlerContext ctx, WebSocketFrame oversized) {
        String reason = "Max message length of " + maxContentLength() + " has been exceeded.";
        ctx.writeAndFlush(new CloseWebSocketFrame(WebSocketCloseStatus.MESSAGE_TOO_BIG.code(), reason)).addListener(ChannelFutureListener.CLOSE);
        messageTooBig(ctx, new CorruptedWebSocketFrameException(WebSocketCloseStatus.MESSAGE_TOO_BIG, reason));
    }

    /**
     * Called once the 1009 close is being written; the oversized message is released after it returns.
     */
    protected void messageTooBig(ChannelHandlerContext ctx, CorruptedWebSocketFrameException cause) {
    }
}
