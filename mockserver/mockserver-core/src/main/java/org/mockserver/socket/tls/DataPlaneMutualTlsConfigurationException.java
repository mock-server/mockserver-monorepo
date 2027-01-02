package org.mockserver.socket.tls;

import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.validator.SchemaProblem;

/**
 * Data-plane mTLS ({@code tlsMutualAuthenticationRequired}, or a {@code tlsMutualAuthenticationCertificateChain}) would
 * trust client certificates signed by the CA bundled with MockServer, whose private key is published in the jar. MockServer
 * refuses to start, {@code PUT /mockserver/configuration} answers {@code 400}, and the TLS context is not rebuilt, with
 * the message, which names the fix.
 */
public class DataPlaneMutualTlsConfigurationException extends MockServerErrorException {

    static final String MESSAGE = "tlsMutualAuthenticationRequired is enabled while MockServer's CA certificate is the default CA bundled with MockServer,"
        + " whose private key is published in the MockServer jar, so anyone could create a client certificate MockServer accepts:"
        + " configure your own CA with certificateAuthorityCertificate and certificateAuthorityPrivateKey,"
        + " or set dynamicallyCreateCertificateAuthorityCertificate=true,"
        + " or set tlsMutualAuthenticationCertificateChain to the CA chain that signs your client certificates;"
        + " for a throwaway local test only, tlsMutualAuthenticationAllowBundledCa=true restores the old behaviour";

    static final String BUNDLED_CA_IN_CHAIN_MESSAGE = "tlsMutualAuthenticationCertificateChain contains the default CA bundled with MockServer,"
        + " whose private key is published in the MockServer jar, so anyone could create a client certificate MockServer accepts:"
        + " remove it from tlsMutualAuthenticationCertificateChain and use the CA chain that signs your client certificates,"
        + " configure your own CA with certificateAuthorityCertificate and certificateAuthorityPrivateKey,"
        + " or set dynamicallyCreateCertificateAuthorityCertificate=true;"
        + " for a throwaway local test only, tlsMutualAuthenticationAllowBundledCa=true restores the old behaviour";

    // the message, read at startup, is too long for one line of a response, so the response splits it into problem and fix
    private DataPlaneMutualTlsConfigurationException(String message, String setting, String problem, String fix) {
        super(message, MockServerError.error(ErrorKind.INVALID_SETTING, "invalid configuration")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, problem).location("$." + setting).pointer("/" + setting).build())
            .fix(fix)
            .build(), ErrorForm.TEXT);
    }

    static DataPlaneMutualTlsConfigurationException bundledCertificateAuthorityIsMockServerCa() {
        return new DataPlaneMutualTlsConfigurationException(MESSAGE, "tlsMutualAuthenticationRequired",
            "is enabled while MockServer's CA certificate is the default CA bundled with MockServer, whose private key is published,"
                + " so anyone could create a client certificate MockServer accepts",
            "configure your own CA with certificateAuthorityCertificate and certificateAuthorityPrivateKey,"
                + " or set dynamicallyCreateCertificateAuthorityCertificate=true,"
                + " or set tlsMutualAuthenticationCertificateChain to the CA chain that signs your client certificates;"
                + " for a throwaway local test only, set tlsMutualAuthenticationAllowBundledCa=true");
    }

    static DataPlaneMutualTlsConfigurationException bundledCertificateAuthorityInChain() {
        return new DataPlaneMutualTlsConfigurationException(BUNDLED_CA_IN_CHAIN_MESSAGE, "tlsMutualAuthenticationCertificateChain",
            "contains the default CA bundled with MockServer, whose private key is published,"
                + " so anyone could create a client certificate MockServer accepts",
            "remove it and use the CA chain that signs your client certificates,"
                + " configure your own CA with certificateAuthorityCertificate and certificateAuthorityPrivateKey,"
                + " or set dynamicallyCreateCertificateAuthorityCertificate=true;"
                + " for a throwaway local test only, set tlsMutualAuthenticationAllowBundledCa=true");
    }
}
