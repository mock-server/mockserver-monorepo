package org.mockserver.netty.grpc;

import com.google.protobuf.Descriptors;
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
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcJsonMessageConverter;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcServerReflectionHandler;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.grpc.IncrementalGrpcFrameDecoder;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.slf4j.event.Level;

import java.io.ByteArrayOutputStream;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.model.HttpRequest.request;

/**
 * The decompressed messages held together are bounded on every HTTP/2 path: a whole body for unary,
 * client-streaming and gRPC-Web binary and text, and one received chunk for bidi and server
 * reflection. Each message here is under {@code maxGrpcMessageSize}; three of them together pass
 * {@code maxRequestBodySize}. The limits are a few KB and set on a {@link Configuration} instance.
 */
public class GrpcDecompressionTotalLimitHandlerTest {

    private static final String DESCRIPTOR = "../mockserver-core/src/test/resources/grpc/greeting.dsc";
    private static final String SERVICE = "com.example.grpc.GreetingService";
    private static final String RESOURCE_EXHAUSTED = String.valueOf(GrpcStatusMapper.GrpcStatusCode.RESOURCE_EXHAUSTED.getCode());

    private final Configuration configuration = Configuration.configuration()
        .maxGrpcMessageSize(1000)
        .maxRequestBodySize(2000);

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

    private byte[] helloRequest(int index) {
        // about 900 bytes once encoded: under the 1000-byte message limit
        return converter.toProtobuf("{\"name\":\"" + String.valueOf((char) ('a' + index)).repeat(900) + "\"}",
            chatMethod.getInputType());
    }

    private byte[] frames(int count, boolean compress) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            body.writeBytes(GrpcFrameCodec.encode(helloRequest(i), compress));
        }
        return body.toByteArray();
    }

    // ---- unary, client-streaming and gRPC-Web (re-aggregated) ----

    private EmbeddedChannel requestHandlerChannel() {
        return new EmbeddedChannel(new GrpcToHttpRequestHandler(configuration, new MockServerLogger(), store));
    }

    private static HttpRequest grpcRequest(String method, String contentType, byte[] body, boolean gzip) {
        HttpRequest request = request().withMethod("POST").withPath("/" + SERVICE + "/" + method)
            .withHeader("content-type", contentType)
            .withBody(body);
        return gzip ? request.withHeader(GrpcStatusMapper.GRPC_ENCODING_HEADER, "gzip") : request;
    }

    private static void assertRefused(EmbeddedChannel channel) {
        HttpResponse response = channel.readOutbound();
        assertThat("an over-limit request must be answered, not passed on", response, is(notNullValue()));
        assertThat(GrpcToHttpResponseHandler.firstTrailer(response, GrpcStatusMapper.GRPC_STATUS_HEADER), is(RESOURCE_EXHAUSTED));
        assertThat(GrpcToHttpResponseHandler.firstTrailer(response, GrpcStatusMapper.GRPC_MESSAGE_HEADER), containsString("maxRequestBodySize"));
    }

    @Test
    public void shouldRefuseAClientStreamingBodyWhoseCompressedMessagesTogetherPassTheLimit() {
        EmbeddedChannel channel = requestHandlerChannel();

        channel.writeInbound(grpcRequest("CollectGreetings", GrpcStatusMapper.GRPC_CONTENT_TYPE, frames(3, true), true));

        assertRefused(channel);
    }

    @Test
    public void shouldConvertCompressedMessagesWithinTheLimitExactlyAsUncompressedOnes() {
        EmbeddedChannel compressed = requestHandlerChannel();
        compressed.writeInbound(grpcRequest("CollectGreetings", GrpcStatusMapper.GRPC_CONTENT_TYPE, frames(2, true), true));
        EmbeddedChannel uncompressed = requestHandlerChannel();
        uncompressed.writeInbound(grpcRequest("CollectGreetings", GrpcStatusMapper.GRPC_CONTENT_TYPE, frames(2, false), false));

        HttpRequest fromCompressed = compressed.readInbound();
        HttpRequest fromUncompressed = uncompressed.readInbound();
        assertThat(fromCompressed, is(notNullValue()));
        assertThat(fromCompressed.getBodyAsString(), is(fromUncompressed.getBodyAsString()));
        assertThat(fromCompressed.getBodyAsString(), containsString("aaaa"));
        assertThat(fromCompressed.getBodyAsString(), containsString("bbbb"));
    }

    @Test
    public void shouldRefuseAGrpcWebBinaryBodyWhoseCompressedMessagesTogetherPassTheLimit() {
        EmbeddedChannel channel = requestHandlerChannel();

        channel.writeInbound(grpcRequest("CollectGreetings", "application/grpc-web", frames(3, true), true));

        assertRefused(channel);
    }

    @Test
    public void shouldRefuseAGrpcWebTextBodyWhoseCompressedMessagesTogetherPassTheLimit() {
        EmbeddedChannel channel = requestHandlerChannel();

        channel.writeInbound(grpcRequest("CollectGreetings", "application/grpc-web-text",
            Base64.getEncoder().encode(frames(3, true)), true));

        assertRefused(channel);
    }

    // ---- bidi and reflection (incremental) ----

    private static DefaultHttp2HeadersFrame requestHeaders(String method) {
        DefaultHttp2Headers headers = new DefaultHttp2Headers();
        headers.method("POST");
        headers.path("/" + SERVICE + "/" + method);
        headers.set("content-type", GrpcStatusMapper.GRPC_CONTENT_TYPE);
        headers.set(GrpcStatusMapper.GRPC_ENCODING_HEADER, "gzip");
        return new DefaultHttp2HeadersFrame(headers, false);
    }

    private static DefaultHttp2DataFrame data(byte[] bytes, boolean endStream) {
        return new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(bytes), endStream);
    }

    private static String terminalGrpcStatus(List<Object> outbound) {
        Object last = outbound.get(outbound.size() - 1);
        assertThat(last instanceof Http2HeadersFrame && ((Http2HeadersFrame) last).isEndStream(), is(true));
        return ((Http2HeadersFrame) last).headers().get(GrpcStatusMapper.GRPC_STATUS_HEADER).toString();
    }

    private EmbeddedChannel bidiChannel(List<Object> outbound) {
        return new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiStreamHandler(chatMethod, converter, GrpcBidiResponse.grpcBidiResponse().withStatusName("OK"),
                null, configuration, null));
    }

    @Test
    public void shouldFinishABidiStreamWhoseCompressedMessagesPassTheLimitOnlyAcrossManyChunks() {
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = bidiChannel(outbound);

        channel.writeInbound(requestHeaders("Chat"));
        for (int i = 0; i < 9; i++) {
            channel.writeInbound(data(frames(1, true), false));
        }
        channel.writeInbound(data(frames(1, true), true));

        assertThat(terminalGrpcStatus(outbound), is("0"));
    }

    @Test
    public void shouldEndABidiStreamWhenOneChunksCompressedMessagesTogetherPassTheLimit() {
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = bidiChannel(outbound);

        channel.writeInbound(requestHeaders("Chat"));
        channel.writeInbound(data(frames(3, true), false));

        assertThat(terminalGrpcStatus(outbound), is(RESOURCE_EXHAUSTED));
    }

    @Test
    public void shouldEndAReflectionStreamWhoseCompressedMessagesTogetherPassTheLimit() {
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiReflectionHandler(new GrpcServerReflectionHandler(store), new IncrementalGrpcFrameDecoder(configuration)));

        channel.writeInbound(requestHeaders("ServerReflectionInfo"));
        channel.writeInbound(data(frames(3, true), false));

        assertThat(terminalGrpcStatus(outbound), is(RESOURCE_EXHAUSTED));
    }

    @Test
    public void shouldLogTheBidiRefusalAtWarnThroughTheGivenMockServerLogger() {
        CapturingLogger logger = new CapturingLogger();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiStreamHandler(chatMethod, converter, GrpcBidiResponse.grpcBidiResponse().withStatusName("OK"),
                null, configuration, null).withMockServerLogger(logger));

        channel.writeInbound(requestHeaders("Chat"));
        channel.writeInbound(data(frames(3, true), false));

        assertThat(terminalGrpcStatus(outbound), is(RESOURCE_EXHAUSTED));
        assertWarnNamingTheProperty(logger);
    }

    @Test
    public void shouldLogTheReflectionRefusalAtWarnThroughTheGivenMockServerLogger() {
        CapturingLogger logger = new CapturingLogger();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new FrameCapture(outbound),
            new GrpcBidiReflectionHandler(new GrpcServerReflectionHandler(store), new IncrementalGrpcFrameDecoder(configuration))
                .withMockServerLogger(logger));

        channel.writeInbound(requestHeaders("ServerReflectionInfo"));
        channel.writeInbound(data(frames(3, true), false));

        assertThat(terminalGrpcStatus(outbound), is(RESOURCE_EXHAUSTED));
        assertWarnNamingTheProperty(logger);
    }

    private static void assertWarnNamingTheProperty(CapturingLogger logger) {
        boolean found = false;
        for (LogEntry entry : logger.logged) {
            if (entry.getLogLevel() == Level.WARN && entry.getMessage().contains("maxRequestBodySize")) {
                found = true;
            }
        }
        assertThat("a WARN naming maxRequestBodySize must be logged, got " + logger.logged.size() + " entries", found, is(true));
    }

    private static final class CapturingLogger extends MockServerLogger {
        private final List<LogEntry> logged = new CopyOnWriteArrayList<>();

        @Override
        public boolean isEnabledForInstance(Level level) {
            return true;
        }

        @Override
        public void logEvent(LogEntry logEntry) {
            logged.add(logEntry);
        }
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
