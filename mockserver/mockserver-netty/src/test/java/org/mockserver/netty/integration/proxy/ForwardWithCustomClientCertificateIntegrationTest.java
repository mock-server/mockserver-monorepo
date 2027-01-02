package org.mockserver.netty.integration.proxy;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.echo.http.EchoServer;
import org.mockserver.model.HttpForward;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpStatusCode;
import org.mockserver.netty.MockServer;
import org.mockserver.testing.integration.mock.AbstractMockingIntegrationTestBase;

import javax.net.ssl.SSLException;

import static org.mockserver.configuration.ConfigurationProperties.forwardProxyCertificateChain;
import static org.mockserver.configuration.ConfigurationProperties.forwardProxyPrivateKey;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpForward.forward;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpStatusCode.OK_200;
import static org.mockserver.socket.tls.PEMToFile.privateKeyFromPEMFile;
import static org.mockserver.socket.tls.PEMToFile.x509FromPEMFile;
import static org.mockserver.stop.Stop.stopQuietly;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.core.Is.is;

/**
 * @author jamesdbloom
 */
public class ForwardWithCustomClientCertificateIntegrationTest extends AbstractMockingIntegrationTestBase {

    private static MockServer mockServer;
    private static EchoServer trustNoneTLSEchoServer;
    private static EchoServer trustCustomTLSEchoServer;
    private static String originalForwardProxyPrivateKey;
    private static String originalForwardProxyCertificateChain;

    @BeforeClass
    public static void startServer() {
        // save original value
        originalForwardProxyPrivateKey = forwardProxyPrivateKey();
        originalForwardProxyCertificateChain = forwardProxyCertificateChain();

        forwardProxyPrivateKey("org/mockserver/netty/integration/tls/leaf-key-pkcs8.pem");
        forwardProxyCertificateChain("org/mockserver/netty/integration/tls/leaf-cert-chain.pem");

        mockServer = new MockServer();

        mockServerClient = new MockServerClient("localhost", mockServer.getLocalPort(), servletContext);
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServer);
        stopQuietly(mockServerClient);

        // set back to original value
        forwardProxyPrivateKey(originalForwardProxyPrivateKey);
        forwardProxyCertificateChain(originalForwardProxyCertificateChain);
    }

    @BeforeClass
    public static void startTrustEchoServers() throws SSLException {
        if (trustCustomTLSEchoServer == null) {
            trustCustomTLSEchoServer = new EchoServer(SslContextBuilder
                .forServer(
                    privateKeyFromPEMFile("org/mockserver/netty/integration/tls/leaf-key-pkcs8.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/leaf-cert.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/ca.pem")
                )
                .trustManager(
                    x509FromPEMFile("org/mockserver/netty/integration/tls/leaf-cert.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/ca.pem")
                )
                .clientAuth(ClientAuth.REQUIRE)
                .build());
        }
        if (trustNoneTLSEchoServer == null) {
            trustNoneTLSEchoServer = new EchoServer(SslContextBuilder
                .forServer(
                    privateKeyFromPEMFile("org/mockserver/netty/integration/tls/separateca/leaf-key-pkcs8.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/separateca/leaf-cert.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/separateca/ca.pem")
                )
                .trustManager(
                    x509FromPEMFile("org/mockserver/netty/integration/tls/separateca/leaf-cert.pem"),
                    x509FromPEMFile("org/mockserver/netty/integration/tls/separateca/ca.pem")
                )
                .clientAuth(ClientAuth.REQUIRE)
                .build());
        }
    }

    @AfterClass
    public static void stopTrustEchoServers() {
        if (trustCustomTLSEchoServer != null) {
            trustCustomTLSEchoServer.stop();
        }
        if (trustNoneTLSEchoServer != null) {
            trustNoneTLSEchoServer.stop();
        }
    }

    @Override
    public int getServerPort() {
        return mockServer.getLocalPort();
    }

    @Test
    public void shouldForwardWithCustomClientAuthenticationCertificate() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("trustNone"))
            )
            .forward(
                forward()
                    .withHost("127.0.0.1")
                    .withPort(trustNoneTLSEchoServer.getPort())
                    .withScheme(HttpForward.Scheme.HTTPS)
            );

        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("trustCustom"))
            )
            .forward(
                forward()
                    .withHost("127.0.0.1")
                    .withPort(trustCustomTLSEchoServer.getPort())
                    .withScheme(HttpForward.Scheme.HTTPS)
            );

        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("echo"))
            )
            .forward(
                forward()
                    .withHost("127.0.0.1")
                    .withPort(secureEchoServer.getPort())
                    .withScheme(HttpForward.Scheme.HTTPS)
            );

        // then - invalid certificate returns 502, saying why, because TLS handshake fails during forwarding
        HttpResponse untrusted = makeRequest(
            request()
                .withSecure(true)
                .withPath(calculatePath("trustNone"))
                .withMethod("POST")
                .withHeaders(
                    header("Host", "127.0.0.1:" + trustNoneTLSEchoServer.getPort()),
                    header("x-test", "test_headers_and_body")
                )
                .withBody("an_example_body_http"),
            getHeadersToRemove()
        );
        assertThat(untrusted.getStatusCode(), is(HttpStatusCode.BAD_GATEWAY_502.code()));
        assertThat(untrusted.getReasonPhrase(), is(HttpStatusCode.BAD_GATEWAY_502.reasonPhrase()));
        assertThat(untrusted.getBodyAsString(), containsString(" matched, but its forward failed: TLS with the upstream failed\n"));

        // then - trusted certificate returns response
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("trustCustom"))
                    .withMethod("POST")
                    .withHeaders(
                        header("Host", "127.0.0.1:" + secureEchoServer.getPort()),
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-test", "test_headers_and_body")
                )
                .withBody("an_example_body_http")));

        // then - valid certificate returns response
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("Host", "127.0.0.1:" + secureEchoServer.getPort()),
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-test", "test_headers_and_body")
                )
                .withBody("an_example_body_http")));
    }

}
