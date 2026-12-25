package org.mockserver.netty.http3;

import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http3.DefaultHttp3Headers;
import io.netty.handler.codec.http3.Http3Headers;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;
import org.mockserver.socket.tls.PEMToFile;
import org.mockserver.test.TestCertificates;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.configuration.ConfigurationProperties.DEFAULT_CERTIFICATE_AUTHORITY_PRIVATE_KEY;
import static org.mockserver.configuration.ConfigurationProperties.DEFAULT_CERTIFICATE_AUTHORITY_X509_CERTIFICATE;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.http3.Http3TestServer.startWithHttp3;

/**
 * A server TLS change made at runtime applies to new HTTP/3 connections as it does to new TCP ones: mutual TLS turned
 * on or off, and a new Subject Alternative Name. Needs the QUIC native library.
 */
@SuppressWarnings("deprecation") // NioEventLoopGroup deprecation in Netty 4.2
public class Http3RuntimeTlsChangeIntegrationTest {

    private static final String CLIENT_CA = "org/mockserver/netty/integration/tls/ca.pem";
    private static final String CLIENT_CA_KEY = "org/mockserver/netty/integration/tls/ca-key-pkcs8.pem";
    private static final long REFUSED_WAIT_MILLIS = 5_000;

    private MockServer mockServer;
    private MockServerClient mockServerClient;
    private NioEventLoopGroup clientGroup;

    @Before
    public void startServer() {
        Assume.assumeTrue("native QUIC transport not available on this platform -- skipping HTTP/3 test", Http3Server.isQuicAvailable());
        mockServer = startWithHttp3(configuration()
            .logLevel("WARN")
            .http3MaxIdleTimeout(30000L)
            .attemptToProxyIfNoMatchingExpectation(false)
            .tlsMutualAuthenticationAllowBundledCa(false)
            .dynamicallyCreateCertificateAuthorityCertificate(false)
            .certificateAuthorityCertificate(DEFAULT_CERTIFICATE_AUTHORITY_X509_CERTIFICATE)
            .certificateAuthorityPrivateKey(DEFAULT_CERTIFICATE_AUTHORITY_PRIVATE_KEY));
        mockServerClient = new MockServerClient("127.0.0.1", mockServer.getLocalPort());
        mockServerClient.when(request().withPath("/runtime-tls")).respond(response("ok"));
        clientGroup = new NioEventLoopGroup(1);
    }

    @After
    public void stopServer() {
        if (mockServer != null) {
            mockServer.stop();
        }
        if (clientGroup != null) {
            clientGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void shouldRequireAClientCertificateOnNewHttp3ConnectionsOnceMutualTlsIsTurnedOnAtRuntime() throws Exception {
        TestCertificates.Issued trusted = clientCertificateIssuedByTheClientCa();
        TestCertificates.Issued untrusted = TestCertificates.clientCertificate("untrusted", TestCertificates.certificateAuthority("another CA"));
        assertThat("before: HTTP/3 without a client certificate", http3Status(null), is("200"));
        assertThat("before: TCP without a client certificate", tcpStatus(null), is("200"));

        mockServerClient.updateConfiguration("{\"tlsMutualAuthenticationRequired\": true, \"tlsMutualAuthenticationCertificateChain\": \"" + CLIENT_CA + "\"}");

        assertThat("HTTP/3 without a client certificate", http3Status(null), is("refused"));
        assertThat("TCP without a client certificate", tcpStatus(null), is("refused"));
        assertThat("HTTP/3 with an untrusted client certificate", http3Status(untrusted), is("refused"));
        assertThat("TCP with an untrusted client certificate", tcpStatus(untrusted), is("refused"));
        assertThat("HTTP/3 with a trusted client certificate", http3Status(trusted), is("200"));
        assertThat("TCP with a trusted client certificate", tcpStatus(trusted), is("200"));
        // the rebuild is done now, so these are refused by the mTLS context itself, not while it is rebuilt
        assertThat("rebuilt: HTTP/3 without a client certificate", http3Status(null), is("refused"));
        assertThat("rebuilt: HTTP/3 with an untrusted client certificate", http3Status(untrusted), is("refused"));

        mockServerClient.updateConfiguration("{\"tlsMutualAuthenticationRequired\": false}");

        assertThat("after: HTTP/3 without a client certificate", http3Status(null), is("200"));
        assertThat("after: TCP without a client certificate", tcpStatus(null), is("200"));
    }

    @Test
    public void shouldServeANewSubjectAlternativeNameOnNewHttp3Connections() throws Exception {
        String domain = "runtime-san.mockserver.example";
        assertThat(http3ServerCertificateDomains().contains(domain), is(false));

        mockServerClient.updateConfiguration("{\"sslSubjectAlternativeNameDomains\": [\"localhost\", \"" + domain + "\"]}");

        // the certificate is regenerated off the event loop, so a connection made meanwhile can get the old one
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(20);
        List<String> domains = http3ServerCertificateDomains();
        while (!domains.contains(domain) && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
            domains = http3ServerCertificateDomains();
        }
        assertThat(domains, hasItem(domain));
    }

    private static TestCertificates.Issued clientCertificateIssuedByTheClientCa() throws Exception {
        return TestCertificates.clientCertificate("trusted", TestCertificates.issuer(
            PEMToFile.x509FromPEMFile(CLIENT_CA),
            PEMToFile.privateKeyFromPEMFile(CLIENT_CA_KEY)
        ));
    }

    /**
     * @return the response status, or "refused" when the connection's handshake fails
     */
    private String http3Status(TestCertificates.Issued clientCertificate) throws Exception {
        InetSocketAddress server = new InetSocketAddress("127.0.0.1", mockServer.getHttp3Port());
        Http3TestClient client;
        try {
            client = clientCertificate == null
                ? Http3TestClient.open(clientGroup, server, REFUSED_WAIT_MILLIS)
                : Http3TestClient.open(clientGroup, server, REFUSED_WAIT_MILLIS, clientCertificate.keyPair.getPrivate(), clientCertificate.certificate);
        } catch (Exception handshakeFailed) {
            return "refused";
        }
        try (client) {
            Http3Headers headers = new DefaultHttp3Headers().method("GET").path("/runtime-tls").scheme("https").authority("127.0.0.1:" + mockServer.getHttp3Port());
            return String.valueOf(client.send(headers).status());
        } catch (Exception handshakeFailed) {
            // TLS 1.3 reports a refused client certificate after the client's side of the handshake is done
            return "refused";
        }
    }

    private List<String> http3ServerCertificateDomains() throws Exception {
        try (Http3TestClient client = Http3TestClient.open(clientGroup, mockServer)) {
            X509Certificate leaf = (X509Certificate) client.quicChannel().sslEngine().getSession().getPeerCertificates()[0];
            Collection<List<?>> names = leaf.getSubjectAlternativeNames();
            return names == null ? List.of() : names.stream().map(name -> String.valueOf(name.get(1))).collect(java.util.stream.Collectors.toList());
        }
    }

    private String tcpStatus(TestCertificates.Issued clientCertificate) throws Exception {
        KeyManager[] keyManagers = null;
        if (clientCertificate != null) {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            keyStore.setKeyEntry("client", clientCertificate.keyPair.getPrivate(), new char[0], new Certificate[]{clientCertificate.certificate});
            KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagerFactory.init(keyStore, new char[0]);
            keyManagers = keyManagerFactory.getKeyManagers();
        }
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagers, io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE.getTrustManagers(), null);
        try (SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", mockServer.getLocalPort())) {
            socket.setSoTimeout((int) REFUSED_WAIT_MILLIS);
            OutputStream out = socket.getOutputStream();
            out.write("GET /runtime-tls HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            return statusLine != null && statusLine.startsWith("HTTP/1.1 ") ? statusLine.substring(9, 12) : "refused";
        } catch (IOException handshakeFailed) {
            return "refused";
        }
    }
}
