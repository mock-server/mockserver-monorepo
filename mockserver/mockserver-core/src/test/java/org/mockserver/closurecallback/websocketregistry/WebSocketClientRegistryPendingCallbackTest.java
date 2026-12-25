package org.mockserver.closurecallback.websocketregistry;

import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * A response or forward callback registered with a client id is told the client has gone when that client, or the
 * channel the callback was sent on, goes; and it leaves no state behind once it completes, however it completes.
 */
public class WebSocketClientRegistryPendingCallbackTest {

    private final WebSocketClientRegistry registry = new WebSocketClientRegistry(configuration(), new MockServerLogger());
    private final String clientId = UUID.randomUUID().toString();
    private final String otherClientId = UUID.randomUUID().toString();
    private final List<String> gone = new CopyOnWriteArrayList<>();
    private final List<EmbeddedChannel> channels = new CopyOnWriteArrayList<>();

    @After
    public void closeChannels() {
        for (EmbeddedChannel channel : channels) {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void shouldTellEveryCallbackWaitingOnAClientThatItHasGoneWhenItIsUnregistered() {
        registered(clientId);
        registered(otherClientId);
        registry.registerResponseCallbackHandler(clientId, "throws", new WebSocketResponseCallback() {
            @Override
            public void handle(HttpResponse httpResponse) {
            }

            @Override
            public void clientGone() {
                gone.add("throws");
                throw new IllegalStateException("callback failed");
            }
        });
        registry.registerResponseCallbackHandler(clientId, "response", responseCallback("response"));
        registry.registerForwardCallbackHandler(clientId, "forward", forwardCallback("forward"));
        registry.registerResponseCallbackHandler(otherClientId, "other", responseCallback("other"));

        registry.unregisterClient(clientId);

        assertThat(gone, containsInAnyOrder("throws", "response", "forward"));
        // the other client's callback and its index entry
        assertThat(registry.pendingCallbackCount(), is(2));
    }

    @Test
    public void shouldLeaveNoStateWhenACallbackCompletes() {
        registered(clientId);
        registry.registerResponseCallbackHandler(clientId, "response", responseCallback("response"));
        registry.registerForwardCallbackHandler(clientId, "forward", forwardCallback("forward"));

        registry.unregisterResponseCallbackHandler("response");
        registry.unregisterForwardCallbackHandler("forward");
        assertThat(registry.pendingCallbackCount(), is(0));

        registry.unregisterClient(clientId);
        assertThat(gone, is(empty()));
    }

    @Test
    public void shouldLeaveNoStateWhenTheResponseACallbackCompletesFailsFirst() {
        registered(clientId);
        CompletableFuture<HttpResponse> response = new CompletableFuture<>();
        registry.registerResponseCallbackHandler(clientId, "response", responseCallback("response"), response);
        assertThat(registry.pendingCallbackCount(), is(2));

        response.completeExceptionally(new TimeoutException());

        assertThat(registry.pendingCallbackCount(), is(0));
    }

    @Test
    public void shouldTellOnlyTheCallbacksSentOnAReplacedChannelWhenItCloses() {
        EmbeddedChannel replaced = registered(clientId);
        registry.registerResponseCallbackHandler(clientId, "on-replaced", responseCallback("on-replaced"));
        EmbeddedChannel current = registered(clientId);
        registry.registerResponseCallbackHandler(clientId, "on-current", responseCallback("on-current"));

        registry.unregisterClient(clientId, replaced);

        assertThat(gone, containsInAnyOrder("on-replaced"));
        assertThat(current.isOpen(), is(true));
        assertThat(registry.pendingCallbackCount(), is(2));
    }

    @Test
    public void shouldTellTheCallbacksSentOnAChannelWhoseUpgradeIsAbandoned() {
        EmbeddedChannel previousChannel = registered(clientId);
        EmbeddedChannel abandoned = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        channels.add(abandoned);
        WebSocketClientRegistry.PreviousRegistration previous = registry.registerChannel(clientId, abandoned, false);
        registry.registerResponseCallbackHandler(clientId, "on-abandoned", responseCallback("on-abandoned"));

        registry.restoreChannel(clientId, abandoned, previous);

        assertThat(gone, containsInAnyOrder("on-abandoned"));
        assertThat(registry.registeredChannel(clientId) == previousChannel, is(true));
        assertThat(registry.pendingCallbackCount(), is(0));
    }

    private EmbeddedChannel registered(String id) {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        channels.add(channel);
        registry.registerClient(id, channel.pipeline().firstContext());
        Object message;
        while ((message = channel.readOutbound()) != null) {
            ReferenceCountUtil.release(message);
        }
        return channel;
    }

    private WebSocketResponseCallback responseCallback(String name) {
        return new WebSocketResponseCallback() {
            @Override
            public void handle(HttpResponse httpResponse) {
            }

            @Override
            public void clientGone() {
                gone.add(name);
            }
        };
    }

    private WebSocketRequestCallback forwardCallback(String name) {
        return new WebSocketRequestCallback() {
            @Override
            public void handle(HttpRequest httpRequest) {
            }

            @Override
            public void handleError(HttpResponse httpResponse) {
            }

            @Override
            public void clientGone() {
                gone.add(name);
            }
        };
    }
}
