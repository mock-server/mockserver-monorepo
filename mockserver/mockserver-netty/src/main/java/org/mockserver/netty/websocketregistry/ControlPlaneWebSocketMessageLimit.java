package org.mockserver.netty.websocketregistry;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.PrematureChannelClosureException;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CorruptedWebSocketFrameException;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.util.AttributeKey;
import org.mockserver.codec.MessageTooBigClosingAggregator;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.netty.connection.ServerClosedChannels;
import org.slf4j.event.Level;

/**
 * The limit on what a client sends to the callback and dashboard WebSockets: a frame, and a message sent in
 * fragments, may be at most the socket's limit. Over it the WebSocket is closed with 1009, by Netty's frame decoder
 * for a frame and by {@link #joinFragments} for a message, and either raises a
 * {@link CorruptedWebSocketFrameException} that {@link #isMessageTooBig} recognises so the handler can log it.
 */
public final class ControlPlaneWebSocketMessageLimit {

    /**
     * The control-plane WebSocket a channel was upgraded to.
     */
    public enum Socket {
        CALLBACK,
        DASHBOARD
    }

    private static final AttributeKey<Socket> SOCKET = AttributeKey.valueOf("CONTROL_PLANE_WEB_SOCKET");
    private static final String AGGREGATOR_NAME = "controlPlaneWebSocketFrameAggregator";

    private ControlPlaneWebSocketMessageLimit() {
    }

    /**
     * Joins the fragments of each message before they reach the handler at {@code ctx}. Call it straight after the
     * handshake, which has then put the frame decoder in place, so no fragment can arrive before it.
     *
     * @param socket marks the channel as that control-plane WebSocket, which {@link #isControlPlaneWebSocket} reads
     */
    public static void joinFragments(ChannelHandlerContext ctx, int limit, Socket socket) {
        ctx.channel().attr(SOCKET).set(socket);
        if (ctx.pipeline().get(AGGREGATOR_NAME) == null) {
            ctx.pipeline().addBefore(ctx.name(), AGGREGATOR_NAME, new MessageTooBigClosingAggregator(limit) {
                @Override
                protected void messageTooBig(ChannelHandlerContext aggregatorContext, CorruptedWebSocketFrameException cause) {
                    aggregatorContext.fireExceptionCaught(cause);
                }
            });
        }
    }

    /**
     * Logs {@code cause} when the channel is a callback or dashboard WebSocket and it reports a frame or message over
     * the limit (its WebSocket is already closing with 1009) or a client gone part way through a message.
     *
     * @return true when {@code cause} was handled; false for any other channel or cause
     */
    public static boolean handledOnControlPlaneWebSocket(MockServerLogger mockServerLogger, Channel channel, Throwable cause) {
        if (!isControlPlaneWebSocket(channel)) {
            return false;
        }
        if (isMessageTooBig(cause)) {
            logMessageTooBig(mockServerLogger, channel, cause);
            ServerClosedChannels.markClosed(channel);
            return true;
        }
        if (isClosedMidMessage(cause)) {
            logClosedMidMessage(mockServerLogger, channel);
            return true;
        }
        return false;
    }

    /**
     * @return true once {@link #joinFragments} has run on {@code channel}, which it does as the channel's upgrade to
     * the callback or dashboard WebSocket begins
     */
    public static boolean isControlPlaneWebSocket(Channel channel) {
        return channel.attr(SOCKET).get() != null;
    }

    /**
     * @return true when {@code cause} reports a frame or message over the limit; its WebSocket is already closing
     */
    public static boolean isMessageTooBig(Throwable cause) {
        return cause instanceof CorruptedWebSocketFrameException
            && ((CorruptedWebSocketFrameException) cause).closeStatus() != null
            && ((CorruptedWebSocketFrameException) cause).closeStatus().code() == WebSocketCloseStatus.MESSAGE_TOO_BIG.code();
    }

    /**
     * @return true when the connection ended while a message was being joined: the client has gone, and the
     * fragments joined so far are released by the aggregator
     */
    public static boolean isClosedMidMessage(Throwable cause) {
        return cause instanceof PrematureChannelClosureException;
    }

    public static void logMessageTooBig(MockServerLogger mockServerLogger, Channel channel, Throwable cause) {
        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.WARN)
                    .setMessageFormat(isDashboard(channel)
                        ? "dashboard web socket closed with 1009 because a message it was sent is larger than the smaller of 1 MiB and maxControlPlaneWebSocketMessageSize{}"
                        : "callback web socket closed with 1009 because a message it was sent is larger than maxControlPlaneWebSocketMessageSize{}")
                    .setArguments(cause.getMessage())
            );
        }
    }

    public static void logClosedMidMessage(MockServerLogger mockServerLogger, Channel channel) {
        if (mockServerLogger.isEnabledForInstance(Level.DEBUG)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.DEBUG)
                    .setMessageFormat(isDashboard(channel)
                        ? "dashboard web socket client closed its connection part way through sending a message"
                        : "callback web socket client closed its connection part way through sending a message")
            );
        }
    }

    /**
     * Closes the WebSocket with 1003, for a frame type the socket does not read.
     */
    public static void closeUnsupportedFrame(MockServerLogger mockServerLogger, ChannelHandlerContext ctx, WebSocketFrame frame) {
        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.WARN)
                    .setMessageFormat(isDashboard(ctx.channel())
                        ? "dashboard web socket closed with 1003 because it was sent a frame it does not read{}"
                        : "callback web socket closed with 1003 because it was sent a frame it does not read{}")
                    .setArguments(frame.getClass().getSimpleName())
            );
        }
        ctx.writeAndFlush(new CloseWebSocketFrame(WebSocketCloseStatus.INVALID_MESSAGE_TYPE)).addListener(ChannelFutureListener.CLOSE);
    }

    private static boolean isDashboard(Channel channel) {
        return channel.attr(SOCKET).get() == Socket.DASHBOARD;
    }
}
