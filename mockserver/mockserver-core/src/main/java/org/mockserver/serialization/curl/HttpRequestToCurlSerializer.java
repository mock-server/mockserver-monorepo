package org.mockserver.serialization.curl;

import io.netty.handler.codec.http.cookie.ClientCookieEncoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import org.apache.commons.lang3.Strings;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mappers.MockServerHttpRequestToFullHttpRequest;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.NottableString;

import javax.annotation.Nullable;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static io.netty.handler.codec.http.HttpHeaderNames.COOKIE;
import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * @author jamesdbloom
 */
public class HttpRequestToCurlSerializer {

    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();
    private static final Pattern SHELL_SAFE_WORD = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Pattern URL_GLOB = Pattern.compile("[\\[\\]{}]");

    private final MockServerLogger mockServerLogger;

    public HttpRequestToCurlSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
    }

    public String toCurl(HttpRequest request) {
        return toCurl(request, null);
    }

    public String toCurl(HttpRequest request, @Nullable InetSocketAddress remoteAddress) {
        StringBuilder curlString = new StringBuilder();
        if (request != null) {
            if (isNotBlank(request.getFirstHeader(HOST.toString())) || remoteAddress != null) {
                boolean isSsl = request.isSecure() != null && request.isSecure();
                String url = (isSsl ? "https" : "http") + "://" + getHostAndPort(request, remoteAddress) + getUri(request);
                curlString.append("curl -v ");
                // curl expands [] and {} in a URL into several requests unless globbing is off
                if (URL_GLOB.matcher(url).find()) {
                    curlString.append("--globoff ");
                }
                curlString.append(singleQuote(url));
                if (!hasDefaultMethod(request)) {
                    curlString.append(" -X ").append(shellWord(request.getMethod().getValue()));
                }
                int omittedHeaders = 0;
                for (Header header : request.getHeaderList()) {
                    // curl reads headers from a file for "-H @name", and a header name cannot start with @
                    if (header.getName().getValue().startsWith("@")) {
                        omittedHeaders += header.getValues().size();
                        continue;
                    }
                    for (NottableString headerValue : header.getValues()) {
                        curlString.append(" -H ").append(singleQuote(header.getName().getValue() + ": " + headerValue.getValue()));
                        if (header.getName().getValue().toLowerCase().contains("Accept-Encoding".toLowerCase())) {
                            if (headerValue.getValue().toLowerCase().contains("gzip")
                                || headerValue.getValue().toLowerCase().contains("deflate")
                                || headerValue.getValue().toLowerCase().contains("sdch")) {
                                curlString.append(" ");
                                curlString.append("--compress");
                            }
                        }
                    }
                }
                curlString.append(getCookieHeader(request));
                // read without caching: the request is usually already retained in the event log
                String body = request.getBody() instanceof BinaryBody ? request.getBodyAsText()
                    : request.getBody() != null ? request.getBody().toStringWithoutCaching() : null;
                if (isNotBlank(body)) {
                    // curl reads a file for "--data @name", so a body that starts with @ is sent with --data-raw
                    curlString.append(body.startsWith("@") ? " --data-raw " : " --data ").append(singleQuote(body));
                }
                if (omittedHeaders > 0) {
                    curlString.append(" # omitted ").append(omittedHeaders).append(" header(s) whose name starts with @, which curl reads as a file");
                }
            } else {
                curlString.append("no host header or remote address specified");
            }
        } else {
            curlString.append("null HttpRequest");
        }
        return curlString.toString();
    }

    private boolean hasDefaultMethod(HttpRequest request) {
        return request.getMethod() == null || isBlank(request.getMethod().getValue()) || request.getMethod().getValue().equalsIgnoreCase("GET");
    }

    private String getUri(HttpRequest request) {
        String uri = new MockServerHttpRequestToFullHttpRequest(mockServerLogger, null).getURI(request, null);
        String path = request.getPath() != null ? request.getPath().getValue() : null;
        String query = uri;
        if (path != null && uri.startsWith(path)) {
            // getURI appends the query to the path verbatim, so what follows the path is the query as it is sent today
            query = uri.substring(path.length());
        } else {
            path = "";
        }
        path = encodePath(path);
        if (isBlank(path) && isBlank(query)) {
            path = "/";
        } else if (!Strings.CS.startsWith(path, "/")) {
            path = "/" + path;
        }
        return path + query;
    }

    /**
     * Percent-encode every byte of the UTF-8 path that is not an RFC 3986 path character, leaving '/' alone. A '%'
     * that already starts a valid escape is kept: Netty keeps a received path encoded, so re-encoding it would turn
     * {@code %2F} into {@code %252F}. Servlet and API paths are decoded, so a literal %XX in them is the one ambiguous case.
     */
    private static String encodePath(String path) {
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length + 16);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            if (isPathCharacter(b) || (b == '%' && i + 2 < bytes.length && isHexDigit(bytes[i + 1]) && isHexDigit(bytes[i + 2]))) {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(HEX_DIGITS[b >> 4]).append(HEX_DIGITS[b & 0xF]);
            }
        }
        return encoded.toString();
    }

    private static boolean isPathCharacter(int b) {
        return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9') || "/-._~!$&'()*+,;=:@".indexOf(b) >= 0;
    }

    private static boolean isHexDigit(byte b) {
        return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
    }

    private String getHostAndPort(HttpRequest request, InetSocketAddress remoteAddress) {
        String host = request.getFirstHeader("Host");
        if (isBlank(host)) {
            host = remoteAddress.getHostName() + ":" + remoteAddress.getPort();
        }
        return host;
    }

    private String getCookieHeader(HttpRequest request) {
        List<Cookie> cookies = new ArrayList<Cookie>();
        for (org.mockserver.model.Cookie cookie : request.getCookieList()) {
            cookies.add(new DefaultCookie(cookie.getName().getValue(), cookie.getValue().getValue()));
        }
        if (cookies.size() > 0) {
            return " -H " + singleQuote(COOKIE + ": " + ClientCookieEncoder.LAX.encode(cookies));
        } else {
            return "";
        }
    }

    /**
     * A value written as it is when it holds only characters no POSIX shell treats specially, and otherwise
     * single-quoted, so an ordinary method such as {@code POST} reads as before.
     */
    private static String shellWord(String value) {
        return SHELL_SAFE_WORD.matcher(value).matches() ? value : singleQuote(value);
    }

    /**
     * Wrap a value so it is safe to embed inside a shell command as a single-quoted string.
     * Uses the standard POSIX idiom: terminate the quoted string, emit an escaped literal
     * single quote ({@code '\''}) for each embedded {@code '}, then resume the quoted string.
     * Everything else (including {@code "}, {@code \}, {@code `} and {@code $}) is literal
     * inside single quotes, so no further escaping is required.
     */
    private static String singleQuote(String value) {
        if (value == null) {
            value = "";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
