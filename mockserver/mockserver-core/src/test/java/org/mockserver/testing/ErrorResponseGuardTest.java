package org.mockserver.testing;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Build-time guard: an error response is built by {@code org.mockserver.error.MockServerError}, nowhere else.
 * <p>
 * It counts, in every module's main sources outside {@code org/mockserver/error}, each way of answering with an error
 * by hand: a 4xx or 5xx written with a body, a 4xx or 5xx response built with {@code withStatusCode}, an
 * {@code "error"} JSON field, and an exception's message put in a response. Each file may have at most the count
 * {@link #ALLOWED} gives it, and exactly that many, so the list can only shrink: fixing a site means lowering its
 * count, and a new site fails the build. {@link #MAX_TOTAL} is the sum of the list and may only be lowered.
 * <p>
 * A textual check: a site split across lines is matched up to the end of its statement. Not seen: a status held in
 * a variable ({@code withStatusCode(status)}), a status or message passed through a helper method first, and an
 * error body built by a helper outside the patterns below.
 */
public class ErrorResponseGuardTest {

    private static final Path MODULES_ROOT = Paths.get("..");
    private static final String ERROR_PACKAGE = "org/mockserver/error/";
    private static final String ERROR_STATUSES = "(?:BAD_REQUEST|UNAUTHORIZED|FORBIDDEN|NOT_FOUND|METHOD_NOT_ALLOWED|NOT_ACCEPTABLE|CONFLICT|GONE|"
        + "REQUEST_ENTITY_TOO_LARGE|UNSUPPORTED_MEDIA_TYPE|UNPROCESSABLE_ENTITY|PRECONDITION_FAILED|EXPECTATION_FAILED|TOO_MANY_REQUESTS|"
        + "INTERNAL_SERVER_ERROR|NOT_IMPLEMENTED|BAD_GATEWAY|SERVICE_UNAVAILABLE|GATEWAY_TIMEOUT|REQUEST_TIMEOUT)";

    enum Site {
        ERROR_STATUS_WITH_BODY("a 4xx or 5xx written with a body", Pattern.compile("writeResponse\\(\\s*[\\w.()]+\\s*,\\s*(?:HttpResponseStatus\\.)?" + ERROR_STATUSES + "\\s*,")),
        ERROR_STATUS_RESPONSE("a 4xx or 5xx response built by hand", Pattern.compile("withStatusCode\\(\\s*(?:(?:HttpResponseStatus\\.|HttpStatusCode\\.)?(?:" + ERROR_STATUSES + "|[A-Z_]+_[45]\\d\\d)\\.code\\(\\)|[45]\\d\\d|HttpResponseStatus\\.valueOf\\(\\s*[45]\\d\\d\\s*\\)\\.code\\(\\))\\s*\\)")),
        NOT_FOUND_RESPONSE("a 404 built with notFoundResponse()", Pattern.compile("\\bnotFoundResponse\\(\\)")),
        NETTY_ERROR_RESPONSE("a 4xx or 5xx Netty response built by hand", Pattern.compile("new DefaultFullHttpResponse\\([^;]*?\\b(?:HttpResponseStatus\\.)?" + ERROR_STATUSES + "\\b|HttpResponseStatus\\.valueOf\\(\\s*[45]\\d\\d\\b")),
        ERROR_FIELD("an \"error\" JSON field", Pattern.compile("(?:put|set)\\(\\s*\"error\"\\s*,|(?:singletonMap|Map\\.of)\\(\\s*\"error\"|\"\\{\\\\\"error\\\\\"")),
        EXCEPTION_TEXT("an exception's message in a response", Pattern.compile("(?:writeResponse|withBody|withReasonPhrase|errorJson|DefaultFullHttpResponse|Map\\.of|singletonMap|(?:put|set)\\(\\s*\"(?:message|error|detail|reason)\"\\s*,)"
            + "[^;{}]*?\\w\\.get(?:Localized)?Message\\(\\)"));

        private final String description;
        private final Pattern pattern;

        Site(String description, Pattern pattern) {
            this.description = description;
            this.pattern = pattern;
        }
    }

    /**
     * Sites that are not MockServer's own errors, by file (as {@code <module>/<path from src/main/java>}) and kind, each
     * under the reason it stays: a protocol mock answering in its protocol's own error shape, a user's mock response, the
     * data plane's empty 404, or an operation still pending. An error of MockServer's own is built with
     * {@code MockServerError}.
     */
    private static final Map<String, Map<Site, Integer>> ALLOWED = new TreeMap<>();

    static {
        // a mocked protocol answering in its own error shape: OAuth 2.0 and OIDC, SAML, the LLM provider APIs, a CRUD
        // resource, MCP, HTTP CONNECT and MASQUE, WebSocket and HTTP upgrade, and HTTP/1.1 framing
        allow("mockserver-client-java/org/mockserver/client/LlmFailoverBuilder.java", Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/codec/CoalescingHttpObjectAggregator.java", Site.NETTY_ERROR_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/codec/UrlEncodedFormBody.java", Site.ERROR_STATUS_RESPONSE, 2, Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/llm/LlmContentFilterBodies.java", Site.ERROR_FIELD, 2);
        allow("mockserver-core/org/mockserver/llm/LlmErrorBodies.java", Site.ERROR_FIELD, 3);
        allow("mockserver-core/org/mockserver/llm/LlmErrorBody.java", Site.ERROR_FIELD, 9);
        allow("mockserver-core/org/mockserver/llm/codec/EmbeddingWire.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1, Site.EXCEPTION_TEXT, 6);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpLlmResponseActionHandler.java", Site.ERROR_STATUS_RESPONSE, 6, Site.ERROR_FIELD, 9);
        allow("mockserver-core/org/mockserver/mock/action/http/LlmCostBudgetMonitor.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/mock/crud/CrudActionHandler.java", Site.ERROR_STATUS_RESPONSE, 19, Site.ERROR_FIELD, 19);
        allow("mockserver-core/org/mockserver/oidc/OidcAuthorizationCodeCallback.java", Site.ERROR_STATUS_RESPONSE, 2, Site.ERROR_FIELD, 2);
        allow("mockserver-core/org/mockserver/oidc/OidcDeviceAuthorizationCallback.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/oidc/OidcDiscoveryCallback.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/oidc/OidcIntrospectionCallback.java", Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/oidc/OidcTokenCallback.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 2);
        allow("mockserver-core/org/mockserver/oidc/OidcUserinfoCallback.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/saml/SamlSloCallback.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/saml/SamlSsoCallback.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/dashboard/DashboardWebSocketHandler.java", Site.NETTY_ERROR_RESPONSE, 1, Site.ERROR_FIELD, 1, Site.EXCEPTION_TEXT, 1);
        allow("mockserver-netty/org/mockserver/netty/http3/Http3ConnectUdpHandler.java", Site.ERROR_FIELD, 1);
        allow("mockserver-netty/org/mockserver/netty/http3/Http3MockServerHandler.java", Site.ERROR_FIELD, 1);
        allow("mockserver-netty/org/mockserver/netty/mcp/McpToolErrors.java", Site.ERROR_FIELD, 1, Site.EXCEPTION_TEXT, 1);
        allow("mockserver-netty/org/mockserver/netty/proxy/connect/HttpConnectHandler.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/netty/proxy/relay/LoopbackHttp1ResponseErrorHandler.java", Site.NETTY_ERROR_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/netty/unification/PortUnificationHandler.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/netty/websocketregistry/CallbackWebSocketServerHandler.java", Site.NETTY_ERROR_RESPONSE, 1);
        // a response an expectation configures, in test code, benchmarks and imports: the user's mock, not MockServer's error
        allow("mockserver-benchmark/org/mockserver/benchmark/EarlyExpectationBenchmark.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-benchmark/org/mockserver/benchmark/ExpectationActionResolutionBenchmark.java", Site.ERROR_STATUS_RESPONSE, 2);
        allow("mockserver-core/org/mockserver/imports/MountebankImporter.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/callback/PrecannedTestExpectationResponseCallback.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractBasicMockingIntegrationTest.java", Site.ERROR_STATUS_RESPONSE, 4, Site.NOT_FOUND_RESPONSE, 4);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractBasicMockingSameJVMIntegrationTest.java", Site.NOT_FOUND_RESPONSE, 2);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractControlPlaneIntegrationTest.java", Site.ERROR_STATUS_RESPONSE, 3, Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractExtendedMockingIntegrationTest.java", Site.ERROR_STATUS_RESPONSE, 32, Site.NOT_FOUND_RESPONSE, 10);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractExtendedSameJVMMockingIntegrationTest.java", Site.NOT_FOUND_RESPONSE, 2);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractPackagingSmokeTest.java", Site.ERROR_STATUS_RESPONSE, 3);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/mock/AbstractTransportAgnosticSemanticsIntegrationTest.java", Site.ERROR_STATUS_RESPONSE, 12, Site.NOT_FOUND_RESPONSE, 2);
        allow("mockserver-integration-testing/org/mockserver/testing/integration/proxy/AbstractProxyIntegrationTest.java", Site.ERROR_STATUS_RESPONSE, 3);
        // the data plane: the empty 404 for a request nothing answers, which stays as it is (errors.html#data_plane),
        // and its other answers
        allow("mockserver-core/org/mockserver/authentication/DataPlaneAuthenticationGate.java", Site.ERROR_STATUS_RESPONSE, 2);
        allow("mockserver-core/org/mockserver/closurecallback/websocketregistry/WebSocketClientRegistry.java", Site.ERROR_STATUS_RESPONSE, 2, Site.EXCEPTION_TEXT, 2);
        allow("mockserver-core/org/mockserver/closurecallback/websocketregistry/WebSocketResponseCallback.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/extension/DataPlaneHooks.java", Site.ERROR_STATUS_RESPONSE, 2);
        allow("mockserver-core/org/mockserver/metrics/MetricsHandler.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpActionHandler.java", Site.ERROR_STATUS_RESPONSE, 21, Site.NOT_FOUND_RESPONSE, 9, Site.ERROR_FIELD, 3, Site.EXCEPTION_TEXT, 4);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpForwardAction.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpForwardValidateActionHandler.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpResponseClassCallbackActionHandler.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/mock/action/http/HttpResponseTemplateActionHandler.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/mock/action/http/WebSocketProxyRelayHandler.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/model/HttpResponse.java", Site.ERROR_STATUS_RESPONSE, 2, Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/responsewriter/ResponseWriter.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/responsewriter/TransformingWrites.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-core/org/mockserver/servlet/ServletDataPlaneAuthentication.java", Site.ERROR_STATUS_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/dashboard/DashboardHandler.java", Site.NOT_FOUND_RESPONSE, 3);
        allow("mockserver-netty/org/mockserver/netty/OpenAPISpecHandler.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/netty/http3/Http3GrpcResponseWriter.java", Site.NOT_FOUND_RESPONSE, 1);
        allow("mockserver-netty/org/mockserver/netty/http3/Http3ResponseWriter.java", Site.NOT_FOUND_RESPONSE, 1);
        // operations still pending, and verdicts, which are results rather than errors
        allow("mockserver-core/org/mockserver/async/AsyncApiControlPlaneRegistry.java", Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/llm/analysis/AgentRunChecks.java", Site.ERROR_FIELD, 1);
        allow("mockserver-core/org/mockserver/mock/HttpState.java", Site.ERROR_STATUS_WITH_BODY, 3, Site.ERROR_STATUS_RESPONSE, 19, Site.ERROR_FIELD, 19, Site.EXCEPTION_TEXT, 2);
        allow("mockserver-core/org/mockserver/templates/TemplateDryRun.java", Site.ERROR_FIELD, 2);
        allow("mockserver-netty/org/mockserver/netty/mcp/McpToolRegistry.java", Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 2, Site.EXCEPTION_TEXT, 3);
        // MockServer's last-resort writer, and its readiness and overload answers
        allow("mockserver-core/org/mockserver/extension/ExtensionAdminRoutes.java", Site.ERROR_STATUS_RESPONSE, 2);
        allow("mockserver-core/org/mockserver/responsewriter/ControlPlaneFailureResponse.java", Site.ERROR_STATUS_WITH_BODY, 2, Site.ERROR_STATUS_RESPONSE, 1, Site.EXCEPTION_TEXT, 1);
        allow("mockserver-netty/org/mockserver/netty/HttpRequestHandler.java", Site.ERROR_STATUS_WITH_BODY, 1, Site.ERROR_STATUS_RESPONSE, 1, Site.ERROR_FIELD, 1);
    }

    /**
     * The sum of {@link #ALLOWED}; lower it when a site is fixed, never raise it.
     */
    private static final int MAX_TOTAL = 318;

    @Test
    public void shouldBuildErrorResponsesOnlyWithTheSharedBuilder() throws IOException {
        List<Path> sources = mainSources();
        assertThat("must scan a representative source tree", sources.size(), greaterThan(500));

        Map<String, Map<Site, Integer>> found = new TreeMap<>();
        for (Path source : sources) {
            String relative = MODULES_ROOT.relativize(source).toString().replace('\\', '/');
            if (relative.contains("/src/main/java/" + ERROR_PACKAGE)) {
                continue;
            }
            String key = relative.replace("/src/main/java/", "/");
            String code = stripCommentsAndKeepStrings(new String(Files.readAllBytes(source), StandardCharsets.UTF_8));
            for (Site site : Site.values()) {
                int count = count(site.pattern, code);
                if (count > 0) {
                    found.computeIfAbsent(key, k -> new EnumMap<>(Site.class)).put(site, count);
                }
            }
        }

        List<String> problems = new ArrayList<>();
        Set<String> files = new TreeSet<>(found.keySet());
        files.addAll(ALLOWED.keySet());
        for (String file : files) {
            for (Site site : Site.values()) {
                int actual = found.getOrDefault(file, Collections.emptyMap()).getOrDefault(site, 0);
                int allowed = ALLOWED.getOrDefault(file, Collections.emptyMap()).getOrDefault(site, 0);
                if (actual > allowed) {
                    problems.add(file + ": " + actual + " x " + site.description + ", only " + allowed + " allowed - build the error with MockServerError");
                } else if (actual < allowed) {
                    problems.add(file + ": " + actual + " x " + site.description + ", " + allowed + " allowed - lower its count in ALLOWED and MAX_TOTAL");
                }
            }
        }
        assertThat("error responses built outside MockServerError:\n" + String.join("\n", problems) + "\n\nthe list as it is now:\n" + asCode(found), problems, is(empty()));
        int total = ALLOWED.values().stream().flatMap(counts -> counts.values().stream()).mapToInt(Integer::intValue).sum();
        assertThat("MAX_TOTAL must be the sum of ALLOWED, and may only be lowered", total, is(MAX_TOTAL));
    }

    @Test
    public void shouldFindEachKindOfSite() {
        assertThat(count(Site.ERROR_STATUS_WITH_BODY.pattern, "responseWriter.writeResponse(request, BAD_REQUEST, message, \"text/plain\");"), is(1));
        assertThat(count(Site.ERROR_STATUS_WITH_BODY.pattern, "responseWriter.writeResponse(\n  request,\n  NOT_FOUND,\n  body, type);"), is(1));
        assertThat(count(Site.ERROR_STATUS_WITH_BODY.pattern, "responseWriter.writeResponse(request, NOT_FOUND);"), is(0));
        assertThat(count(Site.ERROR_STATUS_WITH_BODY.pattern, "responseWriter.writeResponse(request, OK, body, type);"), is(0));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(BAD_REQUEST.code()).withBody(x)"), is(1));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(503)"), is(1));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(201)"), is(0));
        assertThat(count(Site.ERROR_FIELD.pattern, "node.put(\"error\", message)"), is(1));
        assertThat(count(Site.ERROR_FIELD.pattern, "Collections.singletonMap(\"error\", message)"), is(1));
        assertThat(count(Site.ERROR_FIELD.pattern, ".withBody(\"{\\\"error\\\":\\\"x\\\"}\")"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, ".withBody(errorJson(e.getMessage()))"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "writeResponse(request, BAD_REQUEST, iae.getMessage(), type)"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "writeResponse(request, response); log(e.getMessage());"), is(0));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(HttpStatusCode.BAD_REQUEST_400.code())"), is(1));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(SERVICE_UNAVAILABLE_503.code())"), is(1));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(HttpResponseStatus.valueOf(422).code())"), is(1));
        assertThat(count(Site.ERROR_STATUS_RESPONSE.pattern, "response().withStatusCode(OK_200.code())"), is(0));
        assertThat(count(Site.NOT_FOUND_RESPONSE.pattern, "return notFoundResponse().withBody(\"gone\");"), is(1));
        assertThat(count(Site.NETTY_ERROR_RESPONSE.pattern, "new DefaultFullHttpResponse(HTTP_1_1, BAD_GATEWAY, content)"), is(1));
        assertThat(count(Site.NETTY_ERROR_RESPONSE.pattern, "ctx.write(HttpResponseStatus.valueOf(422))"), is(1));
        assertThat(count(Site.NETTY_ERROR_RESPONSE.pattern, "new DefaultFullHttpResponse(HTTP_1_1, OK, content)"), is(0));
        assertThat(count(Site.ERROR_FIELD.pattern, "node.set(\"error\", details)"), is(1));
        assertThat(count(Site.ERROR_FIELD.pattern, "Map.of(\"error\", reason)"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "node.put(\"message\", failure.getMessage())"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "Map.of(\"error\", e.getLocalizedMessage())"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "new DefaultFullHttpResponse(HTTP_1_1, BAD_REQUEST, wrap(ioe.getMessage()))"), is(1));
        assertThat(count(Site.EXCEPTION_TEXT.pattern, "response().withStatusCode(status).withBody(ioe.getMessage())"), is(1));
        assertThat(stripCommentsAndKeepStrings("a // writeResponse(r, BAD_REQUEST, x, y);\nb /* withStatusCode(500) */ c \"// kept\""), is("a \nb  c \"// kept\""));
    }

    private static int count(Pattern pattern, String code) {
        Matcher matcher = pattern.matcher(code);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static String asCode(Map<String, Map<Site, Integer>> found) {
        StringBuilder code = new StringBuilder();
        int total = 0;
        for (Map.Entry<String, Map<Site, Integer>> file : found.entrySet()) {
            code.append("        allow(\"").append(file.getKey()).append('"');
            for (Map.Entry<Site, Integer> site : file.getValue().entrySet()) {
                code.append(", Site.").append(site.getKey().name()).append(", ").append(site.getValue());
                total += site.getValue();
            }
            code.append(");\n");
        }
        return code.append("        MAX_TOTAL = ").append(total).toString();
    }

    private static void allow(String file, Object... siteAndCount) {
        Map<Site, Integer> counts = new EnumMap<>(Site.class);
        for (int i = 0; i < siteAndCount.length; i += 2) {
            counts.put((Site) siteAndCount[i], (Integer) siteAndCount[i + 1]);
        }
        ALLOWED.put(file, counts);
    }

    private static List<Path> mainSources() throws IOException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(MODULES_ROOT)) {
            for (Path module : modules.filter(Files::isDirectory).collect(Collectors.toList())) {
                Path main = module.resolve(Paths.get("src", "main", "java"));
                if (Files.isDirectory(main)) {
                    try (Stream<Path> files = Files.walk(main)) {
                        files.filter(file -> file.toString().endsWith(".java")).forEach(sources::add);
                    }
                }
            }
        }
        return sources;
    }

    // removes // and /* */ comments, leaving string and character literals as they are
    static String stripCommentsAndKeepStrings(String code) {
        StringBuilder out = new StringBuilder(code.length());
        int i = 0;
        while (i < code.length()) {
            char c = code.charAt(i);
            if (c == '"' || c == '\'') {
                int end = i + 1;
                if (c == '"' && code.startsWith("\"\"\"", i)) {
                    int close = code.indexOf("\"\"\"", i + 3);
                    end = close < 0 ? code.length() : close + 3;
                } else {
                    while (end < code.length() && code.charAt(end) != c && code.charAt(end) != '\n') {
                        end += code.charAt(end) == '\\' ? 2 : 1;
                    }
                    end = Math.min(code.length(), end + 1);
                }
                out.append(code, i, end);
                i = end;
            } else if (code.startsWith("//", i)) {
                int end = code.indexOf('\n', i);
                i = end < 0 ? code.length() : end;
            } else if (code.startsWith("/*", i)) {
                int end = code.indexOf("*/", i + 2);
                i = end < 0 ? code.length() : end + 2;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
