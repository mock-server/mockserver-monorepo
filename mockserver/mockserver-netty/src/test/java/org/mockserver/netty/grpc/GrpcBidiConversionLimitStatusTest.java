package org.mockserver.netty.grpc;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2StreamFrame;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.GrpcBidiRule;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

/**
 * A message over its conversion limit ends an HTTP/2 bidi stream with {@code RESOURCE_EXHAUSTED} when the
 * client sent it, and with {@code INTERNAL} when the server was to send it.
 */
public class GrpcBidiConversionLimitStatusTest {

    @Test
    public void shouldReportAnInboundMessageOverItsLimitAsResourceExhausted() {
        Descriptors.MethodDescriptor method = method(strictStore());
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse().withStatusName("OK");
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiStreamHandler(method, strictStore().getConverter(), config, (Runnable) null));

        channel.writeInbound(requestHeaders());
        channel.writeInbound(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(GrpcFrameCodec.encode(manyItems(method.getInputType(), 500))), false));

        assertThat(grpcStatus(outbound), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED.getCode())));
        channel.finishAndReleaseAll();
    }

    @Test
    public void shouldReportAResponseMessageOverItsLimitAsInternal() {
        GrpcProtoDescriptorStore store = strictStore();
        Descriptors.MethodDescriptor method = method(store);
        GrpcBidiResponse config = GrpcBidiResponse.grpcBidiResponse()
            .withRule(GrpcBidiRule.grpcBidiRule(".*").withResponse(manyItemsJson(500)))
            .withStatusName("OK");
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiStreamHandler(method, store.getConverter(), config, (Runnable) null));

        channel.writeInbound(requestHeaders());
        channel.writeInbound(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(GrpcFrameCodec.encode(manyItems(method.getInputType(), 1))), false));

        assertThat(grpcStatus(outbound), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.INTERNAL.getCode())));
        channel.finishAndReleaseAll();
    }

    /**
     * Limits that a message of a few items passes and one of hundreds of empty items does not.
     */
    public static GrpcProtoDescriptorStore strictStore() {
        Configuration configuration = new Configuration()
            .maxGrpcMessageSize(64 * 1024)
            .maxGrpcConversionMemoryFactor(8L)
            .maxGrpcConversionJsonFactor(32L);
        GrpcProtoDescriptorStore store = new GrpcProtoDescriptorStore(new MockServerLogger(), configuration);
        store.loadDescriptorSet(DescriptorProtos.FileDescriptorSet.newBuilder().addFile(file()).build().toByteArray());
        return store;
    }

    public static Descriptors.MethodDescriptor method(GrpcProtoDescriptorStore store) {
        Descriptors.MethodDescriptor method = store.getMethod("limits.LimitService", "Chat");
        assertThat(method, is(notNullValue()));
        return method;
    }

    static DescriptorProtos.FileDescriptorProto file() {
        return DescriptorProtos.FileDescriptorProto.newBuilder()
            .setName("limits.proto")
            .setPackage("limits")
            .setSyntax("proto3")
            .addMessageType(DescriptorProtos.DescriptorProto.newBuilder()
                .setName("Msg")
                .addField(DescriptorProtos.FieldDescriptorProto.newBuilder()
                    .setName("items").setNumber(1)
                    .setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE)
                    .setTypeName(".limits.Msg")
                    .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED)))
            .addService(DescriptorProtos.ServiceDescriptorProto.newBuilder()
                .setName("LimitService")
                .addMethod(DescriptorProtos.MethodDescriptorProto.newBuilder()
                    .setName("Chat")
                    .setInputType(".limits.Msg")
                    .setOutputType(".limits.Msg")
                    .setClientStreaming(true)
                    .setServerStreaming(true)))
            .build();
    }

    public static byte[] manyItems(Descriptors.Descriptor type, int count) {
        DynamicMessage.Builder message = DynamicMessage.newBuilder(type);
        for (int i = 0; i < count; i++) {
            message.addRepeatedField(type.findFieldByName("items"), DynamicMessage.getDefaultInstance(type));
        }
        return message.build().toByteArray();
    }

    public static String manyItemsJson(int count) {
        StringBuilder json = new StringBuilder("{\"items\":[");
        for (int i = 0; i < count; i++) {
            json.append(i == 0 ? "{}" : ",{}");
        }
        return json.append("]}").toString();
    }

    private static DefaultHttp2HeadersFrame requestHeaders() {
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.method("POST");
        headers.path("/limits.LimitService/Chat");
        headers.set("content-type", GrpcStatusMapper.GRPC_CONTENT_TYPE);
        return new DefaultHttp2HeadersFrame(headers, false);
    }

    private static String grpcStatus(List<Object> outbound) {
        for (int i = outbound.size() - 1; i >= 0; i--) {
            Object frame = outbound.get(i);
            if (frame instanceof Http2HeadersFrame && ((Http2HeadersFrame) frame).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER) != null) {
                return ((Http2HeadersFrame) frame).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER).toString();
            }
        }
        return null;
    }

    private static class FrameCapture extends ChannelOutboundHandlerAdapter {
        private final List<Object> captured;

        FrameCapture(List<Object> captured) {
            this.captured = captured;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof Http2StreamFrame) {
                captured.add(msg);
            }
            promise.setSuccess();
        }
    }
}
