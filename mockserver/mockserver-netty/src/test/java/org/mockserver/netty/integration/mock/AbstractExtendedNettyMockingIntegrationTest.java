package org.mockserver.netty.integration.mock;

import com.google.common.collect.ImmutableMap;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.MatcherBuilder;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.model.*;
import org.mockserver.serialization.PortBindingSerializer;
import org.mockserver.socket.PortFactory;
import org.mockserver.streams.IOStreamUtils;
import org.mockserver.testing.integration.mock.AbstractExtendedSameJVMMockingIntegrationTest;
import org.mockserver.verify.VerificationTimes;

import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.netty.handler.codec.http.HttpHeaderNames.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.core.AnyOf.anyOf;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.matchers.Times.exactly;
import static org.mockserver.matchers.Times.once;
import static org.mockserver.model.BinaryBody.binary;
import static org.mockserver.model.ConnectionOptions.connectionOptions;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpClassCallback.callback;
import static org.mockserver.model.HttpError.error;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.notFoundResponse;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.HttpStatusCode.*;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.Parameter.schemaParam;
import static org.mockserver.model.PortBinding.portBinding;
import static org.mockserver.test.Retries.tryWaitForSuccess;
import static org.mockserver.testing.closurecallback.ViaWebSocket.viaWebSocket;
import static org.mockserver.testing.tls.SSLSocketFactory.sslSocketFactory;
import static org.junit.Assert.fail;

/**
 * @author jamesdbloom
 */
public abstract class AbstractExtendedNettyMockingIntegrationTest extends AbstractExtendedSameJVMMockingIntegrationTest {

    @Test
    public void shouldReturnResponseByMatchingUrlEncodedPath() throws UnsupportedEncodingException {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath(URLEncoder.encode("ab@c.de", StandardCharsets.UTF_8.name())))
            )
            .respond(
                response()
                    .withStatusCode(HttpStatusCode.ACCEPTED_202.code())
                    .withReasonPhrase(HttpStatusCode.ACCEPTED_202.reasonPhrase())
                    .withBody("some_body_response")
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withMethod("GET")
                    .withPath(calculatePath("ab%40c.de"))
                    .withQueryStringParameters(
                        param("queryStringParameterOneName", "queryStringParameterOneValue"),
                        param("queryStringParameterTwoName", "queryStringParameterTwoValue")
                    )
                    .withHeaders(header("headerNameRequest", "headerValueRequest"))
                    .withCookies(cookie("cookieNameRequest", "cookieValueRequest")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(HttpStatusCode.ACCEPTED_202.code())
                .withReasonPhrase(HttpStatusCode.ACCEPTED_202.reasonPhrase())
                .withBody("some_body_response")));
        // - in https
        assertThat(makeRequest(
                request()
                    .withMethod("GET")
                    .withSecure(true)
                    .withPath(calculatePath("ab%40c.de"))
                    .withQueryStringParameters(
                        param("queryStringParameterOneName", "queryStringParameterOneValue"),
                        param("queryStringParameterTwoName", "queryStringParameterTwoValue")
                    )
                    .withHeaders(header("headerNameRequest", "headerValueRequest"))
                    .withCookies(cookie("cookieNameRequest", "cookieValueRequest")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(HttpStatusCode.ACCEPTED_202.code())
                .withReasonPhrase(HttpStatusCode.ACCEPTED_202.reasonPhrase())
                .withBody("some_body_response")));
    }



    @Test
    public void shouldVerifyWithMultiplePathParameterExpectations() {
        // when
        mockServerClient
            .when(
                request()
                    .withMethod("GET")
                    .withPath("/three/{three}/four/{four}")
                    .withPathParameter("three", "yellow")
                    .withPathParameter("four", "red")
            )
            .respond(
                response()
            );
        mockServerClient
            .when(
                request()
                    .withMethod("GET")
                    .withPath("/one/{one}/two/{two}")
                    .withPathParameter("one", "blue")
                    .withPathParameter("two", "green")
            )
            .respond(
                response()
            );

        // then
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("/one/blue/two/green")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())));

        // and
        mockServerClient
            .verify(
                request()
                    .withPath("/one/{one}/two/{two}")
                    .withPathParameter("one", "blue")
                    .withPathParameter("two", "green")
            );

        AssertionError assertionError = assertThrows(AssertionError.class, () ->
            mockServerClient
                .verify(
                    request()
                        .withPath("/one/{one}/two/{two}")
                        .withPathParameter("one", "blue")
                        .withPathParameter("two", "green")
                        .withPathParameter("three", "blue")
                        .withPathParameter("four", "green")
                )
        );
        assertThat(assertionError.getMessage(), containsString("Request sequence not found"));

        assertionError = assertThrows(AssertionError.class, () ->
            mockServerClient
                .verify(
                    request()
                        .withPath("/one/{one}/two/{two}")
                        .withPathParameter("one", "red")
                        .withPathParameter("two", "green")
                )
        );
        assertThat(assertionError.getMessage(), containsString("Request sequence not found"));

        assertionError = assertThrows(AssertionError.class, () ->
            mockServerClient
                .verify(
                    request()
                        .withPath("/one/{one}/two/{two}")
                        .withPathParameter("one", "blue")
                        .withPathParameter("two", "yellow")
                )
        );
        assertThat(assertionError.getMessage(), containsString("Request sequence not found"));
    }

    @Test
    public void shouldRespondByObjectCallbackViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback")),
                    exactly(2)
                )
                .respond(
                    httpRequest -> {
                        HttpRequest expectation = request()
                            .withPath(calculatePath("object_callback"))
                            .withMethod("POST")
                            .withHeaders(
                                header("x-test", "test_headers_and_body")
                            )
                            .withBody("an_example_body_http");

                        assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                        assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("object_callback")));
                        if (httpRequest.isSecure()) {
                            assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                            assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                            assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                        }
                        if (new MatcherBuilder(configuration(), mock(MockServerLogger.class)).transformsToMatcher(expectation).matches(null, httpRequest)) {
                            return response()
                                .withStatusCode(ACCEPTED_202.code())
                                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                                .withHeaders(
                                    header("x-object-callback", "test_object_callback_header")
                                )
                                .withBody("an_object_callback_response");
                        } else {
                            return notFoundResponse();
                        }
                    }
                );

            // then
            // - in http
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("object_callback"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withHeaders(
                        header("x-object-callback", "test_object_callback_header")
                    )
                    .withBody("an_object_callback_response")));

            // - in https
            assertThat(makeRequest(
                    request()
                        .withSecure(true)
                        .withPath(calculatePath("object_callback"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withHeaders(
                        header("x-object-callback", "test_object_callback_header")
                    )
                    .withBody("an_object_callback_response")));
        });
    }

    @Test
    public void shouldRespondByObjectCallbackViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("object_callback")),
                exactly(2)
            )
            .respond(
                httpRequest -> {
                    HttpRequest expectation = request()
                        .withPath(calculatePath("object_callback"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http");

                    assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                    assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("object_callback")));
                    if (httpRequest.isSecure()) {
                        assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                        assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                        assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                    }
                    if (new MatcherBuilder(configuration(), mock(MockServerLogger.class)).transformsToMatcher(expectation).matches(null, httpRequest)) {
                        return response()
                            .withStatusCode(ACCEPTED_202.code())
                            .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                            .withHeaders(
                                header("x-object-callback", "test_object_callback_header")
                            )
                            .withBody("an_object_callback_response");
                    } else {
                        return notFoundResponse();
                    }
                }
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("object_callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-object-callback", "test_object_callback_header")
                )
                .withBody("an_object_callback_response")));

        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("object_callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-object-callback", "test_object_callback_header")
                )
                .withBody("an_object_callback_response")));
    }

    @Test
    public void shouldHandleLargeRequestBodyForResponseByObjectCallbackViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // given
            int requestBodySize = 5000;

            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback")),
                    exactly(2)
                )
                .respond(
                    httpRequest -> response()
                        .withStatusCode(200)
                        .withBody(json(ImmutableMap.of("requestBodyLength", httpRequest.getBodyAsString().length()), StandardCharsets.UTF_8))
                        .withConnectionOptions(connectionOptions().withCloseSocket(true))
                );

            // then
            CloseableHttpClient httpClient = HttpClientBuilder.create().build();
            HttpPost httpPost = new HttpPost("http://localhost:" + mockServerClient.getPort() + calculatePath("object_callback"));
            httpPost.setEntity(new StringEntity("{\"largeStringValue\":\"" + RandomStringUtils.randomAlphanumeric(requestBodySize) + "\"}", StandardCharsets.UTF_8));
            httpPost.setHeader(CONTENT_TYPE.toString(), "application/json");
            CloseableHttpResponse httpResponse = httpClient.execute(httpPost);

            assertThat(httpResponse.getStatusLine().getStatusCode(), equalTo(200));
            try (InputStreamReader isr = new InputStreamReader(httpResponse.getEntity().getContent()); BufferedReader br = new BufferedReader(isr)) {
                String responseBody = br.lines().collect(Collectors.joining("\n"));
                assertThat(responseBody, is("{" + NEW_LINE +
                                                "  \"requestBodyLength\" : " + (requestBodySize + ("{" + NEW_LINE +
                    "  \"largeStringValue\" : \"\"" + NEW_LINE +
                    "}").length()) + NEW_LINE +
                                                "}"));
            }
        });
    }

    @Test
    public void shouldHandleLargeRequestBodyForResponseByObjectCallbackViaLocalJVM() throws IOException {
        // given
        int requestBodySize = 5000;

        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("object_callback")),
                exactly(2)
            )
            .respond(
                httpRequest -> response()
                    .withStatusCode(200)
                    .withBody(json(ImmutableMap.of("requestBodyLength", httpRequest.getBodyAsString().length()), StandardCharsets.UTF_8))
                    .withConnectionOptions(connectionOptions().withCloseSocket(true))
            );

        // then
        CloseableHttpClient httpClient = HttpClientBuilder.create().build();
        HttpPost httpPost = new HttpPost("http://localhost:" + mockServerClient.getPort() + calculatePath("object_callback"));
        httpPost.setEntity(new StringEntity("{\"largeStringValue\":\"" + RandomStringUtils.randomAlphanumeric(requestBodySize) + "\"}", StandardCharsets.UTF_8));
        httpPost.setHeader(CONTENT_TYPE.toString(), "application/json");
        CloseableHttpResponse httpResponse = httpClient.execute(httpPost);

        assertThat(httpResponse.getStatusLine().getStatusCode(), equalTo(200));
        try (InputStreamReader isr = new InputStreamReader(httpResponse.getEntity().getContent()); BufferedReader br = new BufferedReader(isr)) {
            String responseBody = br.lines().collect(Collectors.joining("\n"));
            assertThat(responseBody, is("{\"requestBodyLength\":" + (requestBodySize + "{\"largeStringValue\":\"\"}".length()) + "}"));
        }
    }

    private int objectCallbackCounter = 0;

    @Test
    public void shouldRespondByMultipleParallelObjectCallbacksViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            objectCallbackCounter = 0;
            for (int i = 0; i < 25; i++) {
                mockServerClient
                    .when(
                        request()
                            .withPath(calculatePath("object_callback_" + objectCallbackCounter)),
                        once()
                    )
                    .respond(httpRequest -> {
                        MILLISECONDS.sleep(10);
                        return response()
                            .withStatusCode(ACCEPTED_202.code())
                            .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                            .withHeaders(
                                header("x-object-callback", "test_object_callback_header_" + objectCallbackCounter)
                            )
                            .withBody("an_object_callback_response_" + objectCallbackCounter);
                    });
                objectCallbackCounter++;
            }

            objectCallbackCounter = 0;

            // then
            for (int i = 0; i < 25; i++) {
                assertThat(makeRequest(
                        request()
                            .withPath(calculatePath("object_callback_" + objectCallbackCounter))
                            .withMethod("POST")
                            .withHeaders(
                                header("x-test", "test_headers_and_body")
                            )
                            .withBody("an_example_body_http"),
                        getHeadersToRemove()
                    ), is(response()
                        .withStatusCode(ACCEPTED_202.code())
                        .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                        .withHeaders(
                            header("x-object-callback", "test_object_callback_header_" + objectCallbackCounter)
                        )
                        .withBody("an_object_callback_response_" + objectCallbackCounter)));
                objectCallbackCounter++;
            }
        });
    }

    @Test
    public void shouldRespondByMultipleParallelObjectCallbacksViaLocalJVM() {
        // when
        objectCallbackCounter = 0;
        for (int i = 0; i < 25; i++) {
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback_" + objectCallbackCounter)),
                    once()
                )
                .respond(httpRequest -> {
                    MILLISECONDS.sleep(10);
                    return response()
                        .withStatusCode(ACCEPTED_202.code())
                        .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                        .withHeaders(
                            header("x-object-callback", "test_object_callback_header_" + objectCallbackCounter)
                        )
                        .withBody("an_object_callback_response_" + objectCallbackCounter);
                });
            objectCallbackCounter++;
        }

        objectCallbackCounter = 0;

        // then
        for (int i = 0; i < 25; i++) {
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("object_callback_" + objectCallbackCounter))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withHeaders(
                        header("x-object-callback", "test_object_callback_header_" + objectCallbackCounter)
                    )
                    .withBody("an_object_callback_response_" + objectCallbackCounter)));
            objectCallbackCounter++;
        }
    }

    @Test
    public void shouldRespondByObjectCallbackAndVerifyRequestsViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback")),
                    once()
                )
                .respond(
                    httpRequest -> response()
                        .withStatusCode(ACCEPTED_202.code())
                        .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                        .withBody("an_object_callback_response")
                );

            // then - return response
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("object_callback")),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withBody("an_object_callback_response")));

            // then - verify request
            mockServerClient
                .verify(
                    request()
                        .withPath(calculatePath("object_callback")),
                    VerificationTimes.once()
                );
            // then - verify no request
            mockServerClient
                .verify(
                    request()
                        .withPath(calculatePath("some_other_path")),
                    VerificationTimes.exactly(0)
                );
        });
    }

    @Test
    public void shouldRespondByObjectCallbackAndVerifyRequestsViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("object_callback")),
                once()
            )
            .respond(
                httpRequest -> response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withBody("an_object_callback_response")
            );

        // then - return response
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("object_callback")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withBody("an_object_callback_response")));

        // then - verify request
        mockServerClient
            .verify(
                request()
                    .withPath(calculatePath("object_callback")),
                VerificationTimes.once()
            );
        // then - verify no request
        mockServerClient
            .verify(
                request()
                    .withPath(calculatePath("some_other_path")),
                VerificationTimes.exactly(0)
            );
    }

    @Test
    public void shouldRespondByObjectCallbackForVeryLargeRequestAndResponsesViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            int bytes = 65536 * 10;
            char[] chars = new char[bytes];
            Arrays.fill(chars, 'a');
            final String veryLargeString = new String(chars);

            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback")),
                    once()
                )
                .respond(
                    httpRequest -> response()
                        .withBody(veryLargeString)
                );

            // then
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("object_callback"))
                        .withMethod("POST")
                        .withBody(veryLargeString),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withBody(veryLargeString)));
        });
    }

    @Test
    public void shouldRespondByObjectCallbackForVeryLargeRequestAndResponsesViaLocalJVM() {
        int bytes = 65536 * 10;
        char[] chars = new char[bytes];
        Arrays.fill(chars, 'a');
        final String veryLargeString = new String(chars);

        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("object_callback")),
                once()
            )
            .respond(
                httpRequest -> response()
                    .withBody(veryLargeString)
            );

        // then
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("object_callback"))
                    .withMethod("POST")
                    .withBody(veryLargeString),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withBody(veryLargeString)));
    }

    @Test
    public void shouldForwardByObjectCallbackViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("echo"))
                )
                .forward(
                    httpRequest -> {
                        assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                        assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("echo")));
                        if (httpRequest.isSecure()) {
                            assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                            assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                            assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                        }
                        return request()
                            .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                            .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                            .withBody("some_overridden_body")
                            .withSecure(httpRequest.isSecure());
                    }
                );

            // then
            // - in http
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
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
                    .withBody("some_overridden_body")));
            // - in https
            assertThat(makeRequest(
                    request()
                        .withSecure(true)
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body_https")
                        )
                        .withBody("an_example_body_https"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("x-test", "test_headers_and_body_https")
                    )
                    .withBody("some_overridden_body")));
        });
    }

    @Test
    public void shouldForwardByObjectCallbackViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("echo"))
            )
            .forward(
                httpRequest -> {
                    assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                    assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("echo")));
                    if (httpRequest.isSecure()) {
                        assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                        assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                        assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                    }
                    return request()
                        .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                        .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                        .withBody("some_overridden_body")
                        .withSecure(httpRequest.isSecure());
                }
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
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
                .withBody("some_overridden_body")));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body_https")
                    )
                    .withBody("an_example_body_https"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-test", "test_headers_and_body_https")
                )
                .withBody("some_overridden_body")));
    }

    @Test
    public void shouldForwardByObjectCallbackViaLocalJVMWithPathVariables() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath("/some/path/{variableOne}/{variableTwo}")
                    .withPathParameters(
                        schemaParam("variableO[a-z]{2}", "{" + NEW_LINE +
                            "   \"type\": \"string\"," + NEW_LINE +
                            "   \"pattern\": \"variableOneV[a-z]{4}$\"" + NEW_LINE +
                            "}"),
                        schemaParam("variableTwo", "{" + NEW_LINE +
                            "   \"type\": \"string\"," + NEW_LINE +
                            "   \"pattern\": \"variableTwoV[a-z]{4}$\"" + NEW_LINE +
                            "}")
                    )
            )
            .forward(
                httpRequest -> {
                    assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                    assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("/some/path/.*")));
                    if (httpRequest.isSecure()) {
                        assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                        assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                        assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                    }
                    return request()
                        .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                        .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                        .withBody("some_overridden_body " + httpRequest.getPathParameters())
                        .withSecure(httpRequest.isSecure());
                }
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("some/path/variableOneValue/variableTwoValue"))
                    .withMethod("POST")
                    .withHeaders(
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
                .withBody("some_overridden_body {" + NEW_LINE +
                              "  \"variableTwo\" : [ \"variableTwoValue\" ]," + NEW_LINE +
                              "  \"variableOne\" : [ \"variableOneValue\" ]" + NEW_LINE +
                              "}")));
    }

    @Test
    public void shouldForwardRequestAndResponseByObjectCallbackOverrideViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("echo"))
                )
                .forward(
                    httpRequest -> {
                        assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("echo")));
                        if (httpRequest.isSecure()) {
                            assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                            assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                            assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                        }
                        return request()
                            .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                            .withHeader("x-test", httpRequest.getFirstHeader("x-test") + "_overridden")
                            .withBody("some_overridden_body")
                            .withSecure(httpRequest.isSecure());
                    },
                    (httpRequest, httpResponse) -> {
                        assertThat(httpRequest.getBodyAsString(), equalTo("some_overridden_body"));
                        assertThat(httpResponse.getFirstHeader(CONTENT_LENGTH.toString()), equalTo(""));
                        return httpResponse
                            .withHeader("x-response-test", "x-response-test")
                            .withBody("some_overidden_response_body");
                    }
                );

            // then
            // - in http
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("x-response-test", "x-response-test"),
                        header("x-test", "test_headers_and_body_overridden")
                    )
                    .withBody("some_overidden_response_body")));
            assertThat(insecureEchoServer.getLastRequest().getBodyAsString(), equalTo("some_overridden_body"));

            // - in https
            assertThat(makeRequest(
                    request()
                        .withSecure(true)
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body_https")
                        )
                        .withBody("an_example_body_https"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("x-response-test", "x-response-test"),
                        header("x-test", "test_headers_and_body_https_overridden")
                    )
                    .withBody("some_overidden_response_body")));
            assertThat(secureEchoServer.getLastRequest().getBodyAsString(), equalTo("some_overridden_body"));
        });
    }

    @Test
    public void shouldForwardRequestAndResponseByObjectCallbackOverrideViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("echo"))
            )
            .forward(
                httpRequest -> {
                    assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("echo")));
                    if (httpRequest.isSecure()) {
                        assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                        assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                        assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                    }
                    return request()
                        .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                        .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                        .withBody("some_overridden_body")
                        .withSecure(httpRequest.isSecure());
                },
                (httpRequest, httpResponse) -> {
                    assertThat(httpRequest.getBodyAsString(), equalTo("some_overridden_body"));
                    assertThat(httpResponse.getFirstHeader(CONTENT_LENGTH.toString()), equalTo(""));
                    return httpResponse
                        .withHeader("x-response-test", "x-response-test")
                        .withBody("some_overidden_response_body");
                }
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-response-test", "x-response-test"),
                    header("x-test", "test_headers_and_body")
                )
                .withBody("some_overidden_response_body")));
        assertThat(insecureEchoServer.getLastRequest().getBodyAsString(), equalTo("some_overridden_body"));

        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body_https")
                    )
                    .withBody("an_example_body_https"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-response-test", "x-response-test"),
                    header("x-test", "test_headers_and_body_https")
                )
                .withBody("some_overidden_response_body")));
        assertThat(secureEchoServer.getLastRequest().getBodyAsString(), equalTo("some_overridden_body"));
    }

    @Test
    public void shouldForwardByObjectCallbackWithSocketAddressViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("echo"))
                )
                .forward(
                    httpRequest -> {
                        assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                        assertThat(httpRequest.getRemoteAddress(), startsWith("127.0.0.1:"));
                        if (httpRequest.isSecure()) {
                            assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                            assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                            assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                        }
                        return request()
                            .withHeader("Host", "incorrect_host:1234")
                            .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                            .withBody("some_overridden_body")
                            .withSecure(httpRequest.isSecure())
                            .withSocketAddress(
                                "localhost",
                                httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort(),
                                httpRequest.isSecure() ? SocketAddress.Scheme.HTTPS : SocketAddress.Scheme.HTTP
                            );
                    }
                );

            // then
            // - in http
            assertThat(makeRequest(
                    request()
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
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
                    .withBody("some_overridden_body")));
            // - in https
            assertThat(makeRequest(
                    request()
                        .withSecure(true)
                        .withPath(calculatePath("echo"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body_https")
                        )
                        .withBody("an_example_body_https"),
                    getHeadersToRemove()
                ), is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("x-test", "test_headers_and_body_https")
                    )
                    .withBody("some_overridden_body")));
        });
    }

    @Test
    public void shouldForwardByObjectCallbackWithSocketAddressViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("echo"))
            )
            .forward(
                httpRequest -> {
                    assertThat(httpRequest.getLocalAddress(), equalTo("127.0.0.1:" + (httpRequest.isSecure() ? getServerSecurePort() : getServerPort())));
                    assertThat(httpRequest.getRemoteAddress(), equalTo("127.0.0.1:" + getRequestTcpPortForPath("echo")));
                    if (httpRequest.isSecure()) {
                        assertThat(httpRequest.getClientCertificateChain().size(), equalTo(2));
                        assertThat(httpRequest.getClientCertificateChain().get(0).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=localhost"));
                        assertThat(httpRequest.getClientCertificateChain().get(1).getSubjectDistinguishedName(), equalTo("C=UK,ST=England,L=London,O=MockServer,CN=www.mockserver.com"));
                    }
                    return request()
                        .withHeader("Host", "incorrect_host:1234")
                        .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                        .withBody("some_overridden_body")
                        .withSecure(httpRequest.isSecure())
                        .withSocketAddress(
                            "localhost",
                            httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort(),
                            httpRequest.isSecure() ? SocketAddress.Scheme.HTTPS : SocketAddress.Scheme.HTTP
                        );
                }
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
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
                .withBody("some_overridden_body")));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body_https")
                    )
                    .withBody("an_example_body_https"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-test", "test_headers_and_body_https")
                )
                .withBody("some_overridden_body")));
    }

    @Test
    public void shouldBindToNewSocketAndReturnStatus() throws InterruptedException {
        // given
        int firstNewPort = PortFactory.findFreePort();
        int secondNewPort = PortFactory.findFreePort();
        PortBindingSerializer portBindingSerializer = new PortBindingSerializer(new MockServerLogger());
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("mockserver/status"))
                    .withMethod("PUT"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeader(CONTENT_TYPE.toString(), "application/json; charset=utf-8")
                .withBody(json(portBindingSerializer.serialize(
                    portBinding(getServerPort())
                ), MediaType.JSON_UTF_8))));
        MILLISECONDS.sleep(100);

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("mockserver/bind"))
                    .withMethod("PUT")
                    .withBody("{" + NEW_LINE +
                                  "  \"ports\" : [ " + firstNewPort + " ]" + NEW_LINE +
                                  "}"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeader(CONTENT_TYPE.toString(), "application/json; charset=utf-8")
                .withBody(json(portBindingSerializer.serialize(
                    portBinding(firstNewPort)
                ), MediaType.JSON_UTF_8))));
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("mockserver/status"))
                    .withMethod("PUT"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeader(CONTENT_TYPE.toString(), "application/json; charset=utf-8")
                .withBody(json(portBindingSerializer.serialize(
                    portBinding(this.getServerPort(), firstNewPort)
                ), MediaType.JSON_UTF_8))));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("mockserver/bind"))
                    .withMethod("PUT")
                    .withBody("{" + NEW_LINE +
                                  "  \"ports\" : [ " + secondNewPort + " ]" + NEW_LINE +
                                  "}"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeader(CONTENT_TYPE.toString(), "application/json; charset=utf-8")
                .withBody(json(portBindingSerializer.serialize(
                    portBinding(secondNewPort)
                ), MediaType.JSON_UTF_8))));
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("mockserver/status"))
                    .withMethod("PUT")
                    .withBody("{" + NEW_LINE +
                                  "  \"ports\" : [ " + firstNewPort + " ]" + NEW_LINE +
                                  "}"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeader(CONTENT_TYPE.toString(), "application/json; charset=utf-8")
                .withBody(json(portBindingSerializer.serialize(
                    portBinding(getServerSecurePort(), firstNewPort, secondNewPort)
                ), MediaType.JSON_UTF_8))));
    }

    @Test
    public void shouldErrorWhenBindingToUnavailableSocket() throws InterruptedException, IOException {
        ServerSocket server = null;
        try {
            // given
            server = new ServerSocket(0);
            int newPort = server.getLocalPort();

            // when
            HttpResponse response = makeRequest(
                request()
                    .withPath(calculatePath("mockserver/bind"))
                    .withMethod("PUT")
                    .withBody("{" + NEW_LINE +
                                  "  \"ports\" : [ " + newPort + " ]" + NEW_LINE +
                                  "}"),
                getHeadersToRemove()
            );

            // then
            assertThat(response.getStatusCode(), is(400));
            // the port the caller sent, located in the request and given as what was found
            assertThat(response.getBodyAsString(), containsString("the ports could not be bound: $.ports[0]: "));
            assertThat(response.getBodyAsString(), containsString(", found " + newPort));
            assertThat(response.getBodyAsString(), containsString("kind: INVALID_REQUEST"));

        } finally {
            if (server != null) {
                server.close();
                // allow time for the socket to be released
                MILLISECONDS.sleep(50);
            }
        }
    }

    @Test
    public void shouldReturnResponseWithConnectionOptionsAndKeepAliveFalseAndContentLengthOverride() {
        // given
        List<String> headersToIgnore = new ArrayList<>(getHeadersToRemove());
        headersToIgnore.remove("connection");
        headersToIgnore.remove("content-length");

        // when
        mockServerClient
            .when(
                request()
            )
            .respond(
                response()
                    .withBody("some_long_body")
                    .withConnectionOptions(
                        connectionOptions()
                            .withKeepAliveOverride(false)
                            .withContentLengthHeaderOverride("some_long_body".length() / 2)
                    )
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("")),
                headersToIgnore
            ), is(response()
                .withHeader(CONNECTION.toString(), "close")
                .withHeader(header(CONTENT_LENGTH.toString(), "some_long_body".length() / 2))
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withBody("some_lo")));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("")),
                headersToIgnore
            ), is(response()
                .withHeader(CONNECTION.toString(), "close")
                .withHeader(header(CONTENT_LENGTH.toString(), "some_long_body".length() / 2))
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withBody("some_lo")));
    }

    @Test
    public void shouldReturnResponseWithCustomReasonPhrase() {
        // when
        mockServerClient
            .when(
                request()
            )
            .respond(
                response()
                    .withBody("some_body")
                    .withReasonPhrase("someReasonPhrase")
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withReasonPhrase("someReasonPhrase")
                .withBody("some_body")));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("")),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withReasonPhrase("someReasonPhrase")
                .withBody("some_body")));
    }

    @Test
    public void shouldNotReturnResponseByMatchingPathInReverse() {
        // when
        mockServerClient
            .when(
                request()
                    .withMethod("GET")
                    .withPath(calculatePath("/api/0/applications/43d05a04-eb1d-462e-933e-3b3b4592e1c8/experiments"))
                    .withHeader("Content-Type", "application/json"),
                exactly(2),
                TimeToLive.unlimited()
            )
            .respond(
                response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("Content-Type", "application/json; charset=utf-8"),
                        header("Cache-Control", "no-cache, no-store")
                    )
                    .withBody(
                        "[{\"_id\":\"f26b3bfe-a6c2-4aa4-8376-bbba44b75ae6\",\"_applicationId\":\"43d05a04-eb1d-462e-933e-3b3b4592e1c8\",\"name\":\"You can't connect the pixel without programming the redundant RAM system!\",\"url\":\"https://jeremie.info\"}]")
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withMethod("GET")
                    .withPath(calculatePath("/api/0/applications/([0-9a-zA-Z-]+)/experiments"))
                    .withHeader("Content-Type", "application/json"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(NOT_FOUND_404.code())
                .withReasonPhrase(NOT_FOUND_404.reasonPhrase())));
        // - in https
        assertThat(makeRequest(
                request()
                    .withMethod("GET")
                    .withSecure(true)
                    .withPath(calculatePath("/api/0/applications/([0-9a-zA-Z-]+)/experiments"))
                    .withHeader("Content-Type", "application/json"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(NOT_FOUND_404.code())
                .withReasonPhrase(NOT_FOUND_404.reasonPhrase())));
    }


    @Test
    public void shouldReturnResponseWithConnectionOptionsAndKeepAliveTrueAndContentLengthOverride() {
        // given
        List<String> headersToIgnore = new ArrayList<>(getHeadersToRemove());
        headersToIgnore.remove("connection");
        headersToIgnore.remove("content-length");

        // when
        mockServerClient
            .when(
                request()
            )
            .respond(
                response()
                    .withBody(binary("some_long_body".getBytes(UTF_8)))
                    .withHeader(CONTENT_TYPE.toString(), MediaType.ANY_AUDIO_TYPE.toString())
                    .withConnectionOptions(
                        connectionOptions()
                            .withKeepAliveOverride(true)
                            .withContentLengthHeaderOverride("some_long_body".length() / 2)
                    )
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("")),
                headersToIgnore
            ), is(response()
                .withHeader(CONNECTION.toString(), "keep-alive")
                .withHeader(header(CONTENT_LENGTH.toString(), "some_long_body".length() / 2))
                .withHeader(CONTENT_TYPE.toString(), MediaType.ANY_AUDIO_TYPE.toString())
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withBody(binary("some_lo".getBytes(UTF_8), MediaType.ANY_AUDIO_TYPE))));
        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("")),
                headersToIgnore
            ), is(response()
                .withHeader(CONNECTION.toString(), "keep-alive")
                .withHeader(header(CONTENT_LENGTH.toString(), "some_long_body".length() / 2))
                .withHeader(CONTENT_TYPE.toString(), MediaType.ANY_AUDIO_TYPE.toString())
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withBody(binary("some_lo".getBytes(UTF_8), MediaType.ANY_AUDIO_TYPE))));
    }


    @Test
    public void shouldReturnResponseWithConnectionOptionsAndCloseSocketAndSuppressContentLength() throws Exception {
        // when
        mockServerClient
            .when(
                request()
            )
            .respond(
                response()
                    .withBody(binary("some_long_body".getBytes(UTF_8)))
                    .withHeader(CONTENT_TYPE.toString(), MediaType.ANY_AUDIO_TYPE.toString())
                    .withConnectionOptions(
                        connectionOptions()
                            .withCloseSocket(true)
                            .withSuppressContentLengthHeader(true)
                    )
            );

        // then
        // - in http
        try (Socket socket = new Socket("localhost", this.getServerPort())) {
            // given
            OutputStream output = socket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            assertThat(IOStreamUtils.readHttpInputStreamToString(socket), is("" +
                                                                                 "HTTP/1.1 200 OK" + NEW_LINE +
                                                                                 "content-type: audio/*" + NEW_LINE +
                                                                                 "connection: close" + NEW_LINE
            ));

            TimeUnit.SECONDS.sleep(3);

            // and - socket is closed
            try {
                tryWaitForSuccess(() -> {
                    // flush data to increase chance that Java / OS notice socket has been closed
                    output.write("some_random_bytes".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    output.write("some_random_bytes".getBytes(StandardCharsets.UTF_8));
                    output.flush();

                    IOStreamUtils.readHttpInputStreamToString(socket);
                    fail("Expected socket read to fail because the socket was closed / reset");
                }, 100, 100, TimeUnit.MILLISECONDS);
            } catch (Error se) {
                assertThat(se.getMessage(), anyOf(
                    containsString("Broken pipe"),
                    containsString("(broken pipe)"),
                    containsString("Connection reset"),
                    containsString("Protocol wrong type"),
                    containsString("Software caused connection abort")
                ));
            }
        }

        // and
        // - in https
        try (SSLSocket sslSocket = sslSocketFactory().wrapSocket(new Socket("localhost", this.getServerPort()))) {
            OutputStream output = sslSocket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            assertThat(IOStreamUtils.readHttpInputStreamToString(sslSocket), is("" +
                                                                                    "HTTP/1.1 200 OK" + NEW_LINE +
                                                                                    "content-type: audio/*" + NEW_LINE +
                                                                                    "connection: close" + NEW_LINE
            ));
        }
    }

    @Test
    public void shouldReturnChunkedResponseWithConnectionOptions() throws Exception {
        // when
        mockServerClient
            .when(
                request()
            )
            .respond(
                response()
                    .withBody("some_long_body")
                    .withConnectionOptions(
                        connectionOptions()
                            .withCloseSocket(true)
                            .withChunkSize(10)
                    )
            );

        // then
        // - in http
        try (Socket socket = new Socket("localhost", this.getServerPort())) {
            // given
            OutputStream output = socket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            String actual = IOUtils.toString(socket.getInputStream(), StandardCharsets.UTF_8.name());
            assertThat(actual, is("HTTP/1.1 200 OK\r" + NEW_LINE +
                                      "connection: close\r" + NEW_LINE +
                                      "transfer-encoding: chunked\r" + NEW_LINE +
                                      "\r" + NEW_LINE +
                                      "a\r" + NEW_LINE +
                                      "some_long_\r" + NEW_LINE +
                                      "4\r" + NEW_LINE +
                                      "body\r" + NEW_LINE +
                                      "0\r" + NEW_LINE +
                                      "\r\n"
            ));

        }

        // and
        // - in https
        try (SSLSocket sslSocket = sslSocketFactory().wrapSocket(new Socket("localhost", this.getServerPort()))) {
            OutputStream output = sslSocket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            String actual = IOUtils.toString(sslSocket.getInputStream(), StandardCharsets.UTF_8.name());
            assertThat(actual, is("HTTP/1.1 200 OK\r" + NEW_LINE +
                                      "connection: close\r" + NEW_LINE +
                                      "transfer-encoding: chunked\r" + NEW_LINE +
                                      "\r" + NEW_LINE +
                                      "a\r" + NEW_LINE +
                                      "some_long_\r" + NEW_LINE +
                                      "4\r" + NEW_LINE +
                                      "body\r" + NEW_LINE +
                                      "0\r" + NEW_LINE +
                                      "\r\n"
            ));
        }
    }

    @Test
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void shouldReturnErrorResponseForExpectationWithHttpError() throws Exception {
        // when
        mockServerClient
            .when(
                request()
                    .withMethod("POST")
                    .withPath(calculatePath("/some_error"))
            )
            .error(
                error()
                    .withResponseBytes("b00m".getBytes(StandardCharsets.UTF_8))
                    .withDropConnection(false)
            );

        // then
        try (Socket socket = new Socket("localhost", this.getServerPort())) {
            // given
            OutputStream output = socket.getOutputStream();

            // when
            output.write(("" +
                "POST " + calculatePath("/some_error") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            byte[] bytes = new byte[4];
            socket.getInputStream().read(bytes);
            assertThat(new String(bytes, StandardCharsets.UTF_8), is("b00m"));
        }

        // and
        // - in https
        try (SSLSocket sslSocket = sslSocketFactory().wrapSocket(new Socket("localhost", this.getServerPort()))) {
            OutputStream output = sslSocket.getOutputStream();

            // when
            output.write(("" +
                "POST " + calculatePath("/some_error") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            byte[] bytes = new byte[4];
            sslSocket.getInputStream().read(bytes);
            assertThat(new String(bytes, StandardCharsets.UTF_8), is("b00m"));
        }
    }

    @Test
    public void shouldReturnErrorResponseForExpectationWithHttpErrorWithConnectionClosed() throws Exception {
        // when
        mockServerClient
            .when(
                request()
            )
            .error(
                error()
                    .withDropConnection(true)
                    .withResponseBytes("some_random_bytes".getBytes(UTF_8))
            );

        // then
        // - in http
        try (Socket socket = new Socket("localhost", this.getServerPort())) {
            // given
            OutputStream output = socket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            assertThat(IOUtils.toString(socket.getInputStream(), StandardCharsets.UTF_8.name()), is("some_random_bytes"));
        }

        // and
        // - in https
        try (SSLSocket sslSocket = sslSocketFactory().wrapSocket(new Socket("localhost", this.getServerPort()))) {
            OutputStream output = sslSocket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            assertThat(IOUtils.toString(sslSocket.getInputStream(), StandardCharsets.UTF_8.name()), is("some_random_bytes"));
        }
    }

    @Test
    public void shouldReturnErrorResponseForExpectationWithHttpErrorAndVerifyRequests() throws Exception {
        // when
        mockServerClient
            .when(
                request(calculatePath("http_error"))
            )
            .error(
                error()
                    .withDropConnection(true)
                    .withResponseBytes("some_random_bytes".getBytes(UTF_8))
            );

        // then
        try (Socket socket = new Socket("localhost", this.getServerPort())) {
            // given
            OutputStream output = socket.getOutputStream();

            // when
            output.write(("" +
                "GET " + calculatePath("http_error") + " HTTP/1.1\r" + NEW_LINE +
                "Content-Length: 0\r" + NEW_LINE +
                "\r\n"
                         ).getBytes(StandardCharsets.UTF_8));
            output.flush();

            // then
            assertThat(IOUtils.toString(socket.getInputStream(), StandardCharsets.UTF_8.name()), is("some_random_bytes"));
        }

        // then - verify request
        mockServerClient
            .verify(
                request()
                    .withPath(calculatePath("http_error")),
                VerificationTimes.once()
            );
        // then - verify no request
        mockServerClient
            .verify(
                request()
                    .withPath(calculatePath("some_other_path")),
                VerificationTimes.exactly(0)
            );
    }

    @Test
    public void shouldCallbackToSpecifiedClassInTestClasspathAsString() {
        // given
        TestClasspathTestExpectationResponseCallback.httpRequests.clear();
        TestClasspathTestExpectationResponseCallback.httpResponse = response()
            .withStatusCode(ACCEPTED_202.code())
            .withReasonPhrase(ACCEPTED_202.reasonPhrase())
            .withHeaders(
                header("x-callback", "test_callback_header")
            )
            .withBody("a_callback_response");

        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("callback"))
            )
            .respond(
                callback()
                    .withCallbackClass("org.mockserver.netty.integration.mock.TestClasspathTestExpectationResponseCallback")
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("X-Test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-callback", "test_callback_header")
                )
                .withBody("a_callback_response")));
        assertThat("an_example_body_http", is(TestClasspathTestExpectationResponseCallback.httpRequests.get(0).getBody().getValue()));
        assertThat(calculatePath("callback"), is(TestClasspathTestExpectationResponseCallback.httpRequests.get(0).getPath().getValue()));

        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("X-Test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_https"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-callback", "test_callback_header")
                )
                .withBody("a_callback_response")));
        assertThat("an_example_body_https", is(TestClasspathTestExpectationResponseCallback.httpRequests.get(1).getBody().getValue()));
        assertThat(calculatePath("callback"), is(TestClasspathTestExpectationResponseCallback.httpRequests.get(1).getPath().getValue()));
    }

    @Test
    public void shouldCallbackToSpecifiedClassInTestClasspathAsClass() {
        // given
        TestClasspathTestExpectationResponseCallback.httpRequests.clear();
        TestClasspathTestExpectationResponseCallback.httpResponse = response()
            .withStatusCode(ACCEPTED_202.code())
            .withReasonPhrase(ACCEPTED_202.reasonPhrase())
            .withHeaders(
                header("x-callback", "test_callback_header")
            )
            .withBody("a_callback_response");

        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("callback"))
            )
            .respond(
                callback()
                    .withCallbackClass(TestClasspathTestExpectationResponseCallback.class)
            );

        // then
        // - in http
        assertThat(makeRequest(
                request()
                    .withPath(calculatePath("callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("X-Test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-callback", "test_callback_header")
                )
                .withBody("a_callback_response")));
        assertThat("an_example_body_http", is(TestClasspathTestExpectationResponseCallback.httpRequests.get(0).getBody().getValue()));
        assertThat(calculatePath("callback"), is(TestClasspathTestExpectationResponseCallback.httpRequests.get(0).getPath().getValue()));

        // - in https
        assertThat(makeRequest(
                request()
                    .withSecure(true)
                    .withPath(calculatePath("callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("X-Test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_https"),
                getHeadersToRemove()
            ), is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-callback", "test_callback_header")
                )
                .withBody("a_callback_response")));
        assertThat("an_example_body_https", is(TestClasspathTestExpectationResponseCallback.httpRequests.get(1).getBody().getValue()));
        assertThat(calculatePath("callback"), is(TestClasspathTestExpectationResponseCallback.httpRequests.get(1).getPath().getValue()));
    }

    @Test
    public void shouldRespondByObjectCallbackWithDelayViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("object_callback"))
                )
                .respond(
                    httpRequest -> {
                        HttpRequest expectation = request()
                            .withPath(calculatePath("object_callback"))
                            .withMethod("POST")
                            .withHeaders(
                                header("x-test", "test_headers_and_body")
                            )
                            .withBody("an_example_body_http");
                        if (new MatcherBuilder(configuration(), mock(MockServerLogger.class)).transformsToMatcher(expectation).matches(null, httpRequest)) {
                            return response()
                                .withStatusCode(ACCEPTED_202.code())
                                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                                .withHeaders(
                                    header("x-object-callback", "test_object_callback_header")
                                )
                                .withBody("an_object_callback_response");
                        } else {
                            return notFoundResponse();
                        }
                    },
                    new Delay(SECONDS, 2)
                );

            // then
            long timeBeforeRequest = System.currentTimeMillis();
            HttpResponse httpResponse = makeRequest(
                request()
                    .withPath(calculatePath("object_callback"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            );
            long timeAfterRequest = System.currentTimeMillis();

            // and
            assertThat(httpResponse, is(response()
                    .withStatusCode(ACCEPTED_202.code())
                    .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                    .withHeaders(
                        header("x-object-callback", "test_object_callback_header")
                    )
                    .withBody("an_object_callback_response")));
            assertThat(timeAfterRequest - timeBeforeRequest, greaterThanOrEqualTo(MILLISECONDS.toMillis(1900)));
            assertThat(timeAfterRequest - timeBeforeRequest, lessThanOrEqualTo(SECONDS.toMillis(4)));
        });
    }

    @Test
    public void shouldRespondByObjectCallbackWithDelayViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("object_callback"))
            )
            .respond(
                httpRequest -> {
                    HttpRequest expectation = request()
                        .withPath(calculatePath("object_callback"))
                        .withMethod("POST")
                        .withHeaders(
                            header("x-test", "test_headers_and_body")
                        )
                        .withBody("an_example_body_http");
                    if (new MatcherBuilder(configuration(), mock(MockServerLogger.class)).transformsToMatcher(expectation).matches(null, httpRequest)) {
                        return response()
                            .withStatusCode(ACCEPTED_202.code())
                            .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                            .withHeaders(
                                header("x-object-callback", "test_object_callback_header")
                            )
                            .withBody("an_object_callback_response");
                    } else {
                        return notFoundResponse();
                    }
                },
                new Delay(SECONDS, 2)
            );

        // then
        long timeBeforeRequest = System.currentTimeMillis();
        HttpResponse httpResponse = makeRequest(
            request()
                .withPath(calculatePath("object_callback"))
                .withMethod("POST")
                .withHeaders(
                    header("x-test", "test_headers_and_body")
                )
                .withBody("an_example_body_http"),
            getHeadersToRemove()
        );
        long timeAfterRequest = System.currentTimeMillis();

        // and
        assertThat(httpResponse, is(response()
                .withStatusCode(ACCEPTED_202.code())
                .withReasonPhrase(ACCEPTED_202.reasonPhrase())
                .withHeaders(
                    header("x-object-callback", "test_object_callback_header")
                )
                .withBody("an_object_callback_response")));
        assertThat(timeAfterRequest - timeBeforeRequest, greaterThanOrEqualTo(MILLISECONDS.toMillis(1900)));
        assertThat(timeAfterRequest - timeBeforeRequest, lessThanOrEqualTo(SECONDS.toMillis(4)));
    }

    @Test
    public void shouldForwardByObjectCallbackWithDelayViaWebSocket() throws Exception {
        viaWebSocket(() -> {
            // when
            mockServerClient
                .when(
                    request()
                        .withPath(calculatePath("echo"))
                )
                .forward(
                    httpRequest -> request()
                        .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                        .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                        .withBody("some_overridden_body")
                        .withSecure(httpRequest.isSecure()),
                    new Delay(SECONDS, 2)
                );

            // then
            long timeBeforeRequest = System.currentTimeMillis();
            HttpResponse httpResponse = makeRequest(
                request()
                    .withPath(calculatePath("echo"))
                    .withMethod("POST")
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("an_example_body_http"),
                getHeadersToRemove()
            );
            long timeAfterRequest = System.currentTimeMillis();

            // and
            assertThat(httpResponse, is(response()
                    .withStatusCode(OK_200.code())
                    .withReasonPhrase(OK_200.reasonPhrase())
                    .withHeaders(
                        header("x-test", "test_headers_and_body")
                    )
                    .withBody("some_overridden_body")));
            assertThat(timeAfterRequest - timeBeforeRequest, greaterThanOrEqualTo(MILLISECONDS.toMillis(1900)));
            assertThat(timeAfterRequest - timeBeforeRequest, lessThanOrEqualTo(SECONDS.toMillis(4)));
        });
    }

    @Test
    public void shouldForwardByObjectCallbackWithDelayViaLocalJVM() {
        // when
        mockServerClient
            .when(
                request()
                    .withPath(calculatePath("echo"))
            )
            .forward(
                httpRequest -> request()
                    .withHeader("Host", "localhost:" + (httpRequest.isSecure() ? secureEchoServer.getPort() : insecureEchoServer.getPort()))
                    .withHeader("x-test", httpRequest.getFirstHeader("x-test"))
                    .withBody("some_overridden_body")
                    .withSecure(httpRequest.isSecure()),
                new Delay(SECONDS, 2)
            );

        // then
        long timeBeforeRequest = System.currentTimeMillis();
        HttpResponse httpResponse = makeRequest(
            request()
                .withPath(calculatePath("echo"))
                .withMethod("POST")
                .withHeaders(
                    header("x-test", "test_headers_and_body")
                )
                .withBody("an_example_body_http"),
            getHeadersToRemove()
        );
        long timeAfterRequest = System.currentTimeMillis();

        // and
        assertThat(httpResponse, is(response()
                .withStatusCode(OK_200.code())
                .withReasonPhrase(OK_200.reasonPhrase())
                .withHeaders(
                    header("x-test", "test_headers_and_body")
                )
                .withBody("some_overridden_body")));
        assertThat(timeAfterRequest - timeBeforeRequest, greaterThanOrEqualTo(MILLISECONDS.toMillis(1900)));
        assertThat(timeAfterRequest - timeBeforeRequest, lessThanOrEqualTo(SECONDS.toMillis(4)));
    }
}
