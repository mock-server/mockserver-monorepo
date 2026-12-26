package org.mockserver.socket.tls;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.tls.bouncycastle.BCKeyAndCertificateFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.socket.tls.PEMToFile.privateKeyFromPEMFile;
import static org.mockserver.socket.tls.PEMToFile.x509ChainFromPEMFile;

/**
 * A dynamically-discovered name re-signs the leaf certificate with the key pair the server already has,
 * before and after the {@code maxSubjectAlternativeNames} cap, and the served certificate still covers the
 * configured name and the newest discovered one. Instance-only, so it runs in the parallel test phase.
 */
public class LeafCertificateKeyPairReuseTest {

    private static final int MAX_SUBJECT_ALTERNATIVE_NAMES = 5;
    private static final String CONFIGURED_NAME = "configured.reuse.test";

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Configuration configuration;

    @Before
    public void setUp() {
        configuration = configuration()
            .dynamicallyCreateCertificateAuthorityCertificate(true)
            .directoryToSaveDynamicSSLCertificate(tempFolder.getRoot().getAbsolutePath())
            .maxSubjectAlternativeNames(MAX_SUBJECT_ALTERNATIVE_NAMES)
            .sslSubjectAlternativeNameDomains(CONFIGURED_NAME);
    }

    @Test
    public void shouldGenerateOneLeafKeyPairForManyDistinctNamesPastTheCap() throws Exception {
        BCKeyAndCertificateFactory factory = new BCKeyAndCertificateFactory(configuration, new MockServerLogger());
        Set<PublicKey> leafKeys = new HashSet<>();
        List<BigInteger> serials = new ArrayList<>();

        for (int i = 0; i < 2 * MAX_SUBJECT_ALTERNATIVE_NAMES; i++) {
            String name = "name" + i + ".reuse.test";
            configuration.addSubjectAlternativeName(name);
            factory.buildAndSavePrivateKeyAndX509Certificate();

            X509Certificate leaf = factory.x509Certificate();
            leaf.verify(factory.certificateAuthorityX509Certificate().getPublicKey());
            leafKeys.add(leaf.getPublicKey());
            serials.add(leaf.getSerialNumber());
            assertThat(dnsNames(leaf), hasItem(name));
            assertThat(dnsNames(leaf), hasItem(CONFIGURED_NAME));
            assertKeyMatchesCertificate(factory);
        }

        assertThat("distinct leaf key pairs generated", leafKeys.size(), is(1));
        assertThat("every re-signed leaf has its own serial", new HashSet<>(serials).size(), is(serials.size()));
    }

    @Test
    public void shouldServeTheNewestAndConfiguredNamesWithOneKeyPairPastTheCap() throws Exception {
        NettySslContextFactory sslContextFactory = new NettySslContextFactory(configuration, new MockServerLogger(), true);
        Set<PublicKey> servedKeys = new HashSet<>();
        List<String> added = new ArrayList<>();

        for (int i = 0; i < 2 * MAX_SUBJECT_ALTERNATIVE_NAMES; i++) {
            String name = "served" + i + ".reuse.test";
            added.add(name);
            configuration.addSubjectAlternativeName(name);

            X509Certificate served = servedLeafCertificate(sslContextFactory.createServerSslContext());
            servedKeys.add(served.getPublicKey());
            assertThat(dnsNames(served), hasItem(name));
            assertThat(dnsNames(served), hasItem(CONFIGURED_NAME));
        }

        // the cap still evicts the oldest discovered names: only the key pair is reused
        X509Certificate last = servedLeafCertificate(sslContextFactory.createServerSslContext());
        assertThat(dnsNames(last), not(hasItem(added.get(0))));
        assertThat("distinct leaf key pairs served", servedKeys.size(), is(1));
    }

    @Test
    public void shouldPersistAMatchingKeyAndCertificate() throws Exception {
        configuration.proactivelyInitialiseTLS(true);
        BCKeyAndCertificateFactory factory = new BCKeyAndCertificateFactory(configuration, new MockServerLogger());
        configuration.addSubjectAlternativeName("persisted.reuse.test");

        factory.buildAndSavePrivateKeyAndX509Certificate();

        X509Certificate persistedCertificate = x509ChainFromPEMFile(configuration.x509CertificatePath()).get(0);
        assertThat(dnsNames(persistedCertificate), hasItem("persisted.reuse.test"));
        assertThat(privateKeyFromPEMFile(configuration.privateKeyPath()).getEncoded(), equalTo(factory.privateKey().getEncoded()));
        assertKeyMatchesCertificate(factory);
    }

    private static void assertKeyMatchesCertificate(BCKeyAndCertificateFactory factory) {
        try {
            byte[] challenge = "leaf-key-pair-reuse".getBytes();
            java.security.Signature signer = java.security.Signature.getInstance("SHA256withRSA");
            signer.initSign(factory.privateKey());
            signer.update(challenge);
            byte[] signature = signer.sign();
            java.security.Signature verifier = java.security.Signature.getInstance("SHA256withRSA");
            verifier.initVerify(factory.x509Certificate().getPublicKey());
            verifier.update(challenge);
            assertThat("private key must match the leaf certificate", verifier.verify(signature), is(true));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static Set<String> dnsNames(X509Certificate certificate) {
        try {
            Set<String> names = new HashSet<>();
            if (certificate.getSubjectAlternativeNames() != null) {
                for (List<?> entry : certificate.getSubjectAlternativeNames()) {
                    if (Integer.valueOf(2).equals(entry.get(0))) {
                        names.add(String.valueOf(entry.get(1)));
                    }
                }
            }
            return names;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Runs an in-memory TLS handshake against the server context and returns the leaf the client receives.
     */
    private static X509Certificate servedLeafCertificate(SslContext serverContext) throws Exception {
        SSLEngine server = serverContext.newEngine(ByteBufAllocator.DEFAULT);
        try {
            SSLContext clientContext = SSLContext.getInstance("TLS");
            clientContext.init(null, InsecureTrustManagerFactory.INSTANCE.getTrustManagers(), null);
            SSLEngine client = clientContext.createSSLEngine("localhost", 443);
            client.setUseClientMode(true);

            int packetSize = Math.max(client.getSession().getPacketBufferSize(), server.getSession().getPacketBufferSize());
            ByteBuffer clientToServer = ByteBuffer.allocate(4 * packetSize);
            ByteBuffer serverToClient = ByteBuffer.allocate(4 * packetSize);
            ByteBuffer clientApplication = ByteBuffer.allocate(4 * packetSize);
            ByteBuffer serverApplication = ByteBuffer.allocate(4 * packetSize);
            ByteBuffer empty = ByteBuffer.allocate(0);

            client.beginHandshake();
            server.beginHandshake();
            for (int i = 0; i < 200 && !(finished(client) && finished(server)); i++) {
                client.wrap(empty, clientToServer);
                runDelegatedTasks(client);
                server.wrap(empty, serverToClient);
                runDelegatedTasks(server);
                clientToServer.flip();
                server.unwrap(clientToServer, serverApplication);
                clientToServer.compact();
                runDelegatedTasks(server);
                serverToClient.flip();
                client.unwrap(serverToClient, clientApplication);
                serverToClient.compact();
                runDelegatedTasks(client);
            }
            assertThat("in-memory handshake must complete", finished(client) && finished(server), is(true));
            return (X509Certificate) client.getSession().getPeerCertificates()[0];
        } finally {
            ReferenceCountUtil.release(server);
        }
    }

    private static boolean finished(SSLEngine engine) {
        SSLEngineResult.HandshakeStatus status = engine.getHandshakeStatus();
        return status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING || status == SSLEngineResult.HandshakeStatus.FINISHED;
    }

    private static void runDelegatedTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }
}
