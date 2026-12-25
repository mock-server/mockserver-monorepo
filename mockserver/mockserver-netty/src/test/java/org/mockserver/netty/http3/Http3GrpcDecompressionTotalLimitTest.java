package org.mockserver.netty.http3;

import com.google.protobuf.Descriptors;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.grpc.GrpcException;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcJsonMessageConverter;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.HttpRequest;

import java.io.ByteArrayOutputStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.model.HttpRequest.request;

/**
 * Over HTTP/3 the decompressed messages of a whole request body are bounded together, and those of
 * a whole bidi stream, matching the stream's existing lifetime cap on wire bytes.
 */
public class Http3GrpcDecompressionTotalLimitTest {

    private static final String DESCRIPTOR = "../mockserver-core/src/test/resources/grpc/greeting.dsc";
    private static final String SERVICE = "com.example.grpc.GreetingService";

    private GrpcProtoDescriptorStore store;
    private GrpcJsonMessageConverter converter;
    private Descriptors.MethodDescriptor chatMethod;

    @Before
    public void setUp() {
        store = new GrpcProtoDescriptorStore(new MockServerLogger());
        store.loadDescriptorSetFromPath(Paths.get(DESCRIPTOR));
        converter = store.getConverter();
        chatMethod = store.getMethod(SERVICE, "Chat");
    }

    private static byte[] repeat(byte[] frame, int count) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            body.writeBytes(frame);
        }
        return body.toByteArray();
    }

    /**
     * {@code GrpcHttp3Adapter} decodes with the static limits, so they are lowered for this test and
     * put back after it. Netty's unit tests run one class at a time, so no other test sees them.
     */
    @Test
    public void shouldRefuseAUnaryBodyWhoseCompressedMessagesTogetherPassTheLimit() {
        int originalMaxGrpcMessageSize = ConfigurationProperties.maxGrpcMessageSize();
        int originalMaxRequestBodySize = ConfigurationProperties.maxRequestBodySize();
        try {
            ConfigurationProperties.maxGrpcMessageSize(1000);
            ConfigurationProperties.maxRequestBodySize(2000);
            byte[] frame = GrpcFrameCodec.encode(converter.toProtobuf("{\"name\":\"" + "x".repeat(900) + "\"}", chatMethod.getInputType()), true);

            HttpRequest grpcRequest = request().withMethod("POST").withPath("/" + SERVICE + "/CollectGreetings")
                .withHeader("content-type", GrpcStatusMapper.GRPC_CONTENT_TYPE)
                .withHeader(GrpcStatusMapper.GRPC_ENCODING_HEADER, "gzip")
                .withBody(repeat(frame, 3));

            GrpcException exception = assertThrows(GrpcException.class,
                () -> GrpcHttp3Adapter.transformGrpcRequest(grpcRequest, store));
            assertThat(exception.getStatusCode(), is(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED));
            assertThat(exception.getMessage(), containsString("maxRequestBodySize"));

            HttpRequest withinLimit = grpcRequest.clone().withBody(repeat(frame, 2));
            assertThat(GrpcHttp3Adapter.transformGrpcRequest(withinLimit, store).getBodyAsString(), containsString("xxxx"));
        } finally {
            ConfigurationProperties.maxGrpcMessageSize(originalMaxGrpcMessageSize);
            ConfigurationProperties.maxRequestBodySize(originalMaxRequestBodySize);
        }
    }

    @Test
    public void shouldEndABidiStreamWhoseCompressedMessagesTogetherPassTheLimitOverItsLifetime() {
        Configuration configuration = Configuration.configuration().maxGrpcMessageSize(1000).maxRequestBodySize(2000);
        List<Object> written = new ArrayList<>();
        Http3GrpcBidiStreamHandler handler = new Http3GrpcBidiStreamHandler(
            mockStreamCtx(written), chatMethod, converter, GrpcBidiResponse.grpcBidiResponse().withStatusName("OK"),
            () -> { }, new MockServerLogger(), configuration, null, null, null, null);

        handler.start(request());
        byte[] frame = GrpcFrameCodec.encode(converter.toProtobuf("{\"name\":\"" + "x".repeat(900) + "\"}", chatMethod.getInputType()), true);
        handler.onData(frame);
        handler.onData(frame);
        assertThat("two messages are within the limit", grpcStatus(written), is((String) null));
        handler.onData(frame);

        assertThat(grpcStatus(written), is(String.valueOf(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED.getCode())));
        written.forEach(ReferenceCountUtil::release);
    }

    private static String grpcStatus(List<Object> written) {
        for (Object frame : written) {
            if (frame instanceof Http3HeadersFrame) {
                CharSequence status = ((Http3HeadersFrame) frame).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER);
                if (status != null) {
                    return status.toString();
                }
            }
        }
        return null;
    }

    private static ChannelHandlerContext mockStreamCtx(List<Object> written) {
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
        ChannelFuture future = mock(ChannelFuture.class);
        when(future.addListener(any())).thenReturn(future);
        when(ctx.write(any())).thenReturn(future);
        doAnswer(invocation -> {
            written.add(invocation.getArgument(0));
            return future;
        }).when(ctx).writeAndFlush(any());
        return ctx;
    }
}
