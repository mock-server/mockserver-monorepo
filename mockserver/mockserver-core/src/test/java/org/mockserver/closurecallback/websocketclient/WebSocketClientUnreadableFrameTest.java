package org.mockserver.closurecallback.websocketclient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpMessage;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.WebSocketMessageSerializer;
import org.mockserver.serialization.model.WebSocketErrorDTO;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry.WEB_SOCKET_CORRELATION_ID_HEADER_NAME;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A callback request the client cannot read, such as one from a newer MockServer with a field this client does not
 * know, is answered at once with an error carrying its correlation id, so MockServer answers the waiting request
 * straight away instead of after its future times out, and the callback connection stays open.
 */
public class WebSocketClientUnreadableFrameTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();

    private final WebSocketMessageSerializer serializer = new WebSocketMessageSerializer(new MockServerLogger());
    private final BlockingQueue<String> replies = new LinkedBlockingQueue<>();
    private final CompletableFuture<Channel> connected = new CompletableFuture<>();
    private final AtomicInteger callbacksCalled = new AtomicInteger();
    private EventLoopGroup serverGroup;
    private Channel server;
    private WebSocketClient<?> client;

    @Before
    public void startServer() throws Exception {
        serverGroup = new NioEventLoopGroup(1);
        server = new ServerBootstrap()
            .group(serverGroup)
            .channel(NioServerSocketChannel.class)
            .childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(64 * 1024), new WebSocketServerProtocolHandler("/_mockserver_callback_websocket"));
                    ch.pipeline().addLast(new SimpleChannelInboundHandler<TextWebSocketFrame>() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                            if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                                connected.complete(ctx.channel());
                            }
                        }

                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame frame) {
                            replies.add(frame.text());
                        }
                    });
                }
            })
            .bind("127.0.0.1", 0)
            .sync()
            .channel();
    }

    @After
    public void stop() {
        if (client != null) {
            client.stopClient();
        }
        server.close().syncUninterruptibly();
        serverGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    @Test
    public void shouldAnswerAResponseCallbackRequestWithAnUnknownFieldWithAnErrorAtOnceAndStayConnected() throws Exception {
        Channel connection = connect(new WebSocketClient<>(new NioEventLoopGroup(1), "client-id", new MockServerLogger()), request -> {
            callbacksCalled.incrementAndGet();
            return response().withBody("answered");
        });

        connection.writeAndFlush(new TextWebSocketFrame(withUnknownField(request().withPath("/newer").withHeader(WEB_SOCKET_CORRELATION_ID_HEADER_NAME, "correlation-one"), false)));

        WebSocketErrorDTO error = errorReply();
        assertThat(error.getWebSocketCorrelationId(), is("correlation-one"));
        assertThat(error.getMessage(), containsString("newerServerField"));
        assertThat(callbacksCalled.get(), is(0));

        connection.writeAndFlush(new TextWebSocketFrame(serializer.serialize(request().withPath("/known").withHeader(WEB_SOCKET_CORRELATION_ID_HEADER_NAME, "correlation-two"))));
        String answer = replies.poll(10, TimeUnit.SECONDS);
        assertThat("the connection stays open for the next callback request", answer, notNullValue());
        assertThat(answer, containsString("answered"));
        assertThat(answer, containsString("correlation-two"));
    }

    @Test
    public void shouldAnswerAForwardCallbackRequestWithAnUnknownFieldWithAnErrorAtOnce() throws Exception {
        Channel connection = connect(new WebSocketClient<HttpRequest>(new NioEventLoopGroup(1), "client-id", new MockServerLogger()), request -> {
            callbacksCalled.incrementAndGet();
            return request;
        });

        connection.writeAndFlush(new TextWebSocketFrame(withUnknownField(request().withPath("/newer").withHeader(WEB_SOCKET_CORRELATION_ID_HEADER_NAME, "forward-correlation"), false)));

        WebSocketErrorDTO error = errorReply();
        assertThat(error.getWebSocketCorrelationId(), is("forward-correlation"));
        assertThat(error.getMessage(), containsString("newerServerField"));
        assertThat(callbacksCalled.get(), is(0));
    }

    @Test
    public void shouldAnswerAForwardedRequestAndResponseWithAnUnknownFieldWithAnErrorAtOnce() throws Exception {
        WebSocketClient<HttpRequest> forwardClient = new WebSocketClient<>(new NioEventLoopGroup(1), "client-id", new MockServerLogger());
        client = forwardClient;
        forwardClient.registerExpectationCallback(request -> request, (request, response) -> {
            callbacksCalled.incrementAndGet();
            return response;
        }, serverAddress(), "", false).get(10, TimeUnit.SECONDS);
        Channel connection = connected.get(10, TimeUnit.SECONDS);

        HttpRequestAndHttpResponse forwarded = new HttpRequestAndHttpResponse()
            .withHttpRequest(request().withPath("/newer").withHeader(WEB_SOCKET_CORRELATION_ID_HEADER_NAME, "override-correlation"))
            .withHttpResponse(response().withStatusCode(200));
        connection.writeAndFlush(new TextWebSocketFrame(withUnknownField(forwarded, true)));

        WebSocketErrorDTO error = errorReply();
        assertThat(error.getWebSocketCorrelationId(), is("override-correlation"));
        assertThat(error.getMessage(), containsString("newerServerField"));
        assertThat(callbacksCalled.get(), is(0));
    }

    @Test
    public void shouldNotAnswerAFrameWhoseCorrelationIdCannotBeRead() throws Exception {
        Channel connection = connect(new WebSocketClient<>(new NioEventLoopGroup(1), "client-id", new MockServerLogger()), request -> response());

        connection.writeAndFlush(new TextWebSocketFrame("{\"type\":\"org.mockserver.model.HttpRequest\",\"value\":\"not json\"}"));

        assertThat(connection.closeFuture().await(10, TimeUnit.SECONDS), is(true));
        assertThat(replies.isEmpty(), is(true));
    }

    @SuppressWarnings("unchecked")
    private <T extends HttpMessage> Channel connect(WebSocketClient<T> webSocketClient, org.mockserver.mock.action.ExpectationCallback<T> callback) throws Exception {
        client = webSocketClient;
        webSocketClient.registerExpectationCallback(callback, null, serverAddress(), "", false).get(10, TimeUnit.SECONDS);
        return connected.get(10, TimeUnit.SECONDS);
    }

    private InetSocketAddress serverAddress() {
        return new InetSocketAddress("127.0.0.1", ((InetSocketAddress) server.localAddress()).getPort());
    }

    private WebSocketErrorDTO errorReply() throws Exception {
        String reply = replies.poll(10, TimeUnit.SECONDS);
        assertThat("the client answers at once", reply, notNullValue());
        Object message = serializer.deserialize(reply);
        assertThat(message, instanceOf(WebSocketErrorDTO.class));
        return (WebSocketErrorDTO) message;
    }

    // the frame a newer MockServer sends: its request carries a field this client does not know
    private String withUnknownField(Object message, boolean inNestedRequest) throws Exception {
        ObjectNode envelope = (ObjectNode) OBJECT_MAPPER.readTree(serializer.serialize(message));
        ObjectNode value = (ObjectNode) OBJECT_MAPPER.readTree(envelope.get("value").asText());
        ((ObjectNode) (inNestedRequest ? value.get("httpRequest") : value)).put("newerServerField", "value");
        envelope.put("value", OBJECT_MAPPER.writeValueAsString(value));
        return OBJECT_MAPPER.writeValueAsString(envelope);
    }
}
