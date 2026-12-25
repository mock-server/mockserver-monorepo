package org.mockserver.netty.http3;

import io.netty.handler.codec.quic.QuicSslContext;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.tls.KeyAndCertificateFactory;
import org.mockserver.socket.tls.PEMToFile;
import org.mockserver.test.TestCertificates;
import org.slf4j.event.Level;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.configuration.ConfigurationProperties.DEFAULT_CERTIFICATE_AUTHORITY_PRIVATE_KEY;
import static org.mockserver.configuration.ConfigurationProperties.DEFAULT_CERTIFICATE_AUTHORITY_X509_CERTIFICATE;
import static org.mockserver.socket.tls.KeyAndCertificateFactoryFactory.createKeyAndCertificateFactory;

/**
 * The HTTP/3 TLS context is rebuilt on the refresh executor, never on the QUIC event loop that asks for it, and
 * picks up the same changes as the TCP context. Needs the QUIC native library.
 */
public class Http3ServerTlsContextTest {

    private static final String CLIENT_CA = "org/mockserver/netty/integration/tls/ca.pem";
    private static final String FIRST_LEAF = "org/mockserver/netty/integration/tls/";
    private static final String SECOND_LEAF = "org/mockserver/netty/integration/tls/separateca/";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final List<Runnable> queued = new CopyOnWriteArrayList<>();
    private final AtomicLong clock = new AtomicLong(TimeUnit.DAYS.toMillis(1));
    private final CapturingLogger logger = new CapturingLogger();

    @Before
    public void requireQuic() {
        Assume.assumeTrue("native QUIC transport not available on this platform -- skipping HTTP/3 test", Http3Server.isQuicAvailable());
    }

    @Test
    public void shouldRefuseNewConnectionsUntilAClientAuthenticationChangeIsRebuiltOnTheRefreshExecutor() throws Exception {
        Configuration configuration = bundledCaConfiguration();
        Http3ServerTlsContext tlsContext = tlsContext(configuration);
        QuicSslContext before = tlsContext.current();

        configuration.tlsMutualAuthenticationCertificateChain(CLIENT_CA).tlsMutualAuthenticationRequired(true);

        assertThat("refused, not built on the calling thread", tlsContext.current(), is(nullValue()));
        assertThat(tlsContext.current(), is(nullValue()));
        assertThat("one rebuild, however many connections ask", queued, hasSize(1));
        runQueued();
        QuicSslContext after = tlsContext.current();
        assertThat(after, is(notNullValue()));
        assertThat(after, is(not(sameInstance(before))));
    }

    @Test
    public void shouldWarnOnceAndBackOffWhileAClientAuthenticationChangeCannotBeBuilt() throws Exception {
        Configuration configuration = bundledCaConfiguration();
        Http3ServerTlsContext tlsContext = tlsContext(configuration);

        // requiring mTLS with only the bundled CA to trust is refused, so the rebuild fails
        configuration.tlsMutualAuthenticationRequired(true);
        assertThat(tlsContext.current(), is(nullValue()));
        runQueued();
        assertThat(rebuildWarnings(), is(1));

        assertThat(tlsContext.current(), is(nullValue()));
        assertThat("no retry before the back-off", queued, hasSize(0));
        clock.addAndGet(Http3ServerTlsContext.RETRY_AFTER_FAILURE_MS);
        assertThat(tlsContext.current(), is(nullValue()));
        assertThat(queued, hasSize(1));
        runQueued();
        assertThat("warned once for the same failing settings", rebuildWarnings(), is(1));

        configuration.tlsMutualAuthenticationCertificateChain(CLIENT_CA);
        assertThat(tlsContext.current(), is(nullValue()));
        assertThat("a new setting is tried at once", queued, hasSize(1));
        runQueued();
        assertThat(tlsContext.current(), is(notNullValue()));
    }

    @Test
    public void shouldPickUpAFixedCertificateReplacedOnDisk() throws Exception {
        File certificateFile = folder.newFile("certificate.pem");
        File privateKeyFile = folder.newFile("private-key.pem");
        Configuration configuration = fixedCertificateConfiguration(certificateFile, privateKeyFile);
        Http3ServerTlsContext tlsContext = tlsContext(configuration);
        QuicSslContext first = tlsContext.current();

        long firstModified = certificateFile.lastModified();
        copyLeaf(SECOND_LEAF, certificateFile, privateKeyFile);
        assertThat(certificateFile.setLastModified(firstModified + 5_000), is(true));
        assertThat("not checked again before the interval", tlsContext.current(), is(sameInstance(first)));
        assertThat(queued, hasSize(0));

        clock.addAndGet(TimeUnit.MINUTES.toMillis(1));
        assertThat("the current certificate is served until the rebuild is done", tlsContext.current(), is(sameInstance(first)));
        runQueued();
        assertThat(tlsContext.current(), is(not(sameInstance(first))));
    }

    @Test
    public void shouldKeepTheCurrentCertificateWhenAReplacementOnDiskIsNotValid() throws Exception {
        File certificateFile = folder.newFile("certificate.pem");
        File privateKeyFile = folder.newFile("private-key.pem");
        Configuration configuration = fixedCertificateConfiguration(certificateFile, privateKeyFile);
        Http3ServerTlsContext tlsContext = tlsContext(configuration);
        QuicSslContext first = tlsContext.current();

        // well formed, so only CertificateConfigurationValidator refuses it: QUIC itself would serve an expired leaf
        long firstModified = certificateFile.lastModified();
        TestCertificates.Issued expired = TestCertificates.clientCertificate("expired.mockserver.example", firstLeafCa(),
            TestCertificates.daysFromNow(-30), TestCertificates.daysFromNow(-1), KeyPurposeId.id_kp_serverAuth);
        Files.write(certificateFile.toPath(), TestCertificates.toPem(expired.certificate).getBytes(StandardCharsets.US_ASCII));
        Files.write(privateKeyFile.toPath(), pkcs8Pem(expired.keyPair.getPrivate()).getBytes(StandardCharsets.US_ASCII));
        assertThat(certificateFile.setLastModified(firstModified + 5_000), is(true));
        clock.addAndGet(TimeUnit.MINUTES.toMillis(1));
        tlsContext.current();
        runQueued();

        assertThat("checked by CertificateConfigurationValidator, as on TCP", rebuildWarnings(), is(1));
        assertThat(tlsContext.current(), is(sameInstance(first)));
    }

    @Test
    public void shouldNotGiveAConnectionAContextBuiltForClientAuthenticationSettingsSinceChangedBack() throws Exception {
        Configuration configuration = bundledCaConfiguration()
            .tlsMutualAuthenticationCertificateChain(CLIENT_CA)
            .tlsMutualAuthenticationRequired(true);
        AtomicReference<Runnable> duringNextCheck = new AtomicReference<>();
        Http3ServerTlsContext tlsContext = new Http3ServerTlsContext(configuration, logger,
            runningDuringRenewalCheck(createKeyAndCertificateFactory(configuration, logger), duringNextCheck), queued::add, clock::get);
        QuicSslContext mutualTlsOn = tlsContext.current();

        configuration.tlsMutualAuthenticationRequired(false);
        assertThat(tlsContext.current(), is(nullValue()));
        assertThat(queued, hasSize(1));
        // while a connection is choosing its context, the mTLS-off rebuild completes and mTLS is turned back on
        duringNextCheck.set(() -> {
            runQueued();
            configuration.tlsMutualAuthenticationRequired(true);
        });
        QuicSslContext given = tlsContext.current();

        assertThat("mTLS is on, so only the mTLS-on context, or a refusal", given == mutualTlsOn || given == null, is(true));
    }

    @Test
    public void shouldKeepServingWhenOnlyASettingQuicDoesNotUseChanges() throws Exception {
        Configuration configuration = bundledCaConfiguration();
        Http3ServerTlsContext tlsContext = tlsContext(configuration);
        QuicSslContext before = tlsContext.current();

        configuration.tlsProtocols("TLSv1.2").http2Enabled(false);

        assertThat(tlsContext.current(), is(sameInstance(before)));
        assertThat("QUIC is TLS 1.3 and h3 only, so nothing is rebuilt", queued, hasSize(0));
    }

    private static Configuration bundledCaConfiguration() {
        return configuration()
            .tlsMutualAuthenticationAllowBundledCa(false)
            .dynamicallyCreateCertificateAuthorityCertificate(false)
            .certificateAuthorityCertificate(DEFAULT_CERTIFICATE_AUTHORITY_X509_CERTIFICATE)
            .certificateAuthorityPrivateKey(DEFAULT_CERTIFICATE_AUTHORITY_PRIVATE_KEY);
    }

    private Http3ServerTlsContext tlsContext(Configuration configuration) throws Exception {
        return new Http3ServerTlsContext(configuration, logger, createKeyAndCertificateFactory(configuration, logger), queued::add, clock::get);
    }

    private void runQueued() {
        List<Runnable> tasks = List.copyOf(queued);
        queued.clear();
        tasks.forEach(Runnable::run);
    }

    private int rebuildWarnings() {
        return (int) logger.logged.stream()
            .filter(entry -> entry.getLogLevel() == Level.WARN && entry.getMessageFormat().startsWith("could not rebuild the HTTP/3 TLS context"))
            .count();
    }

    private Configuration fixedCertificateConfiguration(File certificateFile, File privateKeyFile) throws Exception {
        copyLeaf(FIRST_LEAF, certificateFile, privateKeyFile);
        return configuration()
            .dynamicallyCreateCertificateAuthorityCertificate(false)
            .certificateAuthorityCertificate(folder.getRoot().getAbsolutePath() + "/ca.pem")
            .certificateAuthorityPrivateKey(folder.getRoot().getAbsolutePath() + "/ca-key.pem")
            .x509CertificatePath(certificateFile.getAbsolutePath())
            .privateKeyPath(privateKeyFile.getAbsolutePath());
    }

    // the leaf, its key and the CA that signed it, so the replacement passes CertificateConfigurationValidator
    private void copyLeaf(String directory, File certificateFile, File privateKeyFile) throws Exception {
        copyResource(directory + "leaf-cert.pem", certificateFile);
        copyResource(directory + "leaf-key-pkcs8.pem", privateKeyFile);
        copyResource(directory + "ca.pem", new File(folder.getRoot(), "ca.pem"));
        copyResource(directory + "ca-key-pkcs8.pem", new File(folder.getRoot(), "ca-key.pem"));
    }

    private static void copyResource(String resource, File file) throws Exception {
        try (InputStream in = Http3ServerTlsContextTest.class.getClassLoader().getResourceAsStream(resource)) {
            Files.write(file.toPath(), in.readAllBytes());
        }
    }

    private static TestCertificates.Issued firstLeafCa() {
        return TestCertificates.issuer(
            PEMToFile.x509FromPEMFile(FIRST_LEAF + "ca.pem"),
            PEMToFile.privateKeyFromPEMFile(FIRST_LEAF + "ca-key-pkcs8.pem")
        );
    }

    private static String pkcs8Pem(PrivateKey privateKey) {
        return "-----BEGIN PRIVATE KEY-----\n"
            + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(privateKey.getEncoded())
            + "\n-----END PRIVATE KEY-----\n";
    }

    private static KeyAndCertificateFactory runningDuringRenewalCheck(KeyAndCertificateFactory factory, AtomicReference<Runnable> task) {
        return new KeyAndCertificateFactory() {
            @Override
            public void buildAndSaveCertificateAuthorityPrivateKeyAndX509Certificate() {
                factory.buildAndSaveCertificateAuthorityPrivateKeyAndX509Certificate();
            }

            @Override
            public void buildAndSavePrivateKeyAndX509Certificate() {
                factory.buildAndSavePrivateKeyAndX509Certificate();
            }

            @Override
            public boolean certificateNotYetCreated() {
                return factory.certificateNotYetCreated();
            }

            @Override
            public PrivateKey privateKey() {
                return factory.privateKey();
            }

            @Override
            public X509Certificate x509Certificate() {
                return factory.x509Certificate();
            }

            @Override
            public X509Certificate certificateAuthorityX509Certificate() {
                return factory.certificateAuthorityX509Certificate();
            }

            @Override
            public List<X509Certificate> certificateChain() {
                return factory.certificateChain();
            }

            @Override
            public boolean certificateNeedsRenewal() {
                Runnable once = task.getAndSet(null);
                if (once != null) {
                    once.run();
                }
                return factory.certificateNeedsRenewal();
            }
        };
    }

    private static final class CapturingLogger extends MockServerLogger {
        private final List<LogEntry> logged = new CopyOnWriteArrayList<>();

        private CapturingLogger() {
            super(Http3ServerTlsContextTest.class);
        }

        @Override
        public boolean isEnabledForInstance(Level level) {
            return true;
        }

        @Override
        public void logEvent(LogEntry logEntry) {
            logged.add(logEntry);
        }
    }
}
