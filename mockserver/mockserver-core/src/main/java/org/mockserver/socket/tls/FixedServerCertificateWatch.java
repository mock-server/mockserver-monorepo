package org.mockserver.socket.tls;

import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.slf4j.event.Level;

import java.io.File;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.function.LongSupplier;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * A throttled re-check of a user-supplied FIXED server certificate ({@code x509CertificatePath} and
 * {@code privateKeyPath}), for a server context that caches the certificate it was built with. The caller passes
 * the paths, read from its own snapshot of the server TLS settings.
 * <p>
 * Self-generated leaves renew through {@link KeyAndCertificateFactory#certificateNeedsRenewal()}. A fixed
 * certificate is validated once per build and then pinned, so without this check a long-running server would keep
 * serving one that expired, or ignore a replacement file, until a configuration change forced a rebuild. The check
 * runs at most once per {@link #RECHECK_INTERVAL_MS} and only stats the file, never parsing it: a change in mtime or
 * length asks for a rebuild, which re-runs {@link CertificateConfigurationValidator}, and an unchanged certificate
 * past its {@code notAfter} is reported with a single WARN.
 */
public final class FixedServerCertificateWatch {

    static final long RECHECK_INTERVAL_MS = 60_000L;

    private final LongSupplier clock;
    private volatile long lastModified = -1L;
    private volatile long length = -1L;
    private volatile long notAfterEpochMs = -1L;
    private volatile long lastCheckMs = 0L;
    private volatile boolean expiryWarned;

    /**
     * @param clock the time source for the throttle and the expiry check; never used for issuance
     */
    public FixedServerCertificateWatch(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * @return true when a fixed certificate is configured and the throttle interval has passed, so the next
     * {@link #changedOnDisk} call will touch the filesystem
     */
    public boolean recheckDue(String x509CertificatePath, String privateKeyPath) {
        return isNotBlank(x509CertificatePath)
            && isNotBlank(privateKeyPath)
            && clock.getAsLong() - lastCheckMs >= RECHECK_INTERVAL_MS;
    }

    /**
     * @return true when the fixed certificate has changed on disk (mtime or length) since {@link #record}, so the
     * caller should rebuild; never true for a self-generated certificate, and false until the interval has passed
     */
    public boolean changedOnDisk(String x509CertificatePath, String privateKeyPath, MockServerLogger mockServerLogger) {
        if (isBlank(x509CertificatePath) || isBlank(privateKeyPath)) {
            return false;
        }
        long now = clock.getAsLong();
        if (now - lastCheckMs < RECHECK_INTERVAL_MS) {
            return false;
        }
        lastCheckMs = now;
        File certificateFile = new File(x509CertificatePath);
        if (certificateFile.isFile()) {
            long currentLastModified = certificateFile.lastModified();
            long currentLength = certificateFile.length();
            if (lastModified != -1L && (currentLastModified != lastModified || currentLength != length)) {
                return true;
            }
        }
        // unchanged (or a classpath resource that cannot be statted): surface expiry of the served certificate
        if (notAfterEpochMs != -1L && now >= notAfterEpochMs && !expiryWarned) {
            expiryWarned = true;
            if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("the configured fixed server certificate at {} has expired (notAfter {}) but is still being served; MockServer does not renew user-supplied certificates — replace the file at x509CertificatePath (and privateKeyPath) with a valid certificate")
                        .setArguments(x509CertificatePath, new Date(notAfterEpochMs))
                );
            }
        }
        return false;
    }

    /**
     * Records the on-disk state and the served leaf's {@code notAfter} right after a successful build; a no-op
     * reset for a self-generated certificate.
     */
    public void record(String x509CertificatePath, String privateKeyPath, KeyAndCertificateFactory keyAndCertificateFactory) {
        if (isBlank(x509CertificatePath) || isBlank(privateKeyPath)) {
            lastModified = -1L;
            length = -1L;
            notAfterEpochMs = -1L;
            return;
        }
        expiryWarned = false;
        lastCheckMs = clock.getAsLong();
        File certificateFile = new File(x509CertificatePath);
        if (certificateFile.isFile()) {
            lastModified = certificateFile.lastModified();
            length = certificateFile.length();
        } else {
            lastModified = -1L;
            length = -1L;
        }
        try {
            X509Certificate leaf = keyAndCertificateFactory.x509Certificate();
            notAfterEpochMs = leaf != null && leaf.getNotAfter() != null ? leaf.getNotAfter().getTime() : -1L;
        } catch (RuntimeException ignore) {
            notAfterEpochMs = -1L;
        }
    }
}
