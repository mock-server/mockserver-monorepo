package org.mockserver.netty.integration.tls.inbound;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.integration.ClientAndServer;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * Over real TLS handshakes, each new SNI host name gets a certificate naming only that host, before and after
 * the {@code maxPerHostCertificates} limit drops the least recently used one, while a configured name keeps the
 * shared certificate, and every one of those certificates is issued for the same key pair.
 */
public class SniLeafKeyPairReuseIntegrationTest {

    private static final int GENERAL_NAME_DNS = 2;
    private static final int MAX_PER_HOST_CERTIFICATES = 5;
    private static final String CONFIGURED_HOST = "configured.key-reuse.example";

    private static ClientAndServer mockServer;

    @BeforeClass
    public static void startServer() {
        mockServer = ClientAndServer.startClientAndServer(configuration()
            .maxPerHostCertificates(MAX_PER_HOST_CERTIFICATES)
            .sslSubjectAlternativeNameDomains("localhost", CONFIGURED_HOST));
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    @Test
    public void shouldServeEveryNewSniHostWithTheSameKeyPairPastTheLimit() throws Exception {
        Set<PublicKey> servedKeys = new HashSet<>();
        String firstHost = "host-0.key-reuse.example";
        X509Certificate firstServed = servedLeafCertificate(firstHost);

        for (int i = 0; i < 2 * MAX_PER_HOST_CERTIFICATES; i++) {
            String host = "host-" + i + ".key-reuse.example";
            X509Certificate served = servedLeafCertificate(host);

            assertThat("certificate served to " + host, dnsNames(served), is(Collections.singleton(host)));
            servedKeys.add(served.getPublicKey());
        }
        X509Certificate shared = servedLeafCertificate(CONFIGURED_HOST);
        assertThat(dnsNames(shared), hasItem(CONFIGURED_HOST));
        assertThat(dnsNames(shared), not(hasItem(firstHost)));
        servedKeys.add(shared.getPublicKey());

        X509Certificate firstServedAgain = servedLeafCertificate(firstHost);
        assertThat("the least recently used host was dropped and is issued again", firstServedAgain.getSerialNumber(), is(not(firstServed.getSerialNumber())));
        assertThat(dnsNames(firstServedAgain), is(Collections.singleton(firstHost)));
        servedKeys.add(firstServedAgain.getPublicKey());
        assertThat("distinct key pairs across the served certificates", servedKeys.size(), is(1));
    }

    private static X509Certificate servedLeafCertificate(String sniHost) throws Exception {
        // connect by IP so JSSE adds no implicit SNI, then set the chosen SNI host explicitly
        try (SSLSocket socket = (SSLSocket) trustAllSslContext().getSocketFactory().createSocket("127.0.0.1", mockServer.getPort())) {
            socket.setSoTimeout(30_000);
            SSLParameters sslParameters = socket.getSSLParameters();
            sslParameters.setServerNames(Collections.singletonList(new SNIHostName(sniHost)));
            socket.setSSLParameters(sslParameters);
            socket.startHandshake();
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
    }

    private static Set<String> dnsNames(X509Certificate certificate) throws Exception {
        Set<String> dnsNames = new HashSet<>();
        if (certificate.getSubjectAlternativeNames() != null) {
            for (List<?> subjectAlternativeName : certificate.getSubjectAlternativeNames()) {
                if (Integer.valueOf(GENERAL_NAME_DNS).equals(subjectAlternativeName.get(0))) {
                    dnsNames.add((String) subjectAlternativeName.get(1));
                }
            }
        }
        return dnsNames;
    }

    private static SSLContext trustAllSslContext() throws Exception {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{new X509TrustManager() {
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
        return sslContext;
    }
}
