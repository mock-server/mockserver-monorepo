package org.mockserver.netty.integration.tls.inbound;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.integration.ClientAndServer;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * Verifies SNI-driven per-host server-certificate selection at the level of a real TLS handshake:
 * connecting with a chosen {@link SNIHostName} causes MockServer to present a leaf certificate whose
 * only Subject Alternative Name is that host name, a second, distinct SNI host on the same running server
 * gets its own certificate, a client that sends no SNI gets the shared certificate, and a CONNECT tunnel
 * to a named host gets a certificate for that host.
 * <p>
 * The chosen SNI host names are deliberately NOT default SANs (the default is only {@code localhost}) so
 * the assertion proves SNI selection rather than a static default SAN.
 *
 * @author jamesdbloom
 */
public class SniServerCertificateSelectionIntegrationTest {

    private static final int GENERAL_NAME_DNS = 2;
    private static final int GENERAL_NAME_IP = 7;
    private static final String FIRST_SNI_HOST = "sni-selected-host-one.example";
    private static final String SECOND_SNI_HOST = "sni-selected-host-two.example";

    private static ClientAndServer mockServer;

    @BeforeClass
    public static void startServer() {
        // default configuration: dynamic certificate generation with preventCertificateDynamicUpdate=false,
        // so each SNI host is served its own certificate
        mockServer = ClientAndServer.startClientAndServer();
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
    }

    @Test
    public void shouldPresentEachSniHostACertificateNamingOnlyThatHost() throws Exception {
        // when — a real TLS connection is opened presenting the first chosen SNI host
        Set<String> firstServedDnsSans = dnsSubjectAlternativeNamesOfServedCertificate(FIRST_SNI_HOST);

        // then — the served certificate names that (non-default) host and nothing else
        assertThat("served certificate SANs for the first SNI host", firstServedDnsSans, is(Collections.singleton(FIRST_SNI_HOST)));

        // when — a second, distinct SNI host is presented on the same running server
        Set<String> secondServedDnsSans = dnsSubjectAlternativeNamesOfServedCertificate(SECOND_SNI_HOST);

        // then — it gets its own certificate, naming only itself
        assertThat("served certificate SANs for the second SNI host", secondServedDnsSans, is(Collections.singleton(SECOND_SNI_HOST)));
    }

    @Test
    public void shouldPresentTheSharedCertificateToAClientThatSendsNoSni() throws Exception {
        dnsSubjectAlternativeNamesOfServedCertificate(FIRST_SNI_HOST);

        Set<String> servedDnsSans = dnsNames(servedLeafCertificate(null));

        assertThat(servedDnsSans, hasItem("localhost"));
        assertThat(servedDnsSans, not(hasItem(FIRST_SNI_HOST)));
    }

    @Test
    public void shouldPresentOneCertificateToConcurrentFirstHandshakesForTheSameNewHost() throws Exception {
        int handshakes = 8;
        ExecutorService executor = Executors.newFixedThreadPool(handshakes);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<X509Certificate>> served = new java.util.ArrayList<>();
            for (int i = 0; i < handshakes; i++) {
                served.add(executor.submit(() -> {
                    start.await();
                    return servedLeafCertificate("same-new-host.sni.example");
                }));
            }
            start.countDown();
            Set<java.math.BigInteger> serials = new HashSet<>();
            for (Future<X509Certificate> certificate : served) {
                serials.add(certificate.get(60, TimeUnit.SECONDS).getSerialNumber());
            }
            assertThat("certificates issued for one new host", serials.size(), is(1));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldPresentTheTargetOfAConnectTunnelACertificateNamingOnlyThatHost() throws Exception {
        String target = "connect-target.sni.example";
        try (Socket socket = new Socket("127.0.0.1", mockServer.getPort())) {
            socket.setSoTimeout(30_000);
            OutputStream output = socket.getOutputStream();
            output.write(("CONNECT " + target + ":443 HTTP/1.1\r\nHost: " + target + ":443\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String statusLine = readConnectResponseHeaders(socket.getInputStream());
            assertThat(statusLine, org.hamcrest.Matchers.startsWith("HTTP/1.1 200"));

            try (SSLSocket tunnelled = (SSLSocket) trustAllSslContext().getSocketFactory().createSocket(socket, target, 443, false)) {
                tunnelled.startHandshake();
                X509Certificate served = (X509Certificate) tunnelled.getSession().getPeerCertificates()[0];
                assertThat(dnsNames(served), is(Collections.singleton(target)));
            }
        }
        assertThat("the shared certificate is not given the tunnel's target", dnsNames(servedLeafCertificate(null)), not(hasItem(target)));
    }

    @Test
    public void shouldPresentTheSharedCertificateToAConnectTunnelToAnIpv6Address() throws Exception {
        String target = "2001:db8::1";
        ClientAndServer ipv6Server = ClientAndServer.startClientAndServer(configuration().sslSubjectAlternativeNameIps("127.0.0.1", target));
        try (Socket socket = new Socket("127.0.0.1", ipv6Server.getPort())) {
            socket.setSoTimeout(30_000);
            OutputStream output = socket.getOutputStream();
            output.write(("CONNECT [" + target + "]:443 HTTP/1.1\r\nHost: [" + target + "]:443\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String statusLine = readConnectResponseHeaders(socket.getInputStream());
            assertThat(statusLine, org.hamcrest.Matchers.startsWith("HTTP/1.1 200"));

            try (SSLSocket tunnelled = (SSLSocket) trustAllSslContext().getSocketFactory().createSocket(socket, target, 443, false)) {
                tunnelled.startHandshake();
                X509Certificate served = (X509Certificate) tunnelled.getSession().getPeerCertificates()[0];
                assertThat("the shared certificate", dnsNames(served), hasItem("localhost"));
                assertThat(ipAddresses(served), hasItem(InetAddress.getByName(target)));
            }
        } finally {
            stopQuietly(ipv6Server);
        }
    }

    private static Set<InetAddress> ipAddresses(X509Certificate certificate) throws Exception {
        Set<InetAddress> addresses = new HashSet<>();
        Collection<List<?>> subjectAlternativeNames = certificate.getSubjectAlternativeNames();
        if (subjectAlternativeNames != null) {
            for (List<?> subjectAlternativeName : subjectAlternativeNames) {
                if (Integer.valueOf(GENERAL_NAME_IP).equals(subjectAlternativeName.get(0))) {
                    addresses.add(InetAddress.getByName((String) subjectAlternativeName.get(1)));
                }
            }
        }
        return addresses;
    }

    private static String readConnectResponseHeaders(InputStream input) throws Exception {
        StringBuilder headers = new StringBuilder();
        while (!headers.toString().endsWith("\r\n\r\n")) {
            int read = input.read();
            if (read < 0) {
                break;
            }
            headers.append((char) read);
        }
        return headers.toString();
    }

    @Test
    public void shouldNotContainSniHostThatWasNeverPresented() throws Exception {
        // when — a connection presents only the first SNI host
        Set<String> servedDnsSans = dnsSubjectAlternativeNamesOfServedCertificate(FIRST_SNI_HOST);

        // then — the served certificate must not contain a host that was never presented via SNI
        assertThat("served certificate SANs must not contain a never-presented host", servedDnsSans, not(hasItem("never-presented-host.example")));
    }

    @Test
    public void shouldPresentEveryConcurrentFirstHandshakeACertificateContainingItsOwnSniHost() throws Exception {
        int hostsPerRound = 8;
        ExecutorService executor = Executors.newFixedThreadPool(hostsPerRound);
        try {
            for (int round = 0; round < 4; round++) {
                CountDownLatch start = new CountDownLatch(1);
                Map<String, Future<Set<String>>> served = new LinkedHashMap<>();
                for (int i = 0; i < hostsPerRound; i++) {
                    String host = "concurrent-" + round + "-" + i + ".sni.example";
                    served.put(host, executor.submit(() -> {
                        start.await();
                        return dnsSubjectAlternativeNamesOfServedCertificate(host);
                    }));
                }
                start.countDown();
                for (Map.Entry<String, Future<Set<String>>> entry : served.entrySet()) {
                    assertThat("certificate served to " + entry.getKey(), entry.getValue().get(60, TimeUnit.SECONDS), is(Collections.singleton(entry.getKey())));
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void shouldKeepServingTheSameCertificateToRepeatHandshakesForAKnownHost() throws Exception {
        X509Certificate first = servedLeafCertificate(FIRST_SNI_HOST);
        for (int i = 0; i < 5; i++) {
            X509Certificate repeat = servedLeafCertificate(FIRST_SNI_HOST);
            assertThat(dnsNames(repeat), is(Collections.singleton(FIRST_SNI_HOST)));
            assertThat("no regeneration for a cached host", repeat.getSerialNumber(), is(first.getSerialNumber()));
        }
    }

    /**
     * Opens a real TLS connection to the running MockServer secure port presenting the given SNI host,
     * completes the handshake, and returns the dNSName Subject Alternative Names of the served peer
     * (leaf) certificate.
     */
    private Set<String> dnsSubjectAlternativeNamesOfServedCertificate(String sniHost) throws Exception {
        return dnsNames(servedLeafCertificate(sniHost));
    }

    private X509Certificate servedLeafCertificate(String sniHost) throws Exception {
        SSLSocketFactory socketFactory = trustAllSslContext().getSocketFactory();
        // connect by IP so JSSE adds no implicit SNI, then set the chosen SNI host explicitly
        try (SSLSocket socket = (SSLSocket) socketFactory.createSocket("127.0.0.1", mockServer.getPort())) {
            socket.setSoTimeout(30_000);
            if (sniHost != null) {
                SSLParameters sslParameters = socket.getSSLParameters();
                List<SNIServerName> serverNames = Collections.singletonList(new SNIHostName(sniHost));
                sslParameters.setServerNames(serverNames);
                socket.setSSLParameters(sslParameters);
            }

            socket.startHandshake();

            SSLSession session = socket.getSession();
            Certificate[] peerCertificates = session.getPeerCertificates();
            return (X509Certificate) peerCertificates[0];
        }
    }

    private static Set<String> dnsNames(X509Certificate certificate) throws Exception {
        Set<String> dnsNames = new HashSet<>();
        Collection<List<?>> subjectAlternativeNames = certificate.getSubjectAlternativeNames();
        if (subjectAlternativeNames != null) {
            for (List<?> subjectAlternativeName : subjectAlternativeNames) {
                Integer type = (Integer) subjectAlternativeName.get(0);
                if (type == GENERAL_NAME_DNS) {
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
