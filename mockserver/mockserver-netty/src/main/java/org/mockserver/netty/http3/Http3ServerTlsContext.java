package org.mockserver.netty.http3;

import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicSslEngine;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ServerTlsSettings;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.tls.CertificateConfigurationValidator;
import org.mockserver.socket.tls.DataPlaneMutualTlsTrust;
import org.mockserver.socket.tls.FixedServerCertificateWatch;
import org.mockserver.socket.tls.KeyAndCertificateFactory;
import org.slf4j.event.Level;

import java.security.cert.X509Certificate;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.socket.tls.NettySslContextFactory.quicServerContextInputsSignature;
import static org.mockserver.socket.tls.NettySslContextFactory.subjectAlternativeNameSignature;

/**
 * The HTTP/3 listener's TLS context, rebuilt for the same changes as the TCP server context.
 * <p>
 * Each new QUIC connection takes its engine from {@link #newEngine} on the QUIC event loop, so every rebuild runs on
 * the refresh executor instead. When client authentication, client trust or the certificate's source has changed
 * ({@link #REFUSING_INPUTS}), connections are refused until the rebuild is done, so none is accepted under the old
 * settings. A new Subject Alternative Name, a leaf due for renewal, or a fixed certificate changed on disk keeps the
 * current certificate until the rebuild is done. TLS protocol versions and HTTP/2 do not apply to QUIC.
 */
final class Http3ServerTlsContext {

    static final long RETRY_AFTER_FAILURE_MS = 1_000L;
    // the inputs whose change refuses new connections until the rebuild is done
    private static final String REFUSING_INPUTS = "tlsMutualAuthenticationRequired, tlsMutualAuthenticationCertificateChain, "
        + "certificateAuthorityCertificate, certificateAuthorityPrivateKey, dynamicallyCreateCertificateAuthorityCertificate, "
        + "directoryToSaveDynamicSSLCertificate, privateKeyPath or x509CertificatePath";

    private final Configuration configuration;
    private final MockServerLogger mockServerLogger;
    private final KeyAndCertificateFactory keyAndCertificateFactory;
    private final Executor refreshExecutor;
    private final LongSupplier clock;
    private final FixedServerCertificateWatch fixedCertificateWatch;
    private final Object buildLock = new Object();
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private final AtomicReference<Built> built = new AtomicReference<>();
    // the inputs of the last failed rebuild, retried no sooner than retryAfterMs unless they change
    private volatile String failedInputs;
    private volatile long retryAfterMs;

    Http3ServerTlsContext(Configuration configuration, MockServerLogger mockServerLogger, KeyAndCertificateFactory keyAndCertificateFactory, Executor refreshExecutor) throws Exception {
        this(configuration, mockServerLogger, keyAndCertificateFactory, refreshExecutor, System::currentTimeMillis);
    }

    /**
     * Builds the first context, generating the certificate only if none has been created.
     */
    Http3ServerTlsContext(Configuration configuration, MockServerLogger mockServerLogger, KeyAndCertificateFactory keyAndCertificateFactory, Executor refreshExecutor, LongSupplier clock) throws Exception {
        this.configuration = configuration;
        this.mockServerLogger = mockServerLogger;
        this.keyAndCertificateFactory = keyAndCertificateFactory;
        this.refreshExecutor = refreshExecutor;
        this.clock = clock;
        this.fixedCertificateWatch = new FixedServerCertificateWatch(clock);
        synchronized (buildLock) {
            built.set(build(keyAndCertificateFactory.certificateNotYetCreated()));
        }
    }

    QuicSslEngine newEngine(QuicChannel channel) {
        QuicSslContext context = current();
        if (context == null) {
            // as Netty's codec does when it refuses an engine, so the connection's resources are freed
            channel.unsafe().closeForcibly();
            throw new IllegalStateException("HTTP/3 connection refused until the TLS context is rebuilt for a changed " + REFUSING_INPUTS);
        }
        return context.newEngine(channel.alloc());
    }

    /**
     * @return the context for a new connection, or null while it must be refused; never builds on the calling thread
     * unless the refresh executor runs its task there
     */
    QuicSslContext current() {
        Built current = built.get();
        // read the generation BEFORE the values it guards: writers change a value, then advance the generation
        long generation = configuration.serverTLSContextGeneration();
        boolean renewalDue = keyAndCertificateFactory.certificateNeedsRenewal();
        ServerTlsSettings settings = ServerTlsSettings.of(configuration);
        boolean fixedCertificateRecheckDue = fixedCertificateWatch.recheckDue(settings.x509CertificatePath(), settings.privateKeyPath());
        if (generation == current.generation && !renewalDue && !fixedCertificateRecheckDue) {
            return current.context;
        }
        String inputs = quicServerContextInputsSignature(settings, settings);
        String subjectAlternativeNames = subjectAlternativeNameSignature(configuration, settings);
        boolean clientAuthenticationChanged = !inputs.equals(current.inputs);
        if (clientAuthenticationChanged || renewalDue || fixedCertificateRecheckDue || !subjectAlternativeNames.equals(current.subjectAlternativeNames)) {
            refreshInBackground(inputs + "\n" + subjectAlternativeNames);
        } else {
            // the generation moved but no input changed value; a context built meanwhile is kept
            built.compareAndSet(current, current.at(generation));
        }
        // only a context built for the inputs just read: one built meanwhile may be for settings since changed back
        Built latest = built.get();
        if (inputs.equals(latest.inputs)) {
            return latest.context;
        }
        return clientAuthenticationChanged ? null : current.context;
    }

    private void refreshInBackground(String inputs) {
        if (inputs.equals(failedInputs) && clock.getAsLong() < retryAfterMs) {
            return;
        }
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            refreshExecutor.execute(this::refresh);
        } catch (RuntimeException rejected) {
            // a stopping server: the current context stays, and the next connection tries again
            refreshing.set(false);
        }
    }

    private void refresh() {
        try {
            synchronized (buildLock) {
                Built current = built.get();
                long generation = configuration.serverTLSContextGeneration();
                ServerTlsSettings settings = ServerTlsSettings.of(configuration);
                String inputs = quicServerContextInputsSignature(settings, settings);
                String subjectAlternativeNames = subjectAlternativeNameSignature(configuration, settings);
                boolean fixedCertificateChanged = fixedCertificateWatch.changedOnDisk(settings.x509CertificatePath(), settings.privateKeyPath(), mockServerLogger);
                if (!fixedCertificateChanged && !keyAndCertificateFactory.certificateNeedsRenewal()
                    && inputs.equals(current.inputs) && subjectAlternativeNames.equals(current.subjectAlternativeNames)) {
                    built.compareAndSet(current, current.at(generation));
                    return;
                }
                String attempted = inputs + "\n" + subjectAlternativeNames;
                try {
                    built.set(build(true));
                    failedInputs = null;
                } catch (Exception exception) {
                    boolean firstFailureForTheseInputs = !attempted.equals(failedInputs);
                    failedInputs = attempted;
                    retryAfterMs = clock.getAsLong() + RETRY_AFTER_FAILURE_MS;
                    if (firstFailureForTheseInputs && mockServerLogger.isEnabledForInstance(Level.WARN)) {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.WARN)
                                .setMessageFormat("could not rebuild the HTTP/3 TLS context for changed settings, so a change to {} refuses new HTTP/3 connections and any other change keeps the current certificate: {}")
                                .setArguments(REFUSING_INPUTS, exception.getMessage())
                                .setThrowable(exception)
                        );
                    }
                }
            }
        } finally {
            refreshing.set(false);
        }
    }

    private Built build(boolean generateCertificate) throws Exception {
        // the generation and the snapshot BEFORE the build, so a change landing mid-build forces another one
        long generation = configuration.serverTLSContextGeneration();
        ServerTlsSettings settings = ServerTlsSettings.of(configuration);
        String subjectAlternativeNames = subjectAlternativeNameSignature(configuration, settings);
        new CertificateConfigurationValidator(configuration, mockServerLogger).validate();
        if (generateCertificate) {
            keyAndCertificateFactory.buildAndSavePrivateKeyAndX509Certificate();
        }
        QuicSslContextBuilder builder = QuicSslContextBuilder
            .forServer(keyAndCertificateFactory.privateKey(), null, keyAndCertificateFactory.certificateChain().toArray(new X509Certificate[0]))
            .applicationProtocols(Http3.supportedApplicationProtocols());
        boolean mutualAuthenticationRequired = Boolean.TRUE.equals(settings.tlsMutualAuthenticationRequired());
        // as NettySslContextFactory: OPTIONAL asks for a client certificate without requiring one
        builder.clientAuth(mutualAuthenticationRequired ? ClientAuth.REQUIRE : ClientAuth.OPTIONAL);
        if (isNotBlank(settings.tlsMutualAuthenticationCertificateChain()) || mutualAuthenticationRequired) {
            builder.trustManager(DataPlaneMutualTlsTrust.clientCertificateTrust(
                settings.tlsMutualAuthenticationCertificateChain(),
                keyAndCertificateFactory.certificateAuthorityX509Certificate(),
                Boolean.TRUE.equals(configuration.tlsMutualAuthenticationAllowBundledCa()),
                mockServerLogger
            ));
        } else {
            builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
        }
        QuicSslContext context = builder.build();
        // after the build, for the certificate paths a generated leaf is saved to
        ServerTlsSettings afterBuild = ServerTlsSettings.of(configuration);
        fixedCertificateWatch.record(afterBuild.x509CertificatePath(), afterBuild.privateKeyPath(), keyAndCertificateFactory);
        return new Built(context, generation, quicServerContextInputsSignature(settings, afterBuild), subjectAlternativeNames);
    }

    private static final class Built {
        private final QuicSslContext context;
        private final long generation;
        private final String inputs;
        private final String subjectAlternativeNames;

        private Built(QuicSslContext context, long generation, String inputs, String subjectAlternativeNames) {
            this.context = context;
            this.generation = generation;
            this.inputs = inputs;
            this.subjectAlternativeNames = subjectAlternativeNames;
        }

        private Built at(long generation) {
            return new Built(context, generation, inputs, subjectAlternativeNames);
        }
    }
}
