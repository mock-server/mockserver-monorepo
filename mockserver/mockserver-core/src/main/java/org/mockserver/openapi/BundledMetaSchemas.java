package org.mockserver.openapi;

import org.apache.commons.lang3.StringUtils;

import javax.annotation.Nullable;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CacheRequest;
import java.net.CacheResponse;
import java.net.ResponseCache;
import java.net.SecureCacheResponse;
import java.net.URI;
import java.net.URLConnection;
import java.security.Principal;
import java.security.cert.Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Serves swagger-parser's fetch of a standard JSON Schema meta-schema, such as the draft-04 one MockServer's own spec
 * refers to, from the copy the JSON Schema validator bundles, so no connection is opened. {@code HttpURLConnection} asks
 * the default {@link ResponseCache} before it connects; this one answers only on a thread parsing a spec, and only
 * for documents byte-identical to json-schema.org's, passing everything else to the cache it wraps. It wraps the default
 * cache the first time it parses a spec loaded from a URL, file or classpath location, or an inline spec whose text
 * contains {@code json-schema.org}, a <code>&#92;u</code>, <code>&#92;x</code> or <code>&#92;U</code> escape, or an
 * escaped line break, and is never removed; from then on every parse is served. Before that, an inline spec that
 * reaches a meta-schema only through a document it fetches still fetches it, as does a connection with caches off.
 */
final class BundledMetaSchemas extends ResponseCache {

    // the vocabulary documents of 2019-09 and 2020-12 are not served: the bundled copies differ from json-schema.org's
    private static final Set<String> BUNDLED_PATHS = Set.of(
        "/draft-04/schema", "/draft-06/schema", "/draft-07/schema", "/draft/2019-09/schema", "/draft/2020-12/schema"
    );
    private static final Map<String, Optional<byte[]>> CONTENT = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> PARSING = new ThreadLocal<>();
    // the JSON and YAML escapes that can spell a host character, and YAML's escaped line break, which joins two lines
    private static final Pattern STRING_ESCAPE = Pattern.compile("\\\\[uxU\\r\\n]");

    private final ResponseCache wrapped;

    private BundledMetaSchemas(@Nullable ResponseCache wrapped) {
        this.wrapped = wrapped;
    }

    /**
     * Runs {@code parse} with the bundled meta-schemas served to every fetch it makes on this thread, once the wrapper is
     * installed. It is installed only for a spec that could refer to one: a location's documents cannot be known before
     * they are read, but an inline spec's text can.
     */
    static <T> T whileParsing(@Nullable String specUrlOrPayload, Supplier<T> parse) {
        if (mayReferToMetaSchema(specUrlOrPayload)) {
            install();
        }
        Boolean outer = PARSING.get();
        PARSING.set(Boolean.TRUE);
        try {
            return parse.get();
        } finally {
            if (outer != null) {
                PARSING.set(outer);
            } else {
                PARSING.remove();
            }
        }
    }

    static boolean mayReferToMetaSchema(@Nullable String specUrlOrPayload) {
        return specUrlOrPayload != null
            && (OpenAPIParser.isSpecUrl(specUrlOrPayload) || StringUtils.containsIgnoreCase(specUrlOrPayload, "json-schema.org")
            || STRING_ESCAPE.matcher(specUrlOrPayload).find());
    }

    private static synchronized void install() {
        ResponseCache current = ResponseCache.getDefault();
        if (!(current instanceof BundledMetaSchemas)) {
            ResponseCache.setDefault(new BundledMetaSchemas(current));
        }
    }

    /**
     * The bundled copy of the document at {@code uri}, or empty when it is not one of the meta-schemas served or no copy
     * is on the classpath. The fragment is ignored, as it is never sent to the server.
     */
    static Optional<byte[]> bundledContent(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
            || !"json-schema.org".equalsIgnoreCase(uri.getHost())
            || uri.getRawUserInfo() != null || uri.getRawQuery() != null
            || !(uri.getPort() == -1 || uri.getPort() == (scheme.equalsIgnoreCase("http") ? 80 : 443))
            || !BUNDLED_PATHS.contains(uri.getRawPath())) {
            return Optional.empty();
        }
        return CONTENT.computeIfAbsent(uri.getRawPath(), BundledMetaSchemas::readResource);
    }

    private static Optional<byte[]> readResource(String path) {
        // the JSON Schema validator bundles each meta-schema at its json-schema.org path from the classpath root
        try (InputStream resource = BundledMetaSchemas.class.getClassLoader().getResourceAsStream(path.substring(1))) {
            return resource == null ? Optional.empty() : Optional.of(resource.readAllBytes());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    @Override
    public CacheResponse get(URI uri, String requestMethod, Map<String, List<String>> requestHeaders) throws IOException {
        if (Boolean.TRUE.equals(PARSING.get()) && "GET".equals(requestMethod)) {
            Optional<byte[]> content = bundledContent(uri);
            if (content.isPresent()) {
                return new BundledResponse(content.get());
            }
        }
        return wrapped != null ? wrapped.get(uri, requestMethod, requestHeaders) : null;
    }

    @Override
    public CacheRequest put(URI uri, URLConnection connection) throws IOException {
        return wrapped != null ? wrapped.put(uri, connection) : null;
    }

    /**
     * {@code HttpsURLConnection} only uses a cached response that is a {@link SecureCacheResponse}; no TLS session
     * exists, so it has no cipher suite or certificates.
     */
    private static final class BundledResponse extends SecureCacheResponse {

        private final byte[] content;

        private BundledResponse(byte[] content) {
            this.content = content;
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            // the status line has a null key
            Map<String, List<String>> headers = new HashMap<>();
            headers.put(null, List.of("HTTP/1.1 200 OK"));
            headers.put("Content-Type", List.of("application/schema+json"));
            return headers;
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(content);
        }

        @Override
        public String getCipherSuite() {
            return null;
        }

        @Override
        public List<Certificate> getLocalCertificateChain() {
            return null;
        }

        @Override
        public List<Certificate> getServerCertificateChain() throws SSLPeerUnverifiedException {
            throw new SSLPeerUnverifiedException("served from the bundled copy, with no TLS session");
        }

        @Override
        public Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
            throw new SSLPeerUnverifiedException("served from the bundled copy, with no TLS session");
        }

        @Override
        public Principal getLocalPrincipal() {
            return null;
        }
    }
}
