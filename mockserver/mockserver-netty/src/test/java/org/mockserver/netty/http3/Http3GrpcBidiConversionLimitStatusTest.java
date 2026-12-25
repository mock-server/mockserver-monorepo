package org.mockserver.netty.http3;

import com.google.protobuf.Descriptors;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.Delay;
import org.mockserver.model.GrpcBidiRule;
import org.mockserver.model.HttpRequest;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.netty.grpc.GrpcBidiConversionLimitStatusTest.manyItems;
import static org.mockserver.netty.grpc.GrpcBidiConversionLimitStatusTest.manyItemsJson;
import static org.mockserver.netty.grpc.GrpcBidiConversionLimitStatusTest.method;
import static org.mockserver.netty.grpc.GrpcBidiConversionLimitStatusTest.strictStore;

/**
 * The HTTP/3 sibling of {@link org.mockserver.netty.grpc.GrpcBidiConversionLimitStatusTest}: a message over
 * its conversion limit is {@code RESOURCE_EXHAUSTED} when the client sent it and {@code INTERNAL} when the
 * server was to send it.
 */
public class Http3GrpcBidiConversionLimitStatusTest {

    private EmbeddedChannel streamChannel;
    private final List<Http3GrpcBidiStreamHandler> handlers = new ArrayList<>();

    @After
    public void tearDown() {
        // what a stream holds is given back when it ends, as it is for all streams together
        handlers.forEach(Http3GrpcBidiStreamHandler::onChannelInactive);
        if (streamChannel != null) {
            streamChannel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldReportAnInboundMessageOverItsLimitAsResourceExhausted() {
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        List<Object> outbound = new ArrayList<>();
        Http3GrpcBidiStreamHandler handler = handler(mockStreamCtx(outbound), method, store, GrpcBidiResponse.grpcBidiResponse().withStatusName("OK"), null);

        handler.start(HttpRequest.request());
        handler.onData(GrpcFrameCodec.encode(manyItems(method.getInputType(), 500)));

        assertThat(grpcStatus(outbound), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED.getCode())));
    }

    @Test
    public void shouldReportAResponseMessageOverItsLimitAsInternal() {
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        List<Object> outbound = new ArrayList<>();
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse()
            .withRule(GrpcBidiRule.grpcBidiRule(".*").withResponse(manyItemsJson(500)))
            .withStatusName("OK");
        Http3GrpcBidiStreamHandler handler = handler(mockStreamCtx(outbound), method, store, config, null);

        handler.start(HttpRequest.request());
        handler.onData(GrpcFrameCodec.encode(manyItems(method.getInputType(), 1)));

        assertThat(grpcStatus(outbound), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.INTERNAL.getCode())));
    }

    @Test
    public void shouldLimitTheJsonHeldByInboundMessagesAwaitingDelayedResponses() {
        // a message of at most 1 KiB may print as 32 KiB of JSON, so that is what pending responses may hold
        Configuration configuration = new Configuration().maxGrpcMessageSize(1024).maxGrpcConversionJsonFactor(32L);
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse()
            .withRule(GrpcBidiRule.grpcBidiRule(".*").withResponse("{}", Delay.delay(TimeUnit.HOURS, 1)))
            .withStatusName("OK");

        List<Object> fewOutbound = new ArrayList<>();
        Http3GrpcBidiStreamHandler few = handler(delayingStreamCtx(fewOutbound), method, store, config, configuration);
        few.start(HttpRequest.request());
        few.onData(emptyMessages(method, 100));
        assertThat(grpcStatus(fewOutbound), is(nullValue()));
        few.onChannelInactive();
        streamChannel.finishAndReleaseAll();

        List<Object> manyOutbound = new ArrayList<>();
        Http3GrpcBidiStreamHandler many = handler(delayingStreamCtx(manyOutbound), method, store, config, configuration);
        many.start(HttpRequest.request());
        many.onData(emptyMessages(method, 400));
        assertThat(grpcStatus(manyOutbound), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED.getCode())));
    }

    @Test
    public void shouldGiveBackTheJsonHeldOnceItsDelayedResponsesAreSent() {
        // each batch holds over half of the 32 KiB of JSON a message of at most 1 KiB may print as
        Configuration configuration = new Configuration().maxGrpcMessageSize(1024).maxGrpcConversionJsonFactor(32L);
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse()
            .withRule(GrpcBidiRule.grpcBidiRule(".*").withResponse("{}", Delay.delay(TimeUnit.SECONDS, 1)))
            .withStatusName("OK");
        List<Object> outbound = new ArrayList<>();
        Http3GrpcBidiStreamHandler handler = handler(delayingStreamCtx(outbound), method, store, config, configuration);
        handler.start(HttpRequest.request());

        handler.onData(emptyMessages(method, 150));
        streamChannel.advanceTimeBy(2, TimeUnit.SECONDS);
        streamChannel.runScheduledPendingTasks();
        handler.onData(emptyMessages(method, 150));

        assertThat(grpcStatus(outbound), is(nullValue()));
        assertThat(responseMessages(outbound), is(150));
    }

    @Test
    public void shouldStopTheDelayedResponsesOfAStreamThatHasEnded() {
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse()
            .withRule(GrpcBidiRule.grpcBidiRule(".*").withResponse("{}", Delay.delay(TimeUnit.SECONDS, 1)))
            .withStatusName("OK");
        List<Object> outbound = new ArrayList<>();
        Http3GrpcBidiStreamHandler handler = handler(delayingStreamCtx(outbound), method, store, config, null);
        handler.start(HttpRequest.request());
        handler.onData(emptyMessages(method, 3));

        handler.onChannelInactive();
        streamChannel.advanceTimeBy(2, TimeUnit.SECONDS);
        streamChannel.runScheduledPendingTasks();

        assertThat(responseMessages(outbound), is(0));
    }

    private Http3GrpcBidiStreamHandler handler(ChannelHandlerContext ctx, Descriptors.MethodDescriptor method, GrpcProtoDescriptorStore store, GrpcBidiResponse config, Configuration configuration) {
        Http3GrpcBidiStreamHandler handler = new Http3GrpcBidiStreamHandler(ctx, method, store.getConverter(),
            config, () -> { }, new MockServerLogger(), configuration, null, null, null, null);
        handlers.add(handler);
        return handler;
    }

    private static int responseMessages(List<Object> outbound) {
        int count = 0;
        for (Object frame : outbound) {
            if (frame instanceof Http3DataFrame) {
                count++;
            }
        }
        return count;
    }

    private static byte[] emptyMessages(Descriptors.MethodDescriptor method, int count) {
        byte[] frame = GrpcFrameCodec.encode(manyItems(method.getInputType(), 0));
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            frames.writeBytes(frame);
        }
        return frames.toByteArray();
    }

    private static String grpcStatus(List<Object> outbound) {
        for (int i = outbound.size() - 1; i >= 0; i--) {
            Object frame = outbound.get(i);
            if (frame instanceof Http3HeadersFrame && ((Http3HeadersFrame) frame).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER) != null) {
                return ((Http3HeadersFrame) frame).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER).toString();
            }
        }
        return null;
    }

    /**
     * A context whose scheduled tasks wait on the channel's own event loop, which the test never runs.
     */
    private ChannelHandlerContext delayingStreamCtx(List<Object> outbound) {
        ChannelHandlerContext ctx = mockStreamCtx(outbound);
        when(ctx.executor()).thenReturn(streamChannel.eventLoop());
        return ctx;
    }

    private ChannelHandlerContext mockStreamCtx(List<Object> outbound) {
        streamChannel = new EmbeddedChannel();
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(streamChannel);
        when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
        ChannelFuture future = mock(ChannelFuture.class);
        when(future.addListener(any())).thenReturn(future);
        doAnswer(invocation -> {
            capture(outbound, invocation.getArgument(0));
            return future;
        }).when(ctx).write(any());
        doAnswer(invocation -> {
            capture(outbound, invocation.getArgument(0));
            return future;
        }).when(ctx).writeAndFlush(any());
        return ctx;
    }

    private static void capture(List<Object> outbound, Object written) {
        if (written instanceof Http3DataFrame) {
            ((Http3DataFrame) written).retain();
        }
        outbound.add(written);
    }
}
