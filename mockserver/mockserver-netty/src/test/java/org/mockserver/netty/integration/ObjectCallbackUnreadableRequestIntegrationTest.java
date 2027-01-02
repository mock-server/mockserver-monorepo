package org.mockserver.netty.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.model.HttpObjectCallback;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.netty.MockServer;
import org.mockserver.serialization.ObjectMapperFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.stop.Stop.stopQuietly;
import static org.mockserver.testing.closurecallback.ViaWebSocket.viaWebSocket;

/**
 * A Java object callback sent a request it cannot read, such as one from a newer MockServer with a field the client
 * does not know, replies with an error at once: the request waiting on it is answered 502 CALLBACK_FAILED straight
 * away, not when its future times out, and the callback client stays connected for the next request.
 */
public class ObjectCallbackUnreadableRequestIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final String CLIENT_FAILED = "its callback client reported an error instead of a response";
    private static final long FUTURE_TIMEOUT_MILLIS = 120_000L;

    private static RegistryMockServer mockServer;
    private static MockServerClient mockServerClient;

    @BeforeClass
    public static void startServer() {
        mockServer = new RegistryMockServer();
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    @Test
    public void shouldAnswerAResponseCallbackAtOnceWhenItsClientCannotReadTheRequest() throws Exception {
        viaWebSocket(() -> {
            HttpObjectCallback callback = mockServerClient
                .when(request().withPath("/response-newer"))
                .respond(request -> response().withBody("answered"))[0]
                .getHttpResponseObjectCallback();
            sendUnknownFieldTo(callback.getClientId(), HttpRequest.class);

            assertAnsweredAtOnceWithClientFailed("/response-newer");
            assertAnsweredAtOnceWithClientFailed("/response-newer");
        });
    }

    @Test
    public void shouldAnswerAForwardCallbackAtOnceWhenItsClientCannotReadTheRequest() throws Exception {
        viaWebSocket(() -> {
            HttpObjectCallback callback = mockServerClient
                .when(request().withPath("/forward-newer"))
                .forward(request -> request.withPath("/upstream"))[0]
                .getHttpForwardObjectCallback();
            sendUnknownFieldTo(callback.getClientId(), HttpRequest.class);

            assertAnsweredAtOnceWithClientFailed("/forward-newer");
            assertAnsweredAtOnceWithClientFailed("/forward-newer");
        });
    }

    @Test
    public void shouldAnswerAResponseOverrideAtOnceWhenItsClientCannotReadTheForwardedRequestAndResponse() throws Exception {
        viaWebSocket(() -> {
            mockServerClient.when(request().withPath("/override-upstream")).respond(response().withBody("upstream"));
            HttpObjectCallback callback = mockServerClient
                .when(request().withPath("/override-newer"))
                .forward(
                    request -> request.withPath("/override-upstream").withHeader("Host", "127.0.0.1:" + mockServer.getLocalPort()),
                    (request, response) -> response.withBody("overridden")
                )[0]
                .getHttpForwardObjectCallback();
            sendUnknownFieldTo(callback.getClientId(), HttpRequestAndHttpResponse.class);

            assertAnsweredAtOnceWithClientFailed("/override-newer");
        });
    }

    // simulates a newer MockServer: each callback frame of the given type carries a field this client does not know
    private static void sendUnknownFieldTo(String clientId, Class<?> frameType) {
        Channel callbackChannel = mockServer.registeredChannel(clientId);
        assertThat("the callback client is connected over its WebSocket", callbackChannel, notNullValue());
        callbackChannel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                if (msg instanceof TextWebSocketFrame) {
                    TextWebSocketFrame frame = (TextWebSocketFrame) msg;
                    ObjectNode envelope = (ObjectNode) OBJECT_MAPPER.readTree(frame.text());
                    if (frameType.getName().equals(envelope.path("type").asText())) {
                        ObjectNode value = (ObjectNode) OBJECT_MAPPER.readTree(envelope.get("value").asText());
                        ((ObjectNode) (frameType == HttpRequest.class ? value : value.get("httpRequest"))).put("newerServerField", "value");
                        envelope.put("value", OBJECT_MAPPER.writeValueAsString(value));
                        frame.release();
                        msg = new TextWebSocketFrame(OBJECT_MAPPER.writeValueAsString(envelope));
                    }
                }
                ctx.write(msg, promise);
            }
        });
    }

    private static void assertAnsweredAtOnceWithClientFailed(String path) throws IOException {
        long start = System.nanoTime();
        HttpURLConnection connection = (HttpURLConnection) new URL("http://127.0.0.1:" + mockServer.getLocalPort() + path).openConnection();
        connection.setReadTimeout((int) FUTURE_TIMEOUT_MILLIS);
        int status = connection.getResponseCode();
        String body;
        try (InputStream errorStream = connection.getErrorStream()) {
            body = errorStream != null ? new String(errorStream.readAllBytes(), StandardCharsets.UTF_8) : "";
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(body, status, is(502));
        assertThat(body, containsString(CLIENT_FAILED));
        assertThat("answered well before the future times out", elapsedMillis, lessThan(FUTURE_TIMEOUT_MILLIS / 4));
    }

    private static final class RegistryMockServer extends MockServer {
        private RegistryMockServer() {
            super(configuration().logLevel("WARN").startupWarmup(false).maxFutureTimeoutInMillis(FUTURE_TIMEOUT_MILLIS), 0);
        }

        private Channel registeredChannel(String clientId) {
            return httpState.getWebSocketClientRegistry().registeredChannel(clientId);
        }
    }
}
