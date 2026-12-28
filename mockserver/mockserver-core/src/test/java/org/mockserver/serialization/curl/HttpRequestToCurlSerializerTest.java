package org.mockserver.serialization.curl;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mappers.FullHttpRequestToMockServerHttpRequest;
import org.mockserver.model.Cookie;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.Protocol;

import java.net.InetSocketAddress;

import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.Parameter.param;

public class HttpRequestToCurlSerializerTest {

    private final MockServerLogger mockServerLogger = new MockServerLogger();

    @Test
    public void shouldGenerateCurlForSimpleRequest() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request(),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithPOST() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withMethod("POST"),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/' -X POST"));
    }

    @Test
    public void shouldGenerateCurlForSecureRequestWithPOST() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withMethod("POST")
                .withSecure(true),
            new InetSocketAddress("localhost", 443)
        );

        // then
        assertThat(curl, is("curl -v 'https://localhost:443/' -X POST"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithGETAndSocketAddress() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withMethod("GET"),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithGETAndNullSocketAddress() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withHeader(HOST.toString(), "localhost:" + 80)
                .withMethod("GET"),
            null
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/' -H 'host: localhost:80'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithGETAndNullSocketAddressAndNoHostHeader() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withMethod("GET"),
            null
        );

        // then
        assertThat(curl, is("no host header or remote address specified"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithParameter() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withQueryStringParameters(
                    param("parameterName1", "parameterValue1_1", "parameterValue1_2"),
                    param("another parameter with spaces", "a value with single 'quotes', double \"quotes\" and spaces")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/?parameterName1=parameterValue1_1&parameterName1=parameterValue1_2&another%20parameter%20with%20spaces=a%20value%20with%20single%20%27quotes%27%2C%20double%20%22quotes%22%20and%20spaces'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithHeaders() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withHeaders(
                    new Header("headerName1", "headerValue1"),
                    new Header("headerName2", "headerValue2_1", "headerValue2_2")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/' -H 'headerName1: headerValue1' -H 'headerName2: headerValue2_1' -H 'headerName2: headerValue2_2'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithCookies() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withCookies(
                    new Cookie("cookieName1", "cookieValue1"),
                    new Cookie("cookieName2", "cookieValue2")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/' " +
            "-H 'cookie: cookieName1=cookieValue1; cookieName2=cookieValue2'"));
    }

    @Test
    public void shouldGenerateCurlForRequestWithPOSTParameterHeadersAndCookies() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withPath("/somePath")
                .withMethod("POST")
                .withQueryStringParameters(
                    param("parameterName1", "parameterValue1_1", "parameterValue1_2"),
                    param("another parameter with spaces", "a value with single 'quotes', double \"quotes\" and spaces")
                )
                .withHeaders(
                    new Header("headerName1", "headerValue1"),
                    new Header("headerName2", "headerValue2_1", "headerValue2_2")
                )
                .withCookies(
                    new Cookie("cookieName1", "cookieValue1"),
                    new Cookie("cookieName2", "cookieValue2")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v " +
            "'http://localhost:80/somePath" +
            "?parameterName1=parameterValue1_1&parameterName1=parameterValue1_2&another%20parameter%20with%20spaces=a%20value%20with%20single%20%27quotes%27%2C%20double%20%22quotes%22%20and%20spaces'" +
            " -X POST" +
            " -H 'headerName1: headerValue1'" +
            " -H 'headerName2: headerValue2_1'" +
            " -H 'headerName2: headerValue2_2'" +
            " -H 'cookie: cookieName1=cookieValue1; cookieName2=cookieValue2'"));
    }

    @Test
    public void shouldEscapeSingleQuotesInBodyUsingPosixIdiom() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withMethod("POST")
                .withBody("it's a \"test\" with $VAR and `cmd` and \\ backslash"),
            new InetSocketAddress("localhost", 80)
        );

        // then - only the single quote is escaped, everything else is literal inside single quotes
        assertThat(curl, is("curl -v 'http://localhost:80/' -X POST" +
            " --data 'it'\\''s a \"test\" with $VAR and `cmd` and \\ backslash'"));
    }

    @Test
    public void shouldEscapeSingleQuotesInHeaderNameAndValueUsingPosixIdiom() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withHeaders(
                    new Header("X-Evil'Name", "value with ' quote and $VAR and `cmd`")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/'" +
            " -H 'X-Evil'\\''Name: value with '\\'' quote and $VAR and `cmd`'"));
    }

    @Test
    public void shouldEscapeSingleQuotesInCookieUsingPosixIdiom() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(
            request()
                .withCookies(
                    new Cookie("session", "abc'def")
                ),
            new InetSocketAddress("localhost", 80)
        );

        // then - the embedded single quote is escaped with the POSIX '\'' idiom
        assertThat(curl, is("curl -v 'http://localhost:80/'" +
            " -H 'cookie: session=abc'\\''def'"));
    }

    private String curlForPath(String path) {
        return new HttpRequestToCurlSerializer(mockServerLogger).toCurl(request().withPath(path), new InetSocketAddress("localhost", 80));
    }

    @Test
    public void shouldEncodeHashInPathSoItDoesNotStartAFragment() {
        assertThat(curlForPath("/some#path"), is("curl -v 'http://localhost:80/some%23path'"));
    }

    @Test
    public void shouldEncodeSpaceInPath() {
        assertThat(curlForPath("/some path/with spaces"), is("curl -v 'http://localhost:80/some%20path/with%20spaces'"));
    }

    @Test
    public void shouldEncodeQuestionMarkInPathButKeepQueryString() {
        // when
        String curl = new HttpRequestToCurlSerializer(mockServerLogger).toCurl(
            request()
                .withPath("/what?now")
                .withQueryStringParameters(param("name", "a value")),
            new InetSocketAddress("localhost", 80)
        );

        // then
        assertThat(curl, is("curl -v 'http://localhost:80/what%3Fnow?name=a%20value'"));
    }

    @Test
    public void shouldEncodePercentThatDoesNotStartAnEscape() {
        assertThat(curlForPath("/100%"), is("curl -v 'http://localhost:80/100%25'"));
        assertThat(curlForPath("/50%off"), is("curl -v 'http://localhost:80/50%25off'"));
        assertThat(curlForPath("/a%2"), is("curl -v 'http://localhost:80/a%252'"));
    }

    @Test
    public void shouldEncodeNonAsciiCharactersInPathAsUtf8() {
        assertThat(curlForPath("/caf\u00e9/\u65e5\u672c"), is("curl -v 'http://localhost:80/caf%C3%A9/%E6%97%A5%E6%9C%AC'"));
    }

    @Test
    public void shouldNotDoubleEncodeAlreadyEncodedPath() {
        assertThat(curlForPath("/a%2Fb"), is("curl -v 'http://localhost:80/a%2Fb'"));
        assertThat(curlForPath("/some%20path/caf%C3%A9%23x"), is("curl -v 'http://localhost:80/some%20path/caf%C3%A9%23x'"));
    }

    @Test
    public void shouldLeaveSlashesAndOtherPathCharactersAlone() {
        assertThat(curlForPath("/a-b.c_d~e/!$&()*+,;=:@"), is("curl -v 'http://localhost:80/a-b.c_d~e/!$&()*+,;=:@'"));
    }

    @Test
    public void shouldEncodeBracesAndBracketsInPathSoCurlDoesNotGlobThem() {
        assertThat(curlForPath("/items/{id}/[0]"), is("curl -v 'http://localhost:80/items/%7Bid%7D/%5B0%5D'"));
    }

    @Test
    public void shouldEscapeSingleQuoteInPathUsingPosixIdiom() {
        assertThat(curlForPath("/it's"), is("curl -v 'http://localhost:80/it'\\''s'"));
    }

    @Test
    public void shouldEmitReceivedRequestTargetUnchanged() {
        // given - a request as received over the wire, whose path MockServer keeps in its encoded form
        String requestTarget = "/a%2Fb/some%20path/caf%C3%A9%23x?q=%2F%20x&r=1";
        FullHttpRequest nettyRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, requestTarget);
        try {
            HttpRequest received = new FullHttpRequestToMockServerHttpRequest(configuration(), mockServerLogger, false, null, 80)
                .mapFullHttpRequestToMockServerRequest(nettyRequest, null, null, null, Protocol.HTTP_1_1);

            // when
            String curl = new HttpRequestToCurlSerializer(mockServerLogger).toCurl(received, new InetSocketAddress("localhost", 80));

            // then
            assertThat(received.getPath().getValue(), is("/a%2Fb/some%20path/caf%C3%A9%23x"));
            assertThat(curl, is("curl -v 'http://localhost:80" + requestTarget + "'"));
        } finally {
            nettyRequest.release();
        }
    }

    @Test
    public void shouldHandleNullWhenGeneratingCurl() {
        // given
        HttpRequestToCurlSerializer httpRequestToCurlSerializer = new HttpRequestToCurlSerializer(mockServerLogger);

        // when
        String curl = httpRequestToCurlSerializer.toCurl(null, null);

        // then
        assertThat(curl, is("null HttpRequest"));
    }

}