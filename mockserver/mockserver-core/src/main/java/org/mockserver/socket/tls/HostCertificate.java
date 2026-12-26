package org.mockserver.socket.tls;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;

/**
 * A server certificate issued for one host name, with its private key and chain, as returned by
 * {@link KeyAndCertificateFactory#hostCertificate(String)}.
 */
public final class HostCertificate {

    private final PrivateKey privateKey;
    private final List<X509Certificate> certificateChain;
    private final long renewAtMillis;

    /**
     * @param privateKey       the private key the leaf certificate was issued for
     * @param certificateChain the leaf certificate first, then its issuers
     */
    public HostCertificate(PrivateKey privateKey, List<X509Certificate> certificateChain) {
        if (privateKey == null || certificateChain == null || certificateChain.isEmpty()) {
            throw new IllegalArgumentException("a host certificate needs a private key and at least a leaf certificate");
        }
        this.privateKey = privateKey;
        this.certificateChain = Collections.unmodifiableList(certificateChain);
        // computed once: the renewal check runs on every handshake, and a certificate may re-parse its dates on each read
        X509Certificate leaf = certificateChain.get(0);
        long notBefore = leaf.getNotBefore().getTime();
        long notAfter = leaf.getNotAfter().getTime();
        this.renewAtMillis = notBefore + (long) ((notAfter - notBefore) * KeyAndCertificateFactory.RENEWAL_ELAPSED_FRACTION);
    }

    public PrivateKey privateKey() {
        return privateKey;
    }

    public List<X509Certificate> certificateChain() {
        return certificateChain;
    }

    public X509Certificate leafCertificate() {
        return certificateChain.get(0);
    }

    /**
     * @return the instant, in epoch milliseconds, from which this certificate should be issued again
     */
    public long renewAtMillis() {
        return renewAtMillis;
    }
}
