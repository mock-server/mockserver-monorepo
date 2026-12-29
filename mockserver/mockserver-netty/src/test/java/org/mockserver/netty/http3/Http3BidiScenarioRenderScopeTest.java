package org.mockserver.netty.http3;

import com.google.protobuf.Descriptors;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.mockserver.configuration.Configuration;
import org.junit.Test;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcJsonMessageConverter;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.metrics.Metrics;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.action.http.HttpActionHandler;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.GrpcBidiRule;
import org.mockserver.model.GrpcStreamMessage;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpTemplate;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * While {@code controlPlaneNamespaceMapping} is set, an HTTP/3 bidi stream that {@code Http3MockServerHandler} routes
 * renders its templated replies with the {@code scenario} helper only for an expectation with no namespace. An unset
 * scenario reads as {@code Started}, so a reply that holds {@code Started} has reached the helper.
 */
public class Http3BidiScenarioRenderScopeTest {

    private static final String SERVICE = "com.example.grpc.GreetingService";
    private static final String CHAT_PATH = "/" + SERVICE + "/Chat";
    private static final MockServerLogger LOGGER = new MockServerLogger(Http3BidiScenarioRenderScopeTest.class);

    private List<String> repliesRoutedFor(Expectation expectation) throws Exception {
        Configuration configuration = configuration()
            .grpcBidiStreamingEnabled(true)
            .controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        GrpcProtoDescriptorStore store = new GrpcProtoDescriptorStore(LOGGER);
        store.loadDescriptorSetFromPath(Paths.get("../mockserver-core/src/test/resources/grpc/greeting.dsc"));
        HttpState httpState = mock(HttpState.class);
        when(httpState.getGrpcDescriptorStore()).thenReturn(store);
        when(httpState.peekFirstMatchingExpectation(any(HttpRequest.class))).thenReturn(expectation);
        when(httpState.firstMatchingExpectation(any(HttpRequest.class))).thenReturn(expectation);
        Http3MockServerHandler handler = new Http3MockServerHandler(configuration, LOGGER, httpState, mock(HttpActionHandler.class), new Metrics(configuration));
        List<Http3DataFrame> written = new ArrayList<>();
        ChannelHandlerContext ctx = streamContext(written);

        DefaultHttp3HeadersFrame headers = new DefaultHttp3HeadersFrame();
        headers.headers().method("POST");
        headers.headers().path(CHAT_PATH);
        headers.headers().scheme("https");
        headers.headers().add("content-type", GrpcStatusMapper.GRPC_CONTENT_TYPE);
        handler.channelRead(ctx, headers);

        GrpcJsonMessageConverter converter = store.getConverter();
        Descriptors.MethodDescriptor chat = store.getMethod(SERVICE, "Chat");
        byte[] proto = converter.toProtobuf("{\"name\":\"Alice\"}", chat.getInputType());
        handler.channelRead(ctx, new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(GrpcFrameCodec.encode(proto))));
        handler.channelInputClosed(ctx);

        List<String> replies = new ArrayList<>();
        for (Http3DataFrame frame : written) {
            ByteBuf content = frame.content();
            byte[] bytes = new byte[content.readableBytes()];
            content.getBytes(content.readerIndex(), bytes);
            replies.add(converter.toJson(GrpcFrameCodec.decode(bytes).get(0), chat.getOutputType()));
            ReferenceCountUtil.release(frame);
        }
        handler.handlerRemoved(ctx);
        return replies;
    }

    private static ChannelHandlerContext streamContext(List<Http3DataFrame> written) {
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        Channel channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
        when(ctx.alloc()).thenReturn(ByteBufAllocator.DEFAULT);
        ChannelFuture future = mock(ChannelFuture.class);
        when(future.addListener(any())).thenReturn(future);
        when(ctx.write(any())).thenReturn(future);
        doAnswer(invocation -> {
            Object message = invocation.getArgument(0);
            if (message instanceof Http3DataFrame frame) {
                written.add(frame);
            } else {
                ReferenceCountUtil.release(message);
            }
            return future;
        }).when(ctx).writeAndFlush(any());
        return ctx;
    }

    private static Expectation bidiExpectation(String namespace) {
        return new Expectation(org.mockserver.model.HttpRequest.request().withPath(CHAT_PATH))
            .withNamespace(namespace)
            .thenRespondWithGrpcBidi(GrpcBidiResponse.grpcBidiResponse()
                .withRule(GrpcBidiRule.grpcBidiRule(".*")
                    .withResponse(GrpcStreamMessage
                        .grpcStreamMessage("{\"greeting\": \"state-$scenario.get('h3-bidi-flow')\"}")
                        .withTemplateType(HttpTemplate.TemplateType.VELOCITY)))
                .withStatusName("OK"));
    }

    @Test
    public void aRoutedHttp3BidiReplyHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() throws Exception {
        List<String> administrators = repliesRoutedFor(bidiExpectation(null));
        List<String> namespaced = repliesRoutedFor(bidiExpectation("payments"));

        assertThat(administrators, hasSize(1));
        assertThat(administrators.get(0), containsString("state-Started"));
        assertThat(namespaced, hasSize(1));
        assertThat(namespaced.get(0), containsString("state-"));
        assertThat(namespaced.get(0), not(containsString("Started")));
    }
}
