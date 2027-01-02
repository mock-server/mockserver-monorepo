package org.mockserver.socket.tls;

/**
 * A configured certificate or private key that cannot be used: a file missing from a pair, one that is not PEM, a key
 * that does not match its certificate, or a certificate outside its validity period. The message names the file and
 * how to fix it.
 */
public class CertificateConfigurationException extends RuntimeException {

    public CertificateConfigurationException(String message) {
        super(message);
    }

    public CertificateConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
