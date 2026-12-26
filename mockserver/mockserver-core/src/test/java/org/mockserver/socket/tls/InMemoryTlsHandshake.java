package org.mockserver.socket.tls;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.util.ReferenceCountUtil;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;

/**
 * Runs a TLS handshake in memory between a trust-all JDK client and an engine of a server {@link SslContext}, and
 * returns the leaf certificate the server presented.
 */
public final class InMemoryTlsHandshake {

    private InMemoryTlsHandshake() {
    }

    public static X509Certificate servedLeafCertificate(SslContext serverContext, String sniHostname) throws Exception {
        SSLContext clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new SecureRandom());
        SSLEngine client = clientContext.createSSLEngine();
        client.setUseClientMode(true);
        if (sniHostname != null) {
            SSLParameters parameters = client.getSSLParameters();
            parameters.setServerNames(Collections.singletonList(new SNIHostName(sniHostname)));
            client.setSSLParameters(parameters);
        }
        SSLEngine server = serverContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
        try {
            ByteBuffer clientToServer = ByteBuffer.allocate(256 * 1024);
            ByteBuffer serverToClient = ByteBuffer.allocate(256 * 1024);
            ByteBuffer clientApplication = ByteBuffer.allocate(256 * 1024);
            ByteBuffer serverApplication = ByteBuffer.allocate(256 * 1024);
            ByteBuffer empty = ByteBuffer.allocate(0);
            client.beginHandshake();
            server.beginHandshake();
            for (int i = 0; i < 1000 && !(finished(client) && finished(server)); i++) {
                step(client, empty, clientToServer);
                clientToServer.flip();
                unwrap(server, clientToServer, serverApplication);
                clientToServer.compact();
                step(server, empty, serverToClient);
                serverToClient.flip();
                unwrap(client, serverToClient, clientApplication);
                serverToClient.compact();
            }
            if (!finished(client)) {
                throw new SSLException("handshake did not finish: client " + client.getHandshakeStatus() + ", server " + server.getHandshakeStatus());
            }
            return (X509Certificate) client.getSession().getPeerCertificates()[0];
        } finally {
            ReferenceCountUtil.release(server);
        }
    }

    private static boolean finished(SSLEngine engine) {
        return engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
            || engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED;
    }

    private static void step(SSLEngine engine, ByteBuffer source, ByteBuffer destination) throws SSLException {
        runTasks(engine);
        if (engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
            engine.wrap(source, destination);
            runTasks(engine);
        }
    }

    private static void unwrap(SSLEngine engine, ByteBuffer source, ByteBuffer destination) throws SSLException {
        while (source.hasRemaining()) {
            SSLEngineResult result = engine.unwrap(source, destination);
            runTasks(engine);
            if (result.getStatus() != SSLEngineResult.Status.OK || result.bytesConsumed() == 0) {
                return;
            }
        }
    }

    private static void runTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }
}
