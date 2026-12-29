package org.mockserver.netty.grpc;

import com.google.protobuf.Descriptors;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.dashboard.DashboardWebSocketHandler;
import org.mockserver.grpc.GrpcFrameCodec;
import org.mockserver.grpc.GrpcJsonMessageConverter;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcStatusMapper;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.Times;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.HttpState;
import org.mockserver.model.GrpcBidiResponse;
import org.mockserver.model.GrpcBidiRule;
import org.mockserver.model.GrpcStreamMessage;
import org.mockserver.model.HttpTemplate;
import org.mockserver.netty.HttpRequestHandler;
import org.mockserver.netty.unification.TraceContextHandler;
import org.mockserver.netty.websocketregistry.CallbackWebSocketServerHandler;
import org.mockserver.scheduler.Scheduler;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;

/**
 * While {@code controlPlaneNamespaceMapping} is set, an HTTP/2 bidi stream that {@code GrpcBidiRouterHandler} routes
 * renders its templated replies with the {@code scenario} helper only for an expectation with no namespace. An unset
 * scenario reads as {@code Started}, so a reply that holds {@code Started} has reached the helper.
 */
public class GrpcBidiRouterScenarioRenderScopeTest {

    private static final String CHAT_PATH = "/com.example.grpc.GreetingService/Chat";

    private final List<HttpState> httpStates = new ArrayList<>();

    @After
    public void stopHttpStates() {
        httpStates.forEach(HttpState::stop);
    }

    private List<String> repliesRoutedFor(Expectation expectation) {
        Configuration configuration = configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments")));
        GrpcProtoDescriptorStore store = new GrpcProtoDescriptorStore(new MockServerLogger());
        store.loadDescriptorSetFromPath(Paths.get("../mockserver-core/src/test/resources/grpc/greeting.dsc"));
        MockServerLogger logger = new MockServerLogger();
        HttpState httpState = new HttpState(configuration, logger, mock(Scheduler.class));
        httpStates.add(httpState);
        httpState.add(expectation);
        GrpcBidiRouterHandler router = new GrpcBidiRouterHandler(
            configuration, store, logger, false, null,
            new CallbackWebSocketServerHandler(httpState), new DashboardWebSocketHandler(httpState, false, false), null,
            new TraceContextHandler(configuration), null,
            new GrpcToHttpResponseHandler(logger, store),
            new GrpcToHttpRequestHandler(logger, store),
            new HttpRequestHandler(configuration, mock(org.mockserver.lifecycle.LifeCycle.class), httpState, mock(org.mockserver.mock.action.http.HttpActionHandler.class)),
            httpState
        );
        EmbeddedChannel channel = new EmbeddedChannel(router);
        try {
            DefaultHttp2Headers headers = new DefaultHttp2Headers();
            headers.method("POST");
            headers.path(CHAT_PATH);
            headers.set("content-type", GrpcStatusMapper.GRPC_CONTENT_TYPE);
            if (expectation.getNamespace() != null) {
                // a namespaced expectation matches only a request that names its namespace
                headers.set("x-mockserver-namespace", expectation.getNamespace());
            }
            channel.writeInbound(new DefaultHttp2HeadersFrame(headers, false));
            assertThat("the router installs the bidi handler", channel.pipeline().get(GrpcBidiStreamHandler.class) != null);

            GrpcJsonMessageConverter converter = store.getConverter();
            Descriptors.MethodDescriptor chat = store.getMethod("com.example.grpc.GreetingService", "Chat");
            byte[] proto = converter.toProtobuf("{\"name\":\"Alice\"}", chat.getInputType());
            channel.writeInbound(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(GrpcFrameCodec.encode(proto)), true));

            List<String> replies = new ArrayList<>();
            Object frame;
            while ((frame = channel.readOutbound()) != null) {
                if (frame instanceof Http2DataFrame data) {
                    byte[] bytes = new byte[data.content().readableBytes()];
                    data.content().getBytes(data.content().readerIndex(), bytes);
                    replies.add(converter.toJson(GrpcFrameCodec.decode(bytes).get(0), chat.getOutputType()));
                }
                ReferenceCountUtil.release(frame);
            }
            return replies;
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static Expectation bidiExpectation(String namespace) {
        return new Expectation(request().withPath(CHAT_PATH), Times.unlimited(), null, 0)
            .withNamespace(namespace)
            .thenRespondWithGrpcBidi(GrpcBidiResponse.grpcBidiResponse()
                .withRule(GrpcBidiRule.grpcBidiRule(".*")
                    .withResponse(GrpcStreamMessage
                        .grpcStreamMessage("{\"greeting\": \"state-$scenario.get('h2-bidi-flow')\"}")
                        .withTemplateType(HttpTemplate.TemplateType.VELOCITY)))
                .withStatusName("OK"));
    }

    @Test
    public void aRoutedBidiReplyHasTheScenarioHelperOnlyForAnExpectationWithNoNamespace() {
        List<String> administrators = repliesRoutedFor(bidiExpectation(null));
        List<String> namespaced = repliesRoutedFor(bidiExpectation("payments"));

        assertThat(administrators, hasSize(1));
        assertThat(administrators.get(0), containsString("state-Started"));
        assertThat(namespaced, hasSize(1));
        assertThat(namespaced.get(0), containsString("state-"));
        assertThat(namespaced.get(0), not(containsString("Started")));
    }
}
