package org.mockserver.closurecallback.websocketclient;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelPipeline;
import io.netty.resolver.NoopAddressResolverGroup;
import org.mockserver.httpclient.HttpClientInitializer;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.proxyconfiguration.ProxyConfiguration;
import org.mockserver.socket.SocketAddresses;

import javax.annotation.Nullable;
import java.net.InetSocketAddress;

import static org.mockserver.configuration.Configuration.configuration;

/**
 * Opens a callback or breakpoint WebSocket through the proxy {@code MockServerClient}'s HTTP requests go through.
 * Every proxy type tunnels, because an HTTP proxy does not reliably relay a WebSocket upgrade sent to it in absolute form:
 * {@code CONNECT} for an HTTP or HTTPS proxy and SOCKS5 for a SOCKS proxy, each with the proxy's credentials when
 * both a username and a password are set.
 */
public final class WebSocketProxyTunnel {

    private WebSocketProxyTunnel() {
    }

    /**
     * @return the address to connect to: the server itself when there is no proxy; otherwise the server by name,
     * unresolved unless it is an IP literal, with the bootstrap set to look nothing up, so the proxy resolves it
     */
    public static InetSocketAddress connectAddress(Bootstrap bootstrap, InetSocketAddress serverAddress, @Nullable ProxyConfiguration proxyConfiguration) {
        if (proxyConfiguration == null) {
            return serverAddress;
        }
        bootstrap.resolver(NoopAddressResolverGroup.INSTANCE);
        return SocketAddresses.unresolvedUnlessIpLiteral(serverAddress.getHostString(), serverAddress.getPort());
    }

    /**
     * Adds, first in the pipeline, the handler that opens the tunnel; it holds back what the handlers after it write
     * until the proxy has opened the tunnel. Adds nothing when there is no proxy.
     */
    public static void addTunnelHandler(ChannelPipeline pipeline, @Nullable ProxyConfiguration proxyConfiguration, MockServerLogger mockServerLogger) {
        if (proxyConfiguration != null) {
            // the handler connects to the proxy itself, past the bootstrap's resolver, so a proxy given by name is looked up here
            InetSocketAddress proxyAddress = SocketAddresses.resolvedNow(proxyConfiguration.getProxyAddress());
            pipeline.addFirst(HttpClientInitializer.tunnelHandler(proxyConfiguration, proxyAddress, mockServerLogger, configuration().maxHeaderSize()));
        }
    }
}
