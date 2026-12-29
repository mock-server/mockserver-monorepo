package org.mockserver.netty.websocketregistry;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Test;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.AuthenticationResult;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.HttpState;
import org.mockserver.model.HttpRequest;
import org.mockserver.scheduler.Scheduler;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockserver.closurecallback.websocketclient.WebSocketClient.CLIENT_REGISTRATION_ID_HEADER;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * Neither control plane WebSocket is scoped by namespace: the dashboard shows every namespace's traffic, and a callback
 * client id can be claimed whatever namespace the expectations that use it are in, which would hand a caller another
 * team's requests and breakpoint exchanges. So a caller {@code controlPlaneNamespaceMapping} binds to namespaces is
 * refused both, and can register or claim no client id. With a mapping but no authentication there is nobody to match,
 * so both are refused.
 */
public class ControlPlaneWebSocketNamespaceBindingTest {

    private HttpState httpState;

    private void start(Configuration configuration, String callerScope) {
        MockServerLogger logger = new MockServerLogger(configuration, ControlPlaneWebSocketNamespaceBindingTest.class);
        httpState = new HttpState(configuration, logger, new Scheduler(configuration, logger, true));
        if (callerScope != null) {
            httpState.setControlPlaneAuthenticationHandler(new AuthenticationHandler() {
                @Override
                public boolean controlPlaneRequestAuthenticated(HttpRequest request) {
                    return true;
                }

                @Override
                public AuthenticationResult authenticate(HttpRequest request) {
                    return AuthenticationResult.authenticated("caller", "verified-test", Map.of(), Set.of(callerScope));
                }
            });
        }
    }

    private static Configuration mapped() {
        return configuration().controlPlaneNamespaceMapping(Map.of("scope:team-a", Set.of("payments"), "scope:platform-admins", Set.of("*")));
    }

    @After
    public void stop() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private static final class Outcome {
        Object admitted;
        FullHttpResponse rejection;
    }

    private Outcome upgrade(String path, BiFunction<ChannelHandlerContext, FullHttpRequest, Object> gate) {
        Outcome outcome = new Outcome();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                FullHttpRequest request = (FullHttpRequest) msg;
                try {
                    outcome.admitted = gate.apply(ctx, request);
                } finally {
                    request.release();
                }
            }
        });
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path));
        outcome.rejection = channel.readOutbound();
        channel.finishAndReleaseAll();
        return outcome;
    }

    private Outcome dashboard() {
        return upgrade("/_mockserver_ui_websocket", (ctx, request) ->
            ControlPlaneWebSocketUpgradeGate.allowUpgrade(ctx, request, httpState, httpState.getMockServerLogger(), false, "dashboard UI") ? Boolean.TRUE : null);
    }

    private Outcome callback() {
        return upgrade("/_mockserver_callback_websocket", (ctx, request) ->
            ControlPlaneWebSocketUpgradeGate.admitUpgrade(ctx, request, httpState, httpState.getMockServerLogger(), false, "callback"));
    }

    @Test
    public void aBoundCallerIsRefusedBothSockets() {
        start(mapped(), "team-a");

        Outcome dashboard = dashboard();
        Outcome callback = callback();

        assertThat(dashboard.admitted, nullValue());
        assertThat(dashboard.rejection.status().code(), is(403));
        assertThat(callback.admitted, nullValue());
        assertThat(callback.rejection.status().code(), is(403));
    }

    @Test
    public void aBoundCallerCanRegisterNoClientIdAndCannotClaimOneWhoseHolderHasGone() {
        start(mapped(), "team-a");
        // a global object-callback expectation's client id, whose holder has disconnected
        EmbeddedChannel formerHolder = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        httpState.getWebSocketClientRegistry().registerClient("global-callback-client", formerHolder.pipeline().firstContext());
        formerHolder.finishAndReleaseAll();

        for (String clientId : new String[]{"fresh-client-id", "global-callback-client"}) {
            EmbeddedChannel claimant = new EmbeddedChannel(new HttpServerCodec(), new HttpObjectAggregator(65536), new CallbackWebSocketServerHandler(httpState));
            claimant.writeInbound(Unpooled.copiedBuffer(callbackUpgrade(clientId), StandardCharsets.US_ASCII));

            String response = outbound(claimant);
            assertThat(clientId, response, startsWith("HTTP/1.1 403"));
            Channel registered = httpState.getWebSocketClientRegistry().registeredChannel(clientId);
            assertThat(clientId, registered == claimant, is(false));
            claimant.finishAndReleaseAll();
        }
    }

    @Test
    public void anUnrestrictedCallerRegistersItsClientIdThroughTheSameHandler() {
        start(mapped(), "platform-admins");
        EmbeddedChannel claimant = new EmbeddedChannel(new HttpServerCodec(), new HttpObjectAggregator(65536), new CallbackWebSocketServerHandler(httpState));

        claimant.writeInbound(Unpooled.copiedBuffer(callbackUpgrade("admin-client-id"), StandardCharsets.US_ASCII));

        assertThat(outbound(claimant), startsWith("HTTP/1.1 101"));
        assertThat(httpState.getWebSocketClientRegistry().registeredChannel("admin-client-id") == claimant, is(true));
        claimant.finishAndReleaseAll();
    }

    private static String callbackUpgrade(String clientId) {
        return "GET /_mockserver_callback_websocket HTTP/1.1\r\n"
            + "Host: localhost\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
            + "Sec-WebSocket-Version: 13\r\n"
            + CLIENT_REGISTRATION_ID_HEADER + ": " + clientId + "\r\n"
            + "\r\n";
    }

    private static String outbound(EmbeddedChannel channel) {
        StringBuilder written = new StringBuilder();
        for (Object message = channel.readOutbound(); message != null; message = channel.readOutbound()) {
            if (message instanceof ByteBuf) {
                written.append(((ByteBuf) message).toString(StandardCharsets.US_ASCII));
            }
            ReferenceCountUtil.release(message);
        }
        return written.toString();
    }

    @Test
    public void anUnrestrictedCallerKeepsTheDashboard() {
        start(mapped(), "platform-admins");

        assertThat(dashboard().admitted, is(Boolean.TRUE));
    }

    @Test
    public void aMappingWithoutAuthenticationRefusesBothSockets() {
        start(mapped(), null);

        assertThat(dashboard().rejection.status().code(), is(403));
        assertThat(callback().rejection.status().code(), is(403));
    }

    @Test
    public void withoutAMappingOrAuthenticationBothSocketsStayOpen() {
        start(configuration(), null);

        assertThat(dashboard().admitted, is(Boolean.TRUE));
        assertThat(((ControlPlaneWebSocketUpgradeGate.Admission) callback().admitted).authenticated(), is(false));
    }
}
