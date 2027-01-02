package org.mockserver.mock;

import com.google.common.annotations.VisibleForTesting;
import org.mockserver.authentication.AuthenticationException;
import org.mockserver.authentication.AuthenticationHandler;
import org.mockserver.authentication.ControlPlaneAuthenticationHandlerFactory;
import org.mockserver.authentication.ProxyAuthenticationValidator;
import org.mockserver.authentication.authorization.ControlPlaneNamespaceBinding;
import org.mockserver.cache.WeightedLRUCache;
import org.mockserver.closurecallback.websocketregistry.LocalCallbackRegistry;
import org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry;
import org.mockserver.configuration.AsyncMqttSsl;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.configuration.ControlPlaneAuthenticationSettings;
import org.mockserver.cors.CORSHeaders;
import org.mockserver.file.FileStore;
import org.mockserver.grpc.GrpcProtoDescriptorStore;
import org.mockserver.grpc.GrpcProtoFileCompiler;
import org.mockserver.llm.ParsedConversation;
import org.mockserver.llm.ParsedMessage;
import org.mockserver.llm.StructuredOutputTemplate;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.mock.crud.CrudActionHandler;
import org.mockserver.mock.crud.CrudDataStore;
import org.mockserver.mock.crud.CrudDispatcher;
import org.mockserver.filters.TransportHeaderFilter;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.matchers.HttpRequestMatcher;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.memory.MemoryMonitoring;
import org.mockserver.metrics.Metrics;
import org.mockserver.mock.listeners.MockServerMatcherNotifier.Cause;
import org.mockserver.model.*;
import org.mockserver.openapi.OpenAPIConverter;
import org.mockserver.openapi.OpenAPILoadProblems;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.persistence.ExpectationFileSystemPersistence;
import org.mockserver.persistence.RecordedBodyFileExtractor;
import org.mockserver.persistence.RecordedExpectationPostProcessor;
import org.mockserver.proxyconfiguration.InetAddressValidator;
import org.mockserver.persistence.ExpectationFileWatcher;
import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.error.RequestErrors;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.*;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.java.ExpectationToJavaSerializer;
import org.mockserver.serialization.model.ConfigurationDTO;
import org.mockserver.serialization.YamlToJsonConverter;
import org.mockserver.server.initialize.ExpectationInitializerLoader;
import org.mockserver.cluster.ClusterFanIn;
import org.mockserver.cluster.ClusterFanInException;
import org.mockserver.cluster.HttpClusterPeerAccessor;
import org.mockserver.state.InvalidationListener;
import org.mockserver.state.StateBackend;
import org.mockserver.state.StateBackendFactory;
import org.mockserver.time.TimeService;
import org.mockserver.uuid.UUIDService;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.verify.Verification;
import org.mockserver.verify.VerificationSequence;
import org.mockserver.verify.VerificationTimes;
import org.slf4j.event.Level;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE;
import static io.netty.handler.codec.http.HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD;
import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static io.netty.handler.codec.http.HttpHeaderNames.ORIGIN;
import static io.netty.handler.codec.http.HttpHeaderNames.WWW_AUTHENTICATE;
import static io.netty.handler.codec.http.HttpResponseStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.commons.lang3.StringUtils.*;
import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.log.model.LogEntry.LogMessageType.CLEARED;
import static org.mockserver.log.model.LogEntry.LogMessageType.RETRIEVED;
import static org.mockserver.log.model.LogEntryMessages.FORWARD_FAILURE_MESSAGE_FORMAT;
import static org.mockserver.log.model.LogEntryMessages.RECEIVED_REQUEST_MESSAGE_FORMAT;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.openapi.OpenAPIParser.OPEN_API_LOAD_ERROR;
import static org.mockserver.responsewriter.ControlPlaneFailureResponse.isClientError;
import static org.slf4j.event.Level.TRACE;

/**
 * @author jamesdbloom
 */
public class HttpState {

    public static final String LOG_SEPARATOR = NEW_LINE + "------------------------------------" + NEW_LINE;
    public static final String PATH_PREFIX = "/mockserver";
    private static final String PATH_PREFIX_SLASH = PATH_PREFIX + "/";
    private static final String BASIC_CHALLENGE = "Basic realm=\"MockServer control plane\", charset=\"UTF-8\"";

    // Every control-plane route lives under PATH_PREFIX but also accepts a bare-path alias without
    // it (legacy), so this gate over-approximates both forms as a cheap per-request fast reject.
    // The dispatch chains stay the real routers: returning true is always safe, returning false for
    // a real control-plane path is the only error. A new route MUST add its bare alias here (or its
    // bare prefix below) - ControlPlaneGateCoverageTest derives the expected set from the routing
    // source, so omitting it fails the build.
    private static final Set<String> CONTROL_PLANE_BARE_ALIASES = Set.of(
        "/asyncapi",
        "/asyncapi/http",
        "/asyncapi/verify",
        "/audit",
        "/baseline/compare",
        "/bind",
        "/breakpoint/matcher",
        "/breakpoint/matcher/clear",
        "/breakpoint/matcher/remove",
        "/breakpoint/matchers",
        "/cassettes",
        "/chaosExperiment",
        "/chaosExperiment/history",
        "/chaosExperiment/profiles",
        "/clear",
        "/clock",
        "/cluster",
        "/config",
        "/configuration",
        "/contractTest",
        "/crud",
        "/debugMismatch",
        "/diff",
        "/drift",
        "/drift/clear",
        "/expectation",
        "/explainUnmatched",
        "/files/delete",
        "/files/list",
        "/files/retrieve",
        "/files/store",
        "/generateExpectation",
        "/graphql",
        "/grpc/clear",
        "/grpc/descriptors",
        "/grpc/health",
        "/grpc/services",
        "/grpcChaos",
        "/http3status",
        "/import",
        "/llm/diffRuns",
        "/llm/optimisationReport",
        "/loadScenario",
        "/loadScenario/generateFromOpenAPI",
        "/loadScenario/generateFromRecording",
        "/loadScenario/start",
        "/loadScenario/stop",
        "/logEntryBody",
        "/mode",
        "/oidc",
        "/openapi",
        "/pact",
        "/pact/import",
        "/pact/verify",
        "/preemption",
        "/proxyConfiguration",
        "/ready",
        "/recordings/promote",
        "/replay",
        "/reset",
        "/retrieve",
        "/saml",
        "/scenario",
        "/scim",
        "/serviceChaos",
        "/status",
        "/stop",
        "/tcpChaos",
        "/trafficValidate",
        "/verify",
        "/verifySequence",
        "/verifySLO",
        "/wasm/modules",
        "/wasm/test",
        "/wsdl"
    );

    // Bare prefixes of control-plane {name}-style routes (their prefixed forms are covered by
    // PATH_PREFIX_SLASH). Kept separate from the exact-alias set because they match by prefix.
    private static final String[] CONTROL_PLANE_BARE_PREFIXES = {
        "/scenario/", "/loadScenario/", "/chaosExperiment/profiles/", "/chaosExperiment/apply/"
    };

    // The methods the control plane serves on each bare alias, so a CORS preflight is decided by the
    // same routing as the request it precedes. ControlPlaneGateCoverageTest keeps it complete.
    private static final Map<String, Set<String>> CONTROL_PLANE_BARE_ROUTE_METHODS = Map.ofEntries(
        Map.entry("/asyncapi", Set.of("GET", "PUT")),
        Map.entry("/asyncapi/http", Set.of("PUT")),
        Map.entry("/asyncapi/verify", Set.of("PUT")),
        Map.entry("/audit", Set.of("GET")),
        Map.entry("/baseline/compare", Set.of("PUT")),
        Map.entry("/bind", Set.of("PUT")),
        Map.entry("/breakpoint/matcher", Set.of("PUT")),
        Map.entry("/breakpoint/matcher/clear", Set.of("PUT")),
        Map.entry("/breakpoint/matcher/remove", Set.of("PUT")),
        Map.entry("/breakpoint/matchers", Set.of("GET", "PUT")),
        Map.entry("/cassettes", Set.of("DELETE", "GET", "PUT")),
        Map.entry("/chaosExperiment", Set.of("DELETE", "GET", "PUT")),
        Map.entry("/chaosExperiment/history", Set.of("GET")),
        Map.entry("/chaosExperiment/profiles", Set.of("GET")),
        Map.entry("/clear", Set.of("PUT")),
        Map.entry("/clock", Set.of("GET", "PUT")),
        Map.entry("/cluster", Set.of("GET")),
        Map.entry("/config", Set.of("GET")),
        Map.entry("/configuration", Set.of("GET", "PUT")),
        Map.entry("/contractTest", Set.of("PUT")),
        Map.entry("/crud", Set.of("PUT")),
        Map.entry("/debugMismatch", Set.of("PUT")),
        Map.entry("/diff", Set.of("PUT")),
        Map.entry("/drift", Set.of("GET")),
        Map.entry("/drift/clear", Set.of("PUT")),
        Map.entry("/expectation", Set.of("PUT")),
        Map.entry("/explainUnmatched", Set.of("PUT")),
        Map.entry("/files/delete", Set.of("PUT")),
        Map.entry("/files/list", Set.of("PUT")),
        Map.entry("/files/retrieve", Set.of("PUT")),
        Map.entry("/files/store", Set.of("PUT")),
        Map.entry("/generateExpectation", Set.of("PUT")),
        Map.entry("/graphql", Set.of("PUT")),
        Map.entry("/grpc/clear", Set.of("PUT")),
        Map.entry("/grpc/descriptors", Set.of("PUT")),
        Map.entry("/grpc/health", Set.of("GET", "PUT")),
        Map.entry("/grpc/services", Set.of("PUT")),
        Map.entry("/grpcChaos", Set.of("GET", "PATCH", "PUT")),
        Map.entry("/http3status", Set.of("GET")),
        Map.entry("/import", Set.of("PUT")),
        Map.entry("/llm/diffRuns", Set.of("PUT")),
        Map.entry("/llm/optimisationReport", Set.of("GET")),
        Map.entry("/loadScenario", Set.of("DELETE", "GET", "PUT")),
        Map.entry("/loadScenario/generateFromOpenAPI", Set.of("PUT")),
        Map.entry("/loadScenario/generateFromRecording", Set.of("PUT")),
        Map.entry("/loadScenario/start", Set.of("PUT")),
        Map.entry("/loadScenario/stop", Set.of("PUT")),
        Map.entry("/logEntryBody", Set.of("GET")),
        Map.entry("/mode", Set.of("GET", "PUT")),
        Map.entry("/oidc", Set.of("PUT")),
        Map.entry("/openapi", Set.of("PUT")),
        Map.entry("/pact", Set.of("PUT")),
        Map.entry("/pact/import", Set.of("PUT")),
        Map.entry("/pact/verify", Set.of("PUT")),
        Map.entry("/preemption", Set.of("DELETE", "GET", "PUT")),
        Map.entry("/proxyConfiguration", Set.of("GET")),
        Map.entry("/ready", Set.of("GET")),
        Map.entry("/recordings/promote", Set.of("PUT")),
        Map.entry("/replay", Set.of("PUT")),
        Map.entry("/reset", Set.of("PUT")),
        Map.entry("/retrieve", Set.of("PUT")),
        Map.entry("/saml", Set.of("PUT")),
        Map.entry("/scenario", Set.of("GET")),
        Map.entry("/scim", Set.of("PUT")),
        Map.entry("/serviceChaos", Set.of("GET", "PATCH", "PUT")),
        Map.entry("/status", Set.of("PUT")),
        Map.entry("/stop", Set.of("PUT")),
        Map.entry("/tcpChaos", Set.of("GET", "PATCH", "PUT")),
        Map.entry("/trafficValidate", Set.of("PUT")),
        Map.entry("/verify", Set.of("PUT")),
        Map.entry("/verifySLO", Set.of("PUT")),
        Map.entry("/verifySequence", Set.of("PUT")),
        Map.entry("/wasm/modules", Set.of("DELETE", "GET", "PUT")),
        Map.entry("/wasm/test", Set.of("POST")),
        Map.entry("/wsdl", Set.of("PUT"))
    );
    private static final Map<String, Set<String>> CONTROL_PLANE_BARE_PREFIX_METHODS = Map.of(
        "/scenario/", Set.of("GET", "PUT"),
        "/loadScenario/", Set.of("DELETE", "GET"),
        "/chaosExperiment/profiles/", Set.of("DELETE", "GET", "PUT"),
        "/chaosExperiment/apply/", Set.of("POST")
    );
    // an array, as iterating the map allocates for each path checked
    private static final String[] CONTROL_PLANE_BARE_PREFIX_ROUTES = CONTROL_PLANE_BARE_PREFIX_METHODS.keySet().toArray(new String[0]);
    // Bit (c1 << 7 | c2) is set when some route above opens "/" c1 c2, so isControlPlaneRoute rejects every other
    // path with one table lookup: it runs for each log entry, mocked traffic included. Derived, so it cannot drift.
    private static final long[] CONTROL_PLANE_ROUTE_OPENINGS = controlPlaneRouteOpenings();

    private static long[] controlPlaneRouteOpenings() {
        List<String> routes = new ArrayList<>(List.of(PATH_PREFIX, PATH_PREFIX_SLASH, "/_mockserver_"));
        routes.addAll(CONTROL_PLANE_BARE_ROUTE_METHODS.keySet());
        routes.addAll(CONTROL_PLANE_BARE_PREFIX_METHODS.keySet());
        long[] openings = new long[128 * 128 / 64];
        for (String route : routes) {
            if (route.length() < 3 || route.charAt(0) != '/' || route.charAt(1) >= 128 || route.charAt(2) >= 128) {
                throw new IllegalStateException("control-plane route \"" + route + "\" does not open with \"/\" and two ASCII characters");
            }
            int bit = route.charAt(1) << 7 | route.charAt(2);
            openings[bit >>> 6] |= 1L << bit;
        }
        return openings;
    }

    private static boolean mayBeControlPlaneRoute(String path) {
        if (path.length() < 3 || path.charAt(0) != '/') {
            return false;
        }
        char first = path.charAt(1);
        char second = path.charAt(2);
        if ((first | second) >= 128) {
            return false;
        }
        int bit = first << 7 | second;
        return (CONTROL_PLANE_ROUTE_OPENINGS[bit >>> 6] & 1L << bit) != 0;
    }

    // PUT routes whose handler loads the OpenAPI spec its body names (see mayLoadOpenAPISpec). Every route listed
    // must be one the PUT dispatch always handles.
    /**
     * On a {@code PUT /mockserver/openapi} 201, the number of advisory problems in the specs that loaded; absent when there are none.
     */
    public static final String OPENAPI_LOAD_PROBLEMS_HEADER = "x-mockserver-openapi-load-problems";
    private static final String[] OPENAPI_SPEC_PUT_ROUTES = {"/openapi", "/loadScenario/generateFromOpenAPI"};
    private static final String[] REQUEST_DEFINITION_PUT_ROUTES = {"/expectation", "/verify", "/verifySequence", "/retrieve", "/clear", "/breakpoint/matcher", "/recordings/promote"};

    /**
     * Cheap over-approximating gate: {@code true} if {@code path} could be a control-plane route in
     * either dispatch chain (prefixed under {@link #PATH_PREFIX}, a known bare alias, or a known
     * bare {name}-route prefix). A {@code false} result guarantees the path is data-plane, so the
     * caller can skip the linear route scan. Never returns {@code false} for a real control-plane
     * path; may return {@code true} for a non-route (harmless - the chain then declines it).
     */
    public static boolean isControlPlanePathCandidate(String path) {
        if (path == null) {
            return false;
        }
        if (path.startsWith(PATH_PREFIX_SLASH) || CONTROL_PLANE_BARE_ALIASES.contains(path)) {
            return true;
        }
        for (String prefix : CONTROL_PLANE_BARE_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
    /**
     * Whether a request with this method and path is served by the control plane rather than by
     * expectations: anything under {@link #PATH_PREFIX} or {@code /_mockserver_}, or a bare alias with a
     * method the control plane serves there. A CORS preflight for such a request is answered under the
     * control-plane origin policy, before expectation matching.
     */
    /**
     * {@link #isControlPlaneRoute(String, String)} for a request-target as a transport received it, which may be in
     * absolute form ({@code http://host:port/mockserver/...}): its path is derived exactly as
     * {@code FullHttpRequestToMockServerHttpRequest} derives the path the router dispatches on.
     */
    public static boolean isControlPlaneRequestTarget(String method, String requestTarget) {
        return requestTarget != null && isControlPlaneRoute(method, org.mockserver.url.URLParser.returnPath(requestTarget));
    }

    public static boolean isControlPlaneRoute(String method, String path) {
        return path != null && mayBeControlPlaneRoute(path) && matchesControlPlaneRoute(method, path);
    }

    // a new kind of route here must also be added to controlPlaneRouteOpenings(), or isControlPlaneRoute rejects it
    static boolean matchesControlPlaneRoute(String method, String path) {
        if (path.equals(PATH_PREFIX) || path.startsWith(PATH_PREFIX_SLASH) || path.startsWith("/_mockserver_")) {
            return true;
        }
        if (method == null) {
            return false;
        }
        String upperCaseMethod = method.trim().toUpperCase(java.util.Locale.ROOT);
        Set<String> methods = CONTROL_PLANE_BARE_ROUTE_METHODS.get(path);
        if (methods != null && methods.contains(upperCaseMethod)) {
            return true;
        }
        for (String prefix : CONTROL_PLANE_BARE_PREFIX_ROUTES) {
            if (path.startsWith(prefix) && CONTROL_PLANE_BARE_PREFIX_METHODS.get(prefix).contains(upperCaseMethod)) {
                return true;
            }
        }
        return false;
    }

    private static final ThreadLocal<Integer> LOCAL_PORT = new ThreadLocal<>();
    private static final String LOOP_PREVENTION_HEADER_VALUE_PREFIX = "MockServer_";
    /**
     * The loop-prevention header value a MockServer adds to a proxied request whose path a control plane may serve, so
     * that no MockServer it is forwarded to, by any route, serves it from its control plane.
     */
    public static final String PROXIED_CONTROL_PLANE_PATH_MARKER = LOOP_PREVENTION_HEADER_VALUE_PREFIX + "proxied";
    private final String uniqueLoopPreventionHeaderValue = LOOP_PREVENTION_HEADER_VALUE_PREFIX + UUIDService.getUUID();
    private final MockServerEventLog mockServerLog;
    // The maxWebSocketExpectations actually in force. LocalCallbackRegistry builds its bounded
    // registries lazily and exactly once, so the value handed to it at construction is the one that
    // sizes them for the process lifetime — see applyConfigurationUpdate().
    private final int maxWebSocketExpectationsInForce;
    private final Scheduler scheduler;
    private ExpectationFileSystemPersistence expectationFileSystemPersistence;
    private org.mockserver.persistence.RecordedExpectationFileSystemPersistence recordedExpectationFileSystemPersistence;
    private org.mockserver.persistence.RecordedRequestsFileSystemPersistence recordedRequestsFileSystemPersistence;
    private final OpenRecordedStreams openRecordedStreams = new OpenRecordedStreams();
    private final org.mockserver.mock.action.http.OpenMockedStreams openMockedStreams = new org.mockserver.mock.action.http.OpenMockedStreams();
    private ExpectationFileWatcher expectationFileWatcher;
    // mockserver
    private final RequestMatchers requestMatchers;
    // G10 phase 2a: pluggable state backend (default in-memory, clustered in 2b+)
    private final StateBackend stateBackend;
    // ADV3: persisted, named library of reusable chaos experiment profiles
    private final org.mockserver.mock.action.http.ChaosProfileLibrary chaosProfileLibrary;
    private final org.mockserver.mock.action.http.LoadScenarioRegistry loadScenarioRegistry;
    // T1.9: opt-in cluster verify/retrieve fan-in coordinator (default OFF = per-node)
    private ClusterFanIn clusterFanIn;
    private final Configuration configuration;
    // CORS for dashboard-facing control-plane responses; which origins get it is CORSOriginPolicy's decision.
    private final CORSHeaders corsHeaders;
    private final MockServerLogger mockServerLogger;
    private final WebSocketClientRegistry webSocketClientRegistry;
    // serializers
    private ExpectationIdSerializer expectationIdSerializer;
    private RequestDefinitionSerializer requestDefinitionSerializer;
    private LogEventRequestAndResponseSerializer httpRequestResponseSerializer;
    private ExpectationSerializer expectationSerializer;
    private ExpectationSerializer expectationSerializerThatSerializesBodyDefault;
    private OpenAPIExpectationSerializer openAPIExpectationSerializer;
    private ExpectationToJavaSerializer expectationToJavaSerializer;
    private ExpectationToJavaSerializer recordedExpectationToJavaSerializer;
    private org.mockserver.serialization.code.ExpectationToJavaScriptSerializer expectationToJavaScriptSerializer;
    private org.mockserver.serialization.code.ExpectationToPythonSerializer expectationToPythonSerializer;
    private org.mockserver.serialization.code.ExpectationToGoSerializer expectationToGoSerializer;
    private org.mockserver.serialization.code.ExpectationToCSharpSerializer expectationToCSharpSerializer;
    private org.mockserver.serialization.code.ExpectationToRubySerializer expectationToRubySerializer;
    private org.mockserver.serialization.code.ExpectationToRustSerializer expectationToRustSerializer;
    private org.mockserver.serialization.code.ExpectationToPhpSerializer expectationToPhpSerializer;
    private org.mockserver.serialization.ExpectationExportSerializer expectationExportSerializer;
    private VerificationSerializer verificationSerializer;
    private VerificationSequenceSerializer verificationSequenceSerializer;
    private SloCriteriaSerializer sloCriteriaSerializer;
    private org.mockserver.serialization.LoadScenarioSerializer loadScenarioSerializer;
    private LogEntrySerializer logEntrySerializer;
    private final MemoryMonitoring memoryMonitoring;
    private OpenAPIConverter openAPIConverter;
    private org.mockserver.serialization.har.HarConverter harConverter;
    private HttpRequestSerializer httpRequestSerializer;
    private HttpResponseSerializer httpResponseSerializer;
    private org.mockserver.serialization.curl.HttpRequestToCurlSerializer httpRequestToCurlSerializer;
    // Explicitly installed control-plane authentication handler. When set (embedded users and tests
    // that supply their own handler) it WINS over the configuration-derived handler below.
    private volatile AuthenticationHandler controlPlaneAuthenticationHandler;
    // Configuration-derived control-plane authentication handler, rebuilt whenever the auth-relevant
    // configuration changes. This is what makes enabling control-plane authentication at RUNTIME (system
    // property, Configuration setter, ConfigurationDTO, or PUT /mockserver/configuration) actually take
    // effect: previously the chain was built once at server bootstrap, so a later enable returned 200,
    // echoed back "true" on GET, and left the handler null — and a null handler means "authenticated",
    // leaving the control plane (including the recorded request log) fully open. Held as one immutable
    // holder behind a single volatile field so a concurrent reader can never observe a torn
    // (handler, signature) pair.
    private volatile DerivedControlPlaneAuthenticationHandler derivedControlPlaneAuthenticationHandler;
    private final Object derivedControlPlaneAuthenticationHandlerLock = new Object();

    private static final class DerivedControlPlaneAuthenticationHandler {
        private final String signature;
        private final AuthenticationHandler handler;

        private DerivedControlPlaneAuthenticationHandler(String signature, AuthenticationHandler handler) {
            this.signature = signature;
            this.handler = handler;
        }
    }

    // Memoized control-plane authorizer, keyed on the raw scope-mapping it was built
    // from, so the mapping is parsed (and the authorizer allocated) once and reused
    // across requests, but stays correct if configuration reload changes the mapping.
    // The (authorizer, mapping) pair is held in a single immutable holder behind ONE
    // volatile field so a concurrent reader can never observe a torn (authorizer,
    // mismatched-mapping) pair — it reads the holder once and compares its own mapping.
    private volatile AuthorizerHolder cachedAuthorizerHolder;

    /**
     * Immutable pairing of a {@link org.mockserver.authentication.authorization.ControlPlaneAuthorizer}
     * with the scope mapping it was built from. Published atomically through one volatile
     * field so a reader always sees a self-consistent pair.
     */
    private static final class AuthorizerHolder {
        final java.util.Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> mapping;
        final org.mockserver.authentication.authorization.ControlPlaneAuthorizer authorizer;

        AuthorizerHolder(java.util.Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> mapping,
                         org.mockserver.authentication.authorization.ControlPlaneAuthorizer authorizer) {
            this.mapping = mapping;
            this.authorizer = authorizer;
        }
    }
    private GrpcProtoDescriptorStore grpcDescriptorStore;
    private final FileStore fileStore = new FileStore();
    private final CrudDispatcher crudDispatcher = new CrudDispatcher();
    // last operating mode explicitly set via PUT /mockserver/mode (so GET round-trips CAPTURE,
    // which shares the proxy-on-no-match flag with SPY); reconciled against the live flag on read
    private volatile MockMode mockMode;
    // optional — set by LifeCycle when a runtime LLM backend is configured
    private volatile org.mockserver.llm.client.LlmCompletionService llmCompletionService;
    private volatile org.mockserver.llm.client.LlmBackend llmBackend;
    // optional — set by the runtime (NettyHttpClient) to enable PUT /mockserver/replay
    private volatile java.util.function.Function<HttpRequest, CompletableFuture<HttpResponse>> replayHandler;
    // what this server registered in process-wide places, removed on stop() wherever it is still registered
    private volatile Metrics.LiveStateReaders registeredLiveStateReaders;
    private volatile java.util.function.Function<HttpRequest, CompletableFuture<HttpResponse>> installedRequestSender;
    private final Object requestSenderLock = new Object();
    // guarded by requestSenderLock: set by stop(), after which no request sender is registered process-wide
    private boolean requestSenderReleased;
    private volatile org.mockserver.state.KeyValueStore<com.fasterxml.jackson.databind.node.ObjectNode> serviceChaosStore;
    private volatile org.mockserver.state.KeyValueStore<com.fasterxml.jackson.databind.node.ObjectNode> tcpChaosStore;
    private volatile org.mockserver.state.KeyValueStore<com.fasterxml.jackson.databind.node.ObjectNode> grpcChaosStore;
    private volatile org.mockserver.state.KeyValueStore<com.fasterxml.jackson.databind.node.ObjectNode> crossProtocolBusStore;
    // readiness flag — flipped true once the constructor (incl. synchronous expectation
    // initializers / OpenAPI seeding) has completed. The liveness/status endpoints answer 200 the
    // instant the port binds, but a readiness probe should stay not-ready until seeding finishes so
    // an orchestrator does not route traffic before the seeded expectations exist.
    private volatile boolean initializationComplete = false;
    // null unless the configuration names, supplies or scans for an extension
    private final org.mockserver.extension.ExtensionRegistry extensionRegistry;
    // null unless a started extension serves admin routes
    private final org.mockserver.extension.ExtensionAdminRoutes extensionAdminRoutes;
    // null unless a started extension is a request filter or response transformer
    private final org.mockserver.extension.DataPlaneHooks dataPlaneHooks;

    public static void setPort(final HttpRequest request) {
        if (request != null && request.getSocketAddress() != null) {
            setPort(request.getSocketAddress().getPort());
            request.withSocketAddress(null);
        }
    }

    public static void setPort(final Integer port) {
        LOCAL_PORT.set(port);
    }

    public static void setPort(final Integer... port) {
        if (port != null && port.length > 0) {
            setPort(port[0]);
        }
    }

    public static void setPort(final List<Integer> port) {
        if (port != null && port.size() > 0) {
            setPort(port.get(0));
        }
    }

    public static Integer getPort() {
        return LOCAL_PORT.get();
    }

    public HttpState(Configuration configuration, MockServerLogger mockServerLogger, Scheduler scheduler) {
        this(configuration, mockServerLogger, scheduler, null);
    }

    /**
     * @param extensionRegistry the extensions the server started before building this state, or {@code null} when
     *                          none are configured
     */
    public HttpState(Configuration configuration, MockServerLogger mockServerLogger, Scheduler scheduler, org.mockserver.extension.ExtensionRegistry extensionRegistry) {
        this.configuration = configuration;
        this.extensionRegistry = extensionRegistry;
        this.dataPlaneHooks = extensionRegistry != null ? extensionRegistry.dataPlaneHooks() : null;
        this.corsHeaders = new CORSHeaders(configuration);
        this.mockServerLogger = mockServerLogger.setHttpStateHandler(this);
        this.scheduler = scheduler;
        this.webSocketClientRegistry = new WebSocketClientRegistry(configuration, mockServerLogger);
        LocalCallbackRegistry.setMaxWebSocketExpectations(configuration.maxWebSocketExpectations());
        this.maxWebSocketExpectationsInForce = configuration.maxWebSocketExpectations();
        org.mockserver.llm.OpenAiResponsesStore.getInstance().setMaxSizeInBytes(configuration.maxOpenAiResponsesSizeInBytes());
        org.mockserver.cache.HeapShare.apply(configuration.openAPICacheHeapPercentage());
        this.mockServerLog = new MockServerEventLog(configuration, mockServerLogger, scheduler, true, extensionRegistry);
        try {
            // G10 phase 2a: create the pluggable state backend (default in-memory, clustered in 2b+).
            this.stateBackend = StateBackendFactory.create(configuration);
            // ADV3: persisted, named chaos-profile library backed by the state backend's
            // CRUD-entity store (survives reset; replicates across the fleet when clustered).
            this.chaosProfileLibrary = new org.mockserver.mock.action.http.ChaosProfileLibrary(stateBackend);
            // Load Scenario Registry: persisted, named registry of load scenario definitions backed by the
            // state backend's CRUD-entity store (survives reset; replicates across the fleet when clustered;
            // preloadable at startup). Mirrors the saved chaos-profile library.
            this.loadScenarioRegistry = new org.mockserver.mock.action.http.LoadScenarioRegistry(stateBackend);
            // G10 phase 1: obtain the expectation store via the pluggable factory (default = standard
            // in-memory RequestMatchers; an optional clustered backend can register an alternative).
            this.requestMatchers = ExpectationStoreFactory.create(configuration, mockServerLogger, scheduler, webSocketClientRegistry, extensionRegistry);
            this.requestMatchers.setStateBackend(stateBackend);
            // G10 phase 2c: wire invalidation listener so remote cluster writes
            // trigger a node-local view rebuild (reconcileFromBackend). For
            // single-node/LOCAL backends the listener fires locally only (no-op
            // because the node-local CPQ is already in sync from the local put).
            stateBackend.addInvalidationListener(new InvalidationListener() {
                @Override
                public void onChanged(String key) {
                    requestMatchers.reconcileFromBackend();
                }

                @Override
                public void onCleared() {
                    requestMatchers.reconcileFromBackend();
                }
            });
            // G11: wire chaos registries to the clustered backend for fleet-wide
            // chaos replication. When the backend is not clustered (default), the
            // setStateBackend calls are no-ops and the registries stay node-local.
            this.serviceChaosStore = org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance().setStateBackend(stateBackend);
            this.tcpChaosStore = org.mockserver.mock.action.http.TcpChaosRegistry.getInstance().setStateBackend(stateBackend);
            this.grpcChaosStore = org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance().setStateBackend(stateBackend);
            // Install the live configuration on the chaos auto-halt circuit-breaker. Its only production
            // caller is the static Metrics.incrementHttpChaosInjected(...), which has no Configuration in
            // scope, so the settings must be pushed in here instead. This is the same Configuration
            // instance that PUT /mockserver/configuration mutates, so auto-halt settings applied over the
            // REST config API take effect; unset instance values still fall back to ConfigurationProperties.
            org.mockserver.mock.action.http.ChaosAutoHaltMonitor.getInstance().setConfiguration(configuration);
            // Install the live configuration on the LLM provider sniffer for the same reason: it is a
            // wholly-static utility called from several independent static analysis chains (dataset
            // export, optimisation report building, MCP analysis tools, the forward path) that have no
            // Configuration in scope, so llmProvider/llmBaseUrl must be pushed in here rather than
            // threaded through every caller. Unset instance values still fall back to
            // ConfigurationProperties.
            org.mockserver.llm.client.LlmProviderSniffer.setConfiguration(configuration);
            // G11: register a SEPARATE InvalidationListener for chaos reconciliation
            // so that remote writes to chaos stores trigger the node-local rebuild.
            // This is distinct from the expectations reconcile listener above.
            if (stateBackend.isClustered()) {
                stateBackend.addInvalidationListener(new InvalidationListener() {
                    @Override
                    public void onChanged(String key) {
                        org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance().reconcileFromBackend();
                        org.mockserver.mock.action.http.TcpChaosRegistry.getInstance().reconcileFromBackend();
                        org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance().reconcileFromBackend();
                    }

                    @Override
                    public void onCleared() {
                        org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance().reconcileFromBackend();
                        org.mockserver.mock.action.http.TcpChaosRegistry.getInstance().reconcileFromBackend();
                        org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance().reconcileFromBackend();
                    }
                });
            }
            Metrics.LiveStateReaders liveStateReaders = new Metrics.LiveStateReaders()
                .withActiveExpectations(() -> requestMatchers.retrieveActiveExpectations(null))
                .withClusterMemberCount(() -> stateBackend.clusterInfo().members().size())
                .withEventLogRingStats(() -> new Metrics.RingStats(
                    mockServerLog.getRingBufferOccupancy(),
                    mockServerLog.getRingBufferSizeInForce(),
                    mockServerLog.getInFlightBytes(),
                    mockServerLog.getMaxInFlightBytes(),
                    mockServerLog.getRetainedEntryCount(),
                    mockServerLog.getRetainedBytes(),
                    mockServerLog.getMaxRetainedBytes(),
                    mockServerLog.getMaxRetainedEntries()))
                .withExpectationStoreStats(() -> new Metrics.ExpectationStoreStats(
                    requestMatchers.getExpectationBytes(),
                    requestMatchers.getMaxExpectationBytes(),
                    requestMatchers.getExpectationByteEvictedCount()));
            if (scheduler != null) {
                liveStateReaders
                    .withSchedulerQueueDepths(scheduler::getQueuedTaskCount, scheduler::getQueuedTemplateActionCount)
                    .withPendingDelayedTasks(scheduler::getPendingDelayedTaskCount);
            }
            this.registeredLiveStateReaders = liveStateReaders;
            Metrics.registerLiveStateReaders(liveStateReaders);
            if (configuration.persistExpectations()) {
                this.expectationFileSystemPersistence = new ExpectationFileSystemPersistence(configuration, mockServerLogger, requestMatchers, stateBackend.blobs());
            }
            if (configuration.persistRecordedExpectations()) {
                this.recordedExpectationFileSystemPersistence = new org.mockserver.persistence.RecordedExpectationFileSystemPersistence(configuration, mockServerLogger, mockServerLog, stateBackend.blobs());
            }
            if (configuration.persistRecordedRequestsToDisk()) {
                this.recordedRequestsFileSystemPersistence = new org.mockserver.persistence.RecordedRequestsFileSystemPersistence(configuration, mockServerLogger);
                mockServerLog.setRecordedRequestConsumer(recordedRequestsFileSystemPersistence::append, recordedRequestsFileSystemPersistence::flush);
            }
            if (isNotBlank(configuration.initializationJsonPath()) || isNotBlank(configuration.initializationOpenAPIPath()) || isNotBlank(configuration.initializationClass())) {
                ExpectationInitializerLoader expectationInitializerLoader = new ExpectationInitializerLoader(configuration, mockServerLogger, requestMatchers);
                if ((isNotBlank(configuration.initializationJsonPath()) || isNotBlank(configuration.initializationOpenAPIPath())) && configuration.watchInitializationJson()) {
                    this.expectationFileWatcher = new ExpectationFileWatcher(configuration, mockServerLogger, requestMatchers, expectationInitializerLoader);
                }
            }
            if (extensionRegistry != null) {
                extensionRegistry.initializeExpectations(requestMatchers);
                this.extensionAdminRoutes = extensionRegistry.createAdminRoutes(configuration, scheduler, this::extensionAdminRouteAllowed);
                if (extensionAdminRoutes != null) {
                    extensionAdminRoutes.warnOnShadowedExpectations(requestMatchers);
                }
            } else {
                this.extensionAdminRoutes = null;
            }
            // G11 follow-up: wire the cross-protocol event bus to the clustered
            // backend for fleet-wide registration replication. When the backend is
            // not clustered (default), setStateBackend is a no-op and the bus stays
            // node-local. Mirrors the chaos registry wiring pattern above.
            this.crossProtocolBusStore = CrossProtocolEventBus.getInstance().setStateBackend(stateBackend);
            if (stateBackend.isClustered()) {
                stateBackend.addInvalidationListener(new InvalidationListener() {
                    @Override
                    public void onChanged(String key) {
                        CrossProtocolEventBus.getInstance().reconcileFromBackend();
                    }

                    @Override
                    public void onCleared() {
                        CrossProtocolEventBus.getInstance().reconcileFromBackend();
                    }
                });
            }
            CrossProtocolEventBus.getInstance().registerScenarioManager(requestMatchers.getScenarioManager());
            // T1.9: opt-in cluster verify/retrieve fan-in. The per-node event log means a
            // verify/retrieve behind a load balancer sees only local traffic; when enabled
            // (clusterVerifyFanIn=true + clusterVerifyFanInPeers set) this aggregates across
            // peers. Default OFF = unchanged per-node behaviour. Injectable for tests.
            this.clusterFanIn = new ClusterFanIn(configuration, this.mockServerLogger,
                new HttpClusterPeerAccessor(configuration, this.mockServerLogger));
            // Preload load scenario definitions from a JSON file into the registry (LOADED state, staged but
            // not running). Mirrors the expectation initialization-from-file mechanism.
            preloadLoadScenarios();
            this.memoryMonitoring = new MemoryMonitoring(configuration, this.mockServerLog, this.requestMatchers);
            if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(TRACE)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(TRACE)
                        .setMessageFormat("log ring buffer created, with size " + configuration.ringBufferSize())
                );
            }
            initGrpcDescriptorStore();
            reportTrustedHostSuffixProblems();
            org.mockserver.templates.engine.helpers.SystemValueTemplateHelper.logAllowList(configuration.templateSystemValueAllowList(), configuration.forwardCredentialHeadersByHost(), this.mockServerLogger);
            warnIfTemplatesCanReadForwardCredentials();
            // All synchronous startup work (expectation initializers, OpenAPI seeding, gRPC descriptor
            // loading) is now complete — flip the readiness flag so the /mockserver/ready probe reports
            // ready. Set last so a partially-constructed HttpState never reports ready.
            this.initializationComplete = true;
        } catch (Throwable throwable) {
            // the caller has no reference to stop: end the event-log thread and undo the registrations here
            try {
                stop(false);
            } catch (Throwable suppressed) {
                throwable.addSuppressed(suppressed);
            }
            throw throwable;
        }
    }

    /**
     * @return true once the HttpState constructor (including synchronous expectation initializers and
     * OpenAPI seeding) has completed. Backs the readiness probe (/mockserver/ready), which returns
     * 503 until this is true and 200 thereafter — distinct from the liveness/status endpoints, which
     * answer 200 the instant the port binds.
     */
    public boolean isInitializationComplete() {
        return initializationComplete && (extensionRegistry == null || extensionRegistry.isStartedNotified());
    }

    /**
     * @return the extensions this server loaded, or {@code null} when none are configured
     */
    public org.mockserver.extension.ExtensionRegistry getExtensionRegistry() {
        return extensionRegistry;
    }

    /**
     * @return the request filters and response transformers of the started extensions, or {@code null} when none
     * is loaded; transports build their ordinary response writers when it is {@code null}
     */
    public org.mockserver.extension.DataPlaneHooks dataPlaneHooks() {
        return dataPlaneHooks;
    }

    /**
     * Answers every request filter and response transformer call still pending with {@code 503} and refuses new
     * ones; idempotent, and a no-op with none loaded. {@link #stop()} calls it first, and a WAR calls it before it
     * shuts its scheduler down, so a pending call is answered while what writes its response is still running.
     */
    public void stopDataPlaneHooks() {
        if (dataPlaneHooks != null) {
            dataPlaneHooks.stop();
        }
    }

    /**
     * Answers with {@code 503} the pending request filter and response transformer calls of the requests that arrived
     * over {@code protocol}, without refusing new calls; a no-op with none loaded. For a transport that stops before
     * the graceful drain (HTTP/3), so its pending calls are answered while their streams are still open.
     */
    public void stopDataPlaneHookCalls(Protocol protocol) {
        if (dataPlaneHooks != null) {
            dataPlaneHooks.stopCalls(protocol);
        }
    }

    private void initGrpcDescriptorStore() {
        this.grpcDescriptorStore = new GrpcProtoDescriptorStore(mockServerLogger, configuration);
        if (configuration.grpcEnabled()) {
            String descriptorDir = configuration.grpcDescriptorDirectory();
            if (isNotBlank(descriptorDir)) {
                grpcDescriptorStore.loadDescriptorDirectory(java.nio.file.Paths.get(descriptorDir));
            }
            String protoDir = configuration.grpcProtoDirectory();
            if (isNotBlank(protoDir)) {
                new GrpcProtoFileCompiler(mockServerLogger, configuration.grpcProtocPath()).compileDirectory(java.nio.file.Paths.get(protoDir), grpcDescriptorStore);
            }
        }
    }

    public GrpcProtoDescriptorStore getGrpcDescriptorStore() {
        return grpcDescriptorStore;
    }

    public FileStore getFileStore() {
        return fileStore;
    }

    public CrudDispatcher getCrudDispatcher() {
        return crudDispatcher;
    }

    /**
     * The control-plane authentication handler currently in force, or {@code null} when the control plane
     * is unauthenticated.
     *
     * <p>An explicitly {@link #setControlPlaneAuthenticationHandler installed} handler wins. Otherwise the
     * handler is DERIVED from the live {@link Configuration} and rebuilt whenever the auth-relevant
     * configuration changes, so enabling (or disabling) control-plane authentication at runtime through
     * any configuration route takes effect at the enforcement point instead of being accepted and ignored.
     */
    public AuthenticationHandler getControlPlaneAuthenticationHandler() {
        return getControlPlaneAuthenticationHandler(controlPlaneAuthenticationSettings());
    }

    /**
     * @return one consistent snapshot of the control-plane authentication and authorization settings; a
     * caller that authenticates and then authorizes separately takes it once and uses it for both
     */
    public ControlPlaneAuthenticationSettings controlPlaneAuthenticationSettings() {
        return ControlPlaneAuthenticationSettings.of(configuration);
    }

    /**
     * The control-plane authentication handler for the given settings snapshot, or {@code null} when it
     * requires no authentication (an explicitly installed handler always wins). Every decision comes from
     * the one snapshot, so a {@code PUT} applied concurrently is seen whole or not at all: a switch from
     * mTLS to JWT can never be observed as "nothing required".
     */
    public AuthenticationHandler getControlPlaneAuthenticationHandler(ControlPlaneAuthenticationSettings settings) {
        AuthenticationHandler explicitHandler = controlPlaneAuthenticationHandler;
        if (explicitHandler != null) {
            return explicitHandler;
        }
        if (!settings.authenticationRequired()) {
            // fast path for the default (unauthenticated) control plane: no signature built, no handler retained
            return null;
        }
        String signature = settings.signature();
        DerivedControlPlaneAuthenticationHandler derived = derivedControlPlaneAuthenticationHandler;
        if (derived != null && derived.signature.equals(signature)) {
            return derived.handler;
        }
        synchronized (derivedControlPlaneAuthenticationHandlerLock) {
            derived = derivedControlPlaneAuthenticationHandler;
            if (derived == null || !derived.signature.equals(signature)) {
                derived = new DerivedControlPlaneAuthenticationHandler(
                    signature,
                    ControlPlaneAuthenticationHandlerFactory.build(settings, configuration, mockServerLogger)
                );
                derivedControlPlaneAuthenticationHandler = derived;
            }
            return derived.handler;
        }
    }

    public void setControlPlaneAuthenticationHandler(AuthenticationHandler controlPlaneAuthenticationHandler) {
        this.controlPlaneAuthenticationHandler = controlPlaneAuthenticationHandler;
    }

    /**
     * Install the replay handler that re-issues an {@link HttpRequest} to its
     * target and returns the upstream response. Called by the runtime (e.g.
     * {@code HttpRequestHandler} in the Netty module) after construction,
     * wiring the existing {@code NettyHttpClient} so that
     * {@code PUT /mockserver/replay} can delegate without core depending on
     * the client directly.
     */
    public void setReplayHandler(java.util.function.Function<HttpRequest, CompletableFuture<HttpResponse>> replayHandler) {
        this.replayHandler = replayHandler;
    }

    /**
     * Install {@code requestSender} as this server's replay handler and as the process-wide sender of load
     * scenarios and drift alerts. {@link #stop()} removes it from those that still hold it. A different instance
     * replaces the one installed before, which is removed from them too. Once stopped, as when a connection's first
     * request arrives while the server stops, it is installed only as the replay handler. Called by the runtime.
     */
    public void installRequestSender(java.util.function.Function<HttpRequest, CompletableFuture<HttpResponse>> requestSender) {
        setReplayHandler(requestSender);
        synchronized (requestSenderLock) {
            if (requestSenderReleased) {
                return;
            }
            java.util.function.Function<HttpRequest, CompletableFuture<HttpResponse>> replaced = this.installedRequestSender;
            this.installedRequestSender = requestSender;
            org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().registerSender(requestSender);
            org.mockserver.mock.drift.DriftAlertNotifier.getInstance().registerSender(requestSender);
            if (replaced != null && replaced != requestSender) {
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().unregisterSender(replaced);
                org.mockserver.mock.drift.DriftAlertNotifier.getInstance().unregisterSender(replaced);
            }
        }
    }

    public Configuration getConfiguration() {
        return configuration;
    }

    /**
     * Install the LLM completion service and default backend for runtime features
     * that call out to an LLM (e.g. AI stub generation). Called by LifeCycle when
     * a backend is configured; null-safe — when not called the stub generation
     * endpoint falls back to template-based stubs.
     */
    public void setLlmCompletionService(org.mockserver.llm.client.LlmCompletionService llmCompletionService,
                                        org.mockserver.llm.client.LlmBackend llmBackend) {
        this.llmCompletionService = llmCompletionService;
        this.llmBackend = llmBackend;
    }

    public MockServerLogger getMockServerLogger() {
        return mockServerLogger;
    }

    private final org.mockserver.llm.analysis.AgentRunChecks agentRunChecks = new org.mockserver.llm.analysis.AgentRunChecks(this);

    /**
     * The agent-run checks the REST endpoints under {@code /mockserver/llm/} and the MCP tools share.
     */
    public org.mockserver.llm.analysis.AgentRunChecks getAgentRunChecks() {
        return agentRunChecks;
    }

    public void clear(HttpRequest request) {
        clear(request, null);
    }

    /**
     * @param boundNamespace the namespace a caller bound to namespaces is clearing: only its expectations that the
     *                       request's matcher, id and filters select are cleared, and never the log; null otherwise
     */
    private void clear(HttpRequest request, String boundNamespace) {
        try {
            clearMatching(request, boundNamespace);
        } catch (org.mockserver.matchers.UnusableMatcherException unusable) {
            throw unusableRequestMatcher(request, unusable, "nothing was cleared");
        }
    }

    private void clearMatching(HttpRequest request, String boundNamespace) {
        final String logCorrelationId = UUIDService.getNonSecureUUID();
        // Namespace-scoped clear: ?namespace=T (or the configured namespace header)
        // removes only that tenant's expectations, leaving other namespaces and
        // global expectations intact. Takes precedence over request-matcher / id
        // clearing for expectations; logs are not namespaced so are left untouched.
        String namespaceFilter = boundNamespace != null ? boundNamespace : resolveNamespaceFilter(request);
        // decided from the raw query: a request naming any filter, or one that cannot be decoded, is never an unfiltered clear
        ExpectationFilter expectationFilter = ExpectationFilter.fromControlPlaneRequest(request).requireComplete(true);
        RequestDefinition requestDefinition = null;
        ExpectationId expectationId = null;
        if (isNotBlank(request.getBodyAsString())) {
            String body = request.getBodyAsJsonOrXmlString();
            expectationId = parseExpectationId(body);
            if (expectationId != null && boundNamespace != null) {
                requireInBoundNamespace(expectationId, boundNamespace);
            }
            requestDefinition = expectationId != null
                ? resolveExpectationIdAnswering400(expectationId)
                : getRequestDefinitionSerializer().deserialize(body);
        }
        if (requestDefinition != null) {
            requestDefinition.withLogCorrelationId(logCorrelationId);
        }
        if (expectationFilter.isFiltered() || boundNamespace != null) {
            if (isNotBlank(request.getBodyAsString()) && expectationId == null && requestDefinition == null) {
                throw new IllegalArgumentException("the request body is neither a request matcher nor an expectation id");
            }
            // Like a namespace clear, a metadata or unmatched clear removes expectations only, because the
            // event log carries neither; every filter present (namespace, body, metadata, unmatched) must hold.
            String typeParameter = request.getFirstQueryStringParameter("type");
            if (isNotBlank(typeParameter) && !"expectations".equalsIgnoreCase(typeParameter) && !"all".equalsIgnoreCase(typeParameter)) {
                throw new IllegalArgumentException("metadata and unmatched filters only apply to type=expectations or type=all, not type=" + typeParameter);
            }
            final String namespace = namespaceFilter;
            requestMatchers.clear(
                requestDefinition,
                expectationId,
                expectation -> (isBlank(namespace) || namespace.equals(expectation.getNamespace())) && expectationFilter.matches(expectation, configuration),
                expectationFilter,
                logCorrelationId
            );
            return;
        }
        try {
            ClearType type = parameter(request, "type", ClearType.class, "ALL");
            switch (type) {
                case LOG:
                    mockServerLogger.logRepeatedFailureCountsAndForget();
                    mockServerLog.clear(requestDefinition);
                    break;
                case EXPECTATIONS:
                    if (isNotBlank(namespaceFilter)) {
                        requestMatchers.clearByNamespace(namespaceFilter, logCorrelationId);
                    } else if (expectationId != null) {
                        requestMatchers.clear(expectationId, logCorrelationId);
                    } else {
                        requestMatchers.clear(requestDefinition);
                    }
                    break;
                case ALL:
                    if (isNotBlank(namespaceFilter)) {
                        // Namespace-scoped: clear only this tenant's expectations.
                        // The event log is not namespaced, so it is intentionally
                        // left intact to avoid clearing other tenants' request logs.
                        requestMatchers.clearByNamespace(namespaceFilter, logCorrelationId);
                    } else {
                        mockServerLogger.logRepeatedFailureCountsAndForget();
                        mockServerLog.clear(requestDefinition);
                        if (expectationId != null) {
                            requestMatchers.clear(expectationId, logCorrelationId);
                        } else {
                            requestMatchers.clear(requestDefinition);
                        }
                    }
                    break;
            }
        } catch (IllegalArgumentException iae) {
            logRequestFailure(request, iae, logCorrelationId);
            throw iae;
        }
    }

    /**
     * The query parameter {@code name} as a value of {@code type}, or {@code defaultValue} when it is empty. Only a
     * value that names no constant is reported as a bad parameter, so an error from the rest of the request keeps its
     * own message.
     */
    private static <E extends Enum<E>> E parameter(HttpRequest request, String name, Class<E> type, String defaultValue) {
        String value = request.getFirstQueryStringParameter(name);
        try {
            return Enum.valueOf(type, defaultIfEmpty(value.toUpperCase(), defaultValue));
        } catch (IllegalArgumentException iae) {
            throw new MockServerErrorException(RequestErrors.notOneOf("invalid \"" + name + "\" parameter", "?" + name, value,
                Arrays.stream(type.getEnumConstants()).map(input -> input.name().toLowerCase(java.util.Locale.ROOT)).collect(Collectors.joining(", "))));
        }
    }

    private void logRequestFailure(HttpRequest request, IllegalArgumentException iae, String logCorrelationId) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setCorrelationId(logCorrelationId)
                .setMessageFormat("exception handling request:{}error:{}")
                .setArguments(request, iae.getMessage())
                .setThrowable(iae)
        );
    }

    /**
     * Resolves the namespace (tenant) filter for a control-plane request (clear / retrieve).
     * The {@code ?namespace=T} query parameter takes precedence; if absent, the configured
     * {@code matchNamespaceHeader} header on the control-plane request is used. Returns null
     * when neither is present (i.e. an unscoped, all-namespaces operation).
     */
    private String resolveNamespaceFilter(HttpRequest request) {
        String namespace = request.getFirstQueryStringParameter("namespace");
        if (isNotBlank(namespace)) {
            return namespace;
        }
        String headerName = configuration.matchNamespaceHeader();
        if (isNotBlank(headerName)) {
            String headerValue = request.getFirstHeader(headerName);
            if (isNotBlank(headerValue)) {
                return headerValue;
            }
        }
        return null;
    }

    /**
     * Parses a control-plane request body (clear / retrieve) as an {@link ExpectationId} pointer,
     * i.e. {@code {"id": "..."}}. Returns null when the body is not an expectation id, in which case
     * the caller treats it as a request matcher instead. The two forms are unambiguous: both JSON
     * schemas set {@code additionalProperties: false} and only the expectation id schema allows
     * (and requires) an {@code id} property.
     */
    private ExpectationId parseExpectationId(String body) {
        try {
            return getExpectationIdSerializer().deserialize(body);
        } catch (Throwable throwable) {
            // assume not expectationId
            return null;
        }
    }

    private RequestDefinition resolveExpectationId(ExpectationId expectationId) {
        return requestMatchers
            .retrieveRequestDefinitions(Collections.singletonList(expectationId))
            .findFirst()
            .orElse(null);
    }

    // clear and retrieve keep 400 for an unknown id; only verification answers 404
    private RequestDefinition resolveExpectationIdAnswering400(ExpectationId expectationId) {
        try {
            return resolveExpectationId(expectationId);
        } catch (MockServerErrorException unknown) {
            throw unknown.getError().getKind() == ErrorKind.NOT_FOUND ? RequestErrors.unknownExpectationId(expectationId.getId()) : unknown;
        }
    }

    private List<RequestDefinition> resolveExpectationIds(List<ExpectationId> expectationIds) {
        return requestMatchers
            .retrieveRequestDefinitions(expectationIds)
            .collect(Collectors.toList());
    }

    public void reset() {
        requestMatchers.reset();
        requestMatchers.getScenarioManager().cancelAllPendingTransitions();
        CrossProtocolEventBus.getInstance().reset();
        // before the log is reset, so a left-out count is not the first entry of the next test's log
        mockServerLogger.logRepeatedFailureCountsAndForget();
        mockServerLog.reset();
        webSocketClientRegistry.reset();
        crudDispatcher.reset();
        fileStore.reset();
        org.mockserver.llm.LlmQuotaRegistry.getInstance().reset();
        org.mockserver.llm.OpenAiResponsesStore.getInstance().reset();
        org.mockserver.mock.action.http.HttpQuotaRegistry.getInstance().reset();
        org.mockserver.ratelimit.RateLimitRegistry.getInstance().reset();
        org.mockserver.mock.action.http.RecoveryAttemptRegistry.getInstance().reset();
        org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance().reset();
        org.mockserver.mock.action.http.ChaosAutoHaltMonitor.getInstance().reset();
        org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance().reset();
        org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().reset();
        org.mockserver.slo.SloSampleStore.getInstance().reset();
        org.mockserver.mock.action.http.LlmCostBudgetMonitor.getInstance().reset();
        org.mockserver.mock.action.http.ForwardCircuitBreaker.getInstance().reset();
        org.mockserver.mock.action.http.TcpChaosRegistry.getInstance().reset();
        org.mockserver.mock.action.http.PreemptionSimulator.getInstance().reset();
        org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance().reset();
        org.mockserver.grpc.GrpcHealthRegistry.getInstance().reset();
        org.mockserver.oidc.OidcAuthorizationStore.getInstance().reset();
        org.mockserver.saml.SamlAssertionStore.getInstance().reset();
        org.mockserver.scim.ScimResourceStore.getInstance().reset();
        org.mockserver.wasm.WasmStore.getInstance().reset();
        org.mockserver.mock.drift.DriftStore.getInstance().clear();
        org.mockserver.mock.audit.AuditStore.getInstance().clear();
        CassetteRegistry.getInstance().reset();
        org.mockserver.mock.dns.DnsIntentRegistry.getInstance().clear();
        org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance().reset();
        org.mockserver.mock.breakpoint.BreakpointCallbackDispatcher.getInstance().reset();
        org.mockserver.mock.breakpoint.StreamFrameCallbackDispatcher.getInstance().reset();
        org.mockserver.mock.breakpoint.StreamFrameBreakpointRegistry.getInstance().reset();
        org.mockserver.mock.breakpoint.BreakpointMatcherRegistry.getInstance().clear();
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(CLEARED)
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(request())
                    .setMessageFormat("resetting all expectations and request logs")
            );
        }
        new Scheduler.SchedulerThreadFactory("MockServer Memory Metrics").newThread(() -> {
            try {
                SECONDS.sleep(10);
                memoryMonitoring.logMemoryMetrics();
            } catch (InterruptedException ie) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setMessageFormat("exception handling reset request:{}")
                        .setArguments(ie.getMessage())
                        .setThrowable(ie)
                );
            }
        });
    }

    /**
     * The expectations upserted from one OpenAPI spec, and the advisory problems of that spec, which loaded despite them.
     */
    public record OpenAPIImport(List<Expectation> expectations, List<OpenAPILoadProblems.Problem> loadProblems) {
    }

    public List<Expectation> add(OpenAPIExpectation openAPIExpectation) {
        return addOpenAPI(openAPIExpectation).expectations();
    }

    /**
     * An import that is refused keeps none of the parses it cached.
     */
    public OpenAPIImport addOpenAPI(OpenAPIExpectation openAPIExpectation) {
        return WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> applyOpenAPI(prepareOpenAPI(openAPIExpectation, null)));
    }

    /**
     * @param callerNamespacePrefix the namespace of a caller-supplied spec key, pruned even when the spec now has no
     *                              operations; {@code null} when the key is derived
     */
    private record PreparedOpenAPIImport(List<Expectation> newExpectations, List<OpenAPILoadProblems.Problem> loadProblems, String callerNamespacePrefix) {
    }

    // builds a spec's expectations without adding any (it only refreshes the parse cache), so a request
    // can build every spec before adding any; importTotal is shared by every spec of the request, or null
    private PreparedOpenAPIImport prepareOpenAPI(OpenAPIExpectation openAPIExpectation, org.mockserver.openapi.examples.GenerationBudget importTotal) {
        // checked before the spec is loaded, so an invalid key imports nothing
        String callerSpecKey = OpenApiSyncPlanner.validateCallerSpecKey(openAPIExpectation.getSpecKey());
        // A spec referenced by URL/file may have changed since it was last parsed and cached (the parse is
        // LRU-cached for up to 30 minutes keyed by the reference string). Re-importing is an explicit signal
        // to pick up the current content, so evict the cache entry first. Inline payloads are keyed by their
        // content, so they need no eviction (a changed payload is a different key).
        if (org.mockserver.openapi.OpenAPIParser.isSpecUrl(openAPIExpectation.getSpecUrlOrPayload())) {
            org.mockserver.openapi.OpenAPIParser.clearCache(openAPIExpectation.getSpecUrlOrPayload());
        }
        // loads the spec into the parse cache that buildExpectations reads, so the spec is parsed once
        org.mockserver.openapi.OpenAPIParser.LoadedSpec loadedSpec = org.mockserver.openapi.OpenAPIParser.loadOpenAPI(openAPIExpectation.getSpecUrlOrPayload(), mockServerLogger, configuration);
        org.mockserver.openapi.OpenAPIRequestMatcherTotal.chargeSpec(loadedSpec);
        List<OpenAPILoadProblems.Problem> loadProblems = loadedSpec.problems();
        List<Expectation> newExpectations = getOpenAPIConverter().buildExpectations(
            openAPIExpectation.getSpecUrlOrPayload(),
            openAPIExpectation.getOperationsAndResponses(),
            openAPIExpectation.getContextPathPrefix(),
            callerSpecKey,
            importTotal
        );
        return new PreparedOpenAPIImport(newExpectations, loadProblems, callerSpecKey != null ? OpenApiSyncPlanner.callerNamespacePrefix(callerSpecKey) : null);
    }

    private OpenAPIImport applyOpenAPI(PreparedOpenAPIImport prepared) {
        List<Expectation> newExpectations = prepared.newExpectations();
        List<OpenAPILoadProblems.Problem> loadProblems = prepared.loadProblems();
        // Incremental sync: determine the namespace prefixes covered by this
        // import, find stale expectations in those namespaces, and prune them.
        Set<String> newIds = newExpectations.stream()
            .map(Expectation::getId)
            .collect(Collectors.toSet());
        Set<String> namespacePrefixes = newIds.stream()
            .filter(id -> id.startsWith(OpenApiSyncPlanner.OPENAPI_ID_PREFIX))
            .map(id -> {
                // Extract "openapi:<specKey>:" prefix — everything up to and including the second ':'
                int secondColon = id.indexOf(':', OpenApiSyncPlanner.OPENAPI_ID_PREFIX.length());
                return secondColon >= 0 ? id.substring(0, secondColon + 1) : id + ":";
            })
            .collect(Collectors.toCollection(java.util.HashSet::new));
        if (prepared.callerNamespacePrefix() != null) {
            namespacePrefixes.add(prepared.callerNamespacePrefix());
        }
        requestMatchers.pruneOpenAPINamespaces(newIds, namespacePrefixes);

        // Upsert the new expectations (add() does upsert-by-id)
        return new OpenAPIImport(
            newExpectations.stream()
                .map(this::add)
                .flatMap(List::stream)
                .collect(Collectors.toList()),
            loadProblems
        );
    }

    /**
     * For expectations deserialised from one request, about to be added: an OpenAPI entry that gave a {@code specKey}
     * owns that namespace, so its active expectations missing from the request are removed. Entries without a key are
     * left to upsert only.
     */
    public void pruneCallerNamespaces(ExpectationSerializer.DeserializedExpectations deserialized) {
        pruneCallerNamespaces(deserialized, Set.of());
    }

    /**
     * As {@link #pruneCallerNamespaces(ExpectationSerializer.DeserializedExpectations)}, but a key with an entry among
     * {@code skippedIds} (not added) keeps its previous version, as its new version is incomplete; it is logged.
     */
    public void pruneCallerNamespaces(ExpectationSerializer.DeserializedExpectations deserialized, Set<String> skippedIds) {
        Set<String> prefixes = new LinkedHashSet<>(deserialized.callerNamespacePrefixes());
        Set<String> unpruned = new LinkedHashSet<>();
        prefixes.removeIf(prefix -> {
            boolean skipped = skippedIds.stream().anyMatch(id -> id != null && id.startsWith(prefix));
            if (skipped) {
                unpruned.add(prefix);
            }
            return skipped;
        });
        if (!unpruned.isEmpty() && mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION).setLogLevel(Level.WARN)
                .setMessageFormat("not removing the previous expectations of OpenAPI namespaces{}because an entry of the new version was not added")
                .setArguments(unpruned));
        }
        requestMatchers.pruneOpenAPINamespaces(
            Arrays.stream(deserialized.expectations()).map(Expectation::getId).collect(Collectors.toSet()),
            prefixes
        );
    }

    // the namespace quota reservation of the PUT /expectation batch this thread is adding, if it holds anything
    private final ThreadLocal<RequestMatchers.NamespaceQuotaReservation> addingUnderReservation = new ThreadLocal<>();

    public List<Expectation> add(Expectation... expectations) {
        if (expectations.length > 1) {
            // refuses them all before any is saved; a caller that adds one at a time checks its whole batch itself
            ExpectationSchemaCheck.checkAll(expectations);
            ExpectationCompileCheck.checkAll(expectations);
        }
        RequestMatchers.NamespaceQuotaReservation reservation = addingUnderReservation.get();
        List<Expectation> upsertedExpectations = new ArrayList<>();
        for (Expectation expectation : expectations) {
            // validated, prepared and its Host added as a certificate SAN by RequestMatchers, as on every other route
            upsertedExpectations.add(reservation != null ? reservation.add(expectation, Cause.API) : requestMatchers.add(expectation, Cause.API));
        }
        return upsertedExpectations;
    }

    public Expectation firstMatchingExpectation(RequestDefinition request) {
        if (requestMatchers.isEmpty()) {
            return null;
        } else {
            return requestMatchers.firstMatchingExpectation(request);
        }
    }

    /**
     * Side-effect-free probe: returns the first matching expectation WITHOUT consuming the
     * match (no Times decrement, no scenario transition, no responseInProgress, no metrics) and
     * without writing EXPECTATION_MATCHED / EXPECTATION_NOT_MATCHED entries, which the committed
     * match writes. Used by the gRPC bidi router to inspect the action type before committing
     * to a handler — the real consuming match happens separately on the committed path.
     */
    public Expectation peekFirstMatchingExpectation(RequestDefinition request) {
        if (requestMatchers.isEmpty()) {
            return null;
        }
        return requestMatchers.peekFirstMatchingExpectation(request);
    }

    /**
     * Returns the first expectation whose matcher has respondBeforeBody=true, has no body matcher,
     * and matches the supplied headers-only request. Used by the early-response path that runs
     * before the request body is aggregated.
     */
    public Expectation firstMatchingEarlyExpectation(HttpRequest headersOnly) {
        if (requestMatchers.isEmpty() || isControlPlaneRequest(headersOnly)) {
            return null;
        }
        return requestMatchers.firstMatchingEarlyExpectation(headersOnly);
    }

    /**
     * Whether the control plane serves this request, or, for a CORS preflight, the request it
     * precedes (by its {@code Access-Control-Request-Method}): {@link #isControlPlaneRoute(String, String)}
     * or the configured liveness {@code GET} path, unless a proxy client sent it to another host. The single routing
     * decision shared by the control-plane origin check, the preflight classifier and the early-expectation guard.
     */
    public boolean isControlPlaneRequest(HttpRequest request) {
        if (request == null || request.getPath() == null || request.isAddressedToAnotherHost()) {
            return false;
        }
        String method = request.getMethod() != null ? request.getMethod().getValue() : null;
        if (CORSHeaders.isCorsPreflight(request)) {
            method = request.getFirstHeader(ACCESS_CONTROL_REQUEST_METHOD.toString());
        }
        return isControlPlaneRequest(method, request.getPath().getValue());
    }

    public boolean isControlPlaneRequest(String method, String path) {
        if (isControlPlaneRoute(method, path)) {
            return true;
        }
        String livenessPath = configuration.livenessHttpGetPath();
        return method != null && "GET".equalsIgnoreCase(method.trim()) && isNotBlank(livenessPath) && livenessPath.equals(path);
    }

    /**
     * Whether a request the control plane serves carries a browser {@code Origin} that
     * {@code controlPlaneCorsAllowOrigin} does not allow (blank allows only loopback origins, and
     * same-host origins on a rebinding-safe host; {@code null} is never allowed by default). Such a request must be refused with
     * {@code 403} before any handler or expectation runs. A CORS preflight is not refused: it is
     * answered without allow headers instead. A request with no {@code Origin} is never refused.
     */
    public boolean isControlPlaneOriginRefused(String method, String path, String origin, String hostHeader, boolean corsPreflight) {
        if (origin == null || origin.isEmpty() || corsPreflight || !isControlPlaneRequest(method, path)) {
            return false;
        }
        return !org.mockserver.cors.CORSOriginPolicy.isControlPlaneOriginAllowed(configuration.controlPlaneCorsAllowOrigin(), configuration.controlPlaneTrustedHostSuffixes(), origin, hostHeader);
    }

    public boolean isControlPlaneOriginRefused(HttpRequest request) {
        if (request == null || request.getPath() == null || request.isAddressedToAnotherHost()) {
            return false;
        }
        return isControlPlaneOriginRefused(
            request.getMethod() != null ? request.getMethod().getValue() : null,
            request.getPath().getValue(),
            request.getFirstHeader(ORIGIN.toString()),
            org.mockserver.cors.CORSOriginPolicy.consistentHost(request.getHeader(HOST.toString())),
            CORSHeaders.isCorsPreflight(request)
        );
    }

    /**
     * Writes the {@code 403} for a request {@link #isControlPlaneOriginRefused(HttpRequest)} refuses.
     */
    public void writeControlPlaneOriginRefused(HttpRequest request, ResponseWriter responseWriter) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            String origin = escapeControlCharactersForLog(request.getFirstHeader(ORIGIN.toString()));
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.AUTHENTICATION_FAILED)
                    .setLogLevel(Level.INFO)
                    .setCorrelationId(request.getLogCorrelationId())
                    .setMessageFormat("control plane request refused with status 403 - origin {} is not allowed, set controlPlaneCorsAllowOrigin to allow it (a page MockServer serves itself at a host name that is not rebinding-safe can instead be allowed with controlPlaneTrustedHostSuffixes)")
                    .setArguments(origin)
            );
        }
        writeError(request, responseWriter, MockServerError.error(ErrorKind.FORBIDDEN, CONTROL_PLANE_ORIGIN_REFUSED_MESSAGE)
            .fix("set controlPlaneCorsAllowOrigin to allow this page's origin, or call the control plane from outside a browser")
            .build());
    }

    public static final String CONTROL_PLANE_ORIGIN_REFUSED_MESSAGE = "Forbidden for control plane - this browser origin is not allowed (see controlPlaneCorsAllowOrigin)";

    /**
     * True when at least one registered expectation currently carries respondBeforeBody=true.
     * Cheap lock-free gate for the early-response path: when false the caller can skip mapping
     * the request entirely, because firstMatchingEarlyExpectation would return null anyway.
     */
    public boolean hasEarlyExpectations() {
        return requestMatchers.hasEarlyExpectations();
    }

    /**
     * Cheap lock-free gate for matching a proxied binary message: when false no expectation can match a binary
     * message of these bytes, so {@link #firstMatchingExpectation} would return null for it.
     */
    public boolean mayMatchBinaryMessage(byte[] bytes) {
        return requestMatchers.mayMatchBinaryMessage(bytes);
    }

    @VisibleForTesting
    public List<Expectation> allMatchingExpectation(HttpRequest request) {
        if (requestMatchers.isEmpty()) {
            return Collections.emptyList();
        } else {
            // Forward matching ("does each expectation match this concrete request?"),
            // NOT the filter/reverse semantics of retrieveActiveExpectations — the
            // incoming request carries headers/cookies bare stubs lack, so reverse
            // matching would return nothing (this is what silently broke drift analysis).
            return requestMatchers.retrieveExpectationsMatchingRequest(request);
        }
    }

    public void postProcess(Expectation expectation) {
        requestMatchers.postProcess(expectation);
    }

    public java.util.Map<MatchDifference.Field, java.util.List<String>> findClosestMatchDiff(HttpRequest request) {
        if (requestMatchers.isEmpty()) {
            return null;
        }
        return requestMatchers.findClosestMatchDiff(request);
    }

    public RequestMatchers.ClosestMatchHint findClosestMatchHint(HttpRequest request) {
        return findClosestMatchHint(request, false);
    }

    /**
     * @param listEveryError true when the whole difference text will be shown; see {@link RequestMatchers#findClosestMatchHint(HttpRequest, boolean)}
     */
    public RequestMatchers.ClosestMatchHint findClosestMatchHint(HttpRequest request, boolean listEveryError) {
        if (requestMatchers.isEmpty()) {
            return null;
        }
        return requestMatchers.findClosestMatchHint(request, listEveryError);
    }

    private static final int DEBUG_MISMATCH_MAX_EXPECTATIONS = 100;

    public HttpResponse debugMismatch(HttpRequest request) {
        final String correlationId = UUIDService.getNonSecureUUID();
        final String timestamp = java.time.Instant.now().toString();
        try {
            final RequestDefinition requestDefinition = isNotBlank(request.getBodyAsString())
                ? getRequestDefinitionSerializer().deserialize(request.getBodyAsJsonOrXmlString())
                : request();
            if (!(requestDefinition instanceof HttpRequest)) {
                return jsonError(request, withLogFields(RequestErrors.invalid("the request matcher cannot be debugged", null, "is not an HTTP request matcher; only HTTP request matchers can be debugged"), correlationId, timestamp));
            }
            HttpRequest debugRequest = (HttpRequest) requestDefinition;

            List<HttpRequestMatcher> matchers = requestMatchers.retrieveRequestMatchers(null);
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            com.fasterxml.jackson.databind.node.ArrayNode expectationResults = objectMapper.createArrayNode();
            org.mockserver.validator.BoundedValidationErrors.Budget validationReports = new org.mockserver.validator.BoundedValidationErrors.Budget();

            int closestMatchFailures = Integer.MAX_VALUE;
            String closestMatchId = null;
            int closestMatchedFields = 0;
            // Approximate denominator, deliberately: this is the size of the whole match-field enum,
            // but HttpRequestPropertiesMatcher gates only 13 of those 19 fields. OPERATION, OPENAPI,
            // DNS_NAME, DNS_TYPE, DNS_CLASS and BINARY_BODY belong to other matcher types and are never
            // assessed for an HTTP expectation, yet are counted as matched below. Hard-coding 12 would be
            // no more correct — the evaluated set varies per expectation (PATH_PARAMETERS only when the
            // expectation declares them, JWT and CLIENT_IP only when configured), so an exact denominator would require
            // the matcher to report which fields it actually evaluated. matchedFieldCount is therefore
            // meaningful for comparing expectations against each other, not as an absolute score.
            int totalFields = MatchDifference.Field.values().length;
            boolean truncated = matchers.size() > DEBUG_MISMATCH_MAX_EXPECTATIONS;
            int evaluateCount = Math.min(matchers.size(), DEBUG_MISMATCH_MAX_EXPECTATIONS);

            for (int i = 0; i < evaluateCount; i++) {
                HttpRequestMatcher matcher = matchers.get(i);
                Expectation expectation = matcher.getExpectation();
                // a used-up expectation still writing its last response fails with no differences
                if (expectation != null && !expectation.isActive()) {
                    continue;
                }
                com.fasterxml.jackson.databind.node.ObjectNode matchResult = objectMapper.createObjectNode();
                if (expectation != null) {
                    matchResult.put("expectationId", expectation.getId());
                    if (expectation.getHttpRequest() instanceof HttpRequest) {
                        HttpRequest expRequest = (HttpRequest) expectation.getHttpRequest();
                        matchResult.put("expectationPath", expRequest.getPath() != null ? expRequest.getPath().getValue() : "");
                        matchResult.put("expectationMethod", expRequest.getMethod() != null ? expRequest.getMethod().getValue() : "");
                    }
                }

                HttpRequest clonedRequest = debugRequest.clone();
                // collectAllDifferences: rank by closeness, which requires knowing how many fields
                // actually differed. Matching normally fails fast on the first non-matching field,
                // so every mismatched expectation would record exactly one difference, every
                // candidate would tie on the count, and "closest" would collapse to "first
                // registered". The flag is scoped to this evaluation and does not affect the
                // matching path for real requests.
                MatchDifference matchDifference = new org.mockserver.matchers.ValidationReportLimitedMatchDifference(true, clonedRequest, validationReports)
                    .suppressMatchResultLogging()
                    .collectAllDifferences()
                    .listEveryError();
                boolean matches = matcher.matches(matchDifference, clonedRequest);
                matchResult.put("matches", matches);

                if (!matches) {
                    java.util.Map<MatchDifference.Field, List<String>> allDifferences = matchDifference.getAllDifferences();
                    int failures = allDifferences.size();
                    int matchedFields = totalFields - failures;
                    matchResult.put("matchedFieldCount", matchedFields);
                    matchResult.put("totalFieldCount", totalFields);

                    // shown as the event log shows a mismatch: with redactSecretsInLog on, through the mask
                    RequestMatchExplainer.addDifferences(objectMapper, matchResult, matchDifference,
                        org.mockserver.error.MismatchMask.forLog(configuration, expectation == null ? null : expectation.getHttpRequest(), clonedRequest), false);
                    RequestMatchExplainer.addAnyOfBranches(objectMapper, matchResult, matcher, clonedRequest, validationReports);

                    if (failures < closestMatchFailures && expectation != null) {
                        closestMatchFailures = failures;
                        closestMatchId = expectation.getId();
                        closestMatchedFields = matchedFields;
                    }
                } else {
                    matchResult.put("matchedFieldCount", totalFields);
                    matchResult.put("totalFieldCount", totalFields);
                }

                expectationResults.add(matchResult);
            }

            com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
            resultNode.put("correlationId", correlationId);
            resultNode.put("timestamp", timestamp);
            resultNode.put("totalExpectations", matchers.size());
            resultNode.put("evaluatedExpectations", evaluateCount);
            if (truncated) {
                resultNode.put("truncated", true);
                resultNode.put("maxExpectationsEvaluated", DEBUG_MISMATCH_MAX_EXPECTATIONS);
            }
            if (closestMatchId != null) {
                com.fasterxml.jackson.databind.node.ObjectNode closestMatch = objectMapper.createObjectNode();
                closestMatch.put("expectationId", closestMatchId);
                closestMatch.put("matchedFields", closestMatchedFields);
                closestMatch.put("totalFields", totalFields);
                resultNode.set("closestMatch", closestMatch);
            }
            resultNode.set("results", expectationResults);

            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setCorrelationId(correlationId)
                    .setMessageFormat("exception handling debugMismatch request:{}error:{}")
                    .setArguments(request, e.getMessage())
                    .setThrowable(e)
            );
            return jsonError(request, withLogFields(RequestErrors.fromException(ErrorKind.INVALID_REQUEST, "incorrect request matcher json format", e), correlationId, timestamp));
        }
    }

    // the correlationId and timestamp the debugMismatch and explain errors carried before the house format, kept so callers reading them still find them
    private static MockServerError withLogFields(MockServerError error, String correlationId, String timestamp) {
        MockServerError withTimestamp = error.withField("timestamp", timestamp);
        return correlationId == null ? withTimestamp : withTimestamp.withField("correlationId", correlationId);
    }

    private static final int EXPLAIN_UNMATCHED_MAX_EXPECTATIONS = 50;
    static final int EXPLAIN_UNMATCHED_EVALUATION_BUDGET = 500;
    static final int EXPLAIN_UNMATCHED_FIXES_PER_REQUEST = 5;

    /**
     * Retrieves recent requests that matched no expectation and, for each, computes
     * ranked closest-expectation diagnostics with remediation hints.
     *
     * With {@code "suggestFixes": true}, each of the closest five non-matching expectations also carries a
     * {@code suggestedFix}: a JSON patch that would make it match the request. Nothing is applied.
     *
     * @param request the control-plane request (body may contain {@code {"limit":N, "suggestFixes":true}})
     * @return a JSON response containing an array of unmatched requests with diagnostics
     */
    public HttpResponse explainUnmatched(HttpRequest request) {
        return explainUnmatched(request, null);
    }

    private HttpResponse explainUnmatched(HttpRequest request, List<RequestDefinition> quoted) {
        final String correlationId = UUIDService.getNonSecureUUID();
        final String timestamp = java.time.Instant.now().toString();
        try {
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();

            // parse optional limit and suggestFixes from body
            int limit = 10;
            boolean suggestFixes = false;
            if (isNotBlank(request.getBodyAsString())) {
                try {
                    com.fasterxml.jackson.databind.JsonNode body = objectMapper.readTree(request.getBodyAsJsonOrXmlString());
                    if (body.has("limit")) {
                        limit = body.get("limit").asInt(10);
                    }
                    suggestFixes = body.path("suggestFixes").asBoolean(false);
                } catch (Exception ignored) {
                    // no valid JSON body -- use default
                }
            }
            final ExpectationFixSuggester fixSuggester = suggestFixes
                ? new ExpectationFixSuggester(objectMapper, getExpectationSerializer(), getRequestDefinitionSerializer(), new org.mockserver.matchers.MatcherBuilder(configuration, mockServerLogger))
                : null;

            CompletableFuture<HttpResponse> responseFuture = new CompletableFuture<>();
            // handed over only through the completed future: after a timeout the callback may still be running
            java.util.concurrent.atomic.AtomicReference<List<RequestDefinition>> explainedRequests = new java.util.concurrent.atomic.AtomicReference<>(Collections.emptyList());

            mockServerLog.retrieveUnmatchedRequests(limit, unmatchedEntries -> {
                try {
                    List<RequestDefinition> explained = new ArrayList<>();
                    com.fasterxml.jackson.databind.node.ArrayNode unmatchedArray = objectMapper.createArrayNode();
                    int totalEvaluations = 0;
                    boolean truncated = false;
                    org.mockserver.validator.BoundedValidationErrors.Budget validationReports = new org.mockserver.validator.BoundedValidationErrors.Budget();

                    for (LogEntry entry : unmatchedEntries) {
                        if (truncated) {
                            break;
                        }
                        RequestDefinition requestDef = entry.getHttpRequest();
                        if (!(requestDef instanceof HttpRequest)) {
                            continue;
                        }
                        HttpRequest unmatchedRequest = (HttpRequest) requestDef;
                        explained.add(unmatchedRequest);
                        // a suggested fix never copies a value the event log redacts
                        org.mockserver.fixture.FixtureRedactor redactor = LogEntry.eventLogRedactor(configuration);
                        org.mockserver.fixture.SensitiveValueMatcher sensitiveValues = org.mockserver.fixture.SensitiveValueMatcher.of(redactor == null ? null : redactor.sensitiveValues(new RequestDefinition[]{unmatchedRequest}, null));
                        com.fasterxml.jackson.databind.node.ObjectNode requestNode = objectMapper.createObjectNode();
                        requestNode.put("timestamp", entry.getTimestamp());
                        requestNode.put("method", unmatchedRequest.getMethod() != null ? unmatchedRequest.getMethod().getValue() : "");
                        requestNode.put("path", org.mockserver.error.MismatchMask.pathForLog(configuration, activeExpectations(), unmatchedRequest.getPath() != null ? unmatchedRequest.getPath().getValue() : ""));

                        // compute per-expectation diffs, ranked by closeness
                        List<HttpRequestMatcher> matchers = requestMatchers.retrieveRequestMatchers(null);
                        int evaluateCount = Math.min(matchers.size(), EXPLAIN_UNMATCHED_MAX_EXPECTATIONS);

                        // collect results with their failure count for sorting
                        List<com.fasterxml.jackson.databind.node.ObjectNode> expResults = new ArrayList<>();
                        java.util.Map<com.fasterxml.jackson.databind.node.ObjectNode, Expectation> expectationsByResult = new java.util.IdentityHashMap<>();

                        for (int i = 0; i < evaluateCount; i++) {
                            if (totalEvaluations >= EXPLAIN_UNMATCHED_EVALUATION_BUDGET) {
                                truncated = true;
                                break;
                            }
                            HttpRequestMatcher matcher = matchers.get(i);
                            Expectation expectation = matcher.getExpectation();
                            // a used-up expectation still writing its last response fails with no differences
                            if (expectation == null || !expectation.isActive()) {
                                continue;
                            }
                            com.fasterxml.jackson.databind.node.ObjectNode expResult = RequestMatchExplainer.compareFields(objectMapper, matcher, expectation, unmatchedRequest, configuration, validationReports);
                            totalEvaluations++;
                            expResults.add(expResult);
                            expectationsByResult.put(expResult, expectation);
                        }

                        // sort by fewest differing fields first (closest match first)
                        expResults.sort((a, b) -> Integer.compare(
                            a.path("differingFieldCount").asInt(Integer.MAX_VALUE),
                            b.path("differingFieldCount").asInt(Integer.MAX_VALUE)
                        ));

                        com.fasterxml.jackson.databind.node.ArrayNode closestExpectations = objectMapper.createArrayNode();
                        int fixesSuggested = 0;
                        for (com.fasterxml.jackson.databind.node.ObjectNode expResult : expResults) {
                            if (fixSuggester != null && fixesSuggested < EXPLAIN_UNMATCHED_FIXES_PER_REQUEST && !expResult.path("matches").asBoolean()) {
                                Expectation closeExpectation = expectationsByResult.get(expResult);
                                expResult.set("suggestedFix", fixSuggester.suggest(closeExpectation, unmatchedRequest, ExpectationFixSuggester.differingFields(expResult), fixSensitiveValues(closeExpectation, unmatchedRequest, sensitiveValues)));
                                fixesSuggested++;
                            }
                            closestExpectations.add(expResult);
                        }
                        requestNode.set("closestExpectations", closestExpectations);
                        requestNode.put("totalExpectationsEvaluated", expResults.size());

                        unmatchedArray.add(requestNode);
                    }

                    com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
                    resultNode.put("correlationId", correlationId);
                    resultNode.put("timestamp", timestamp);
                    resultNode.put("unmatchedRequestCount", unmatchedArray.size());
                    resultNode.put("truncated", truncated);
                    resultNode.set("unmatchedRequests", unmatchedArray);

                    explainedRequests.set(explained);
                    responseFuture.complete(response()
                        .withStatusCode(OK.code())
                        .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8));
                } catch (Exception e) {
                    responseFuture.completeExceptionally(e);
                }
            });

            HttpResponse explanation = responseFuture.get(configuration.maxFutureTimeoutInMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (quoted != null) {
                quoted.addAll(explainedRequests.get());
            }
            return explanation;
        } catch (Exception e) {
            return explainFailure(request, e);
        }
    }

    // the expectations a mismatch summary is explained against, read only when redactSecretsInLog needs them
    private Iterable<Expectation> activeExpectations() {
        return () -> requestMatchers.sortedRequestMatchers().stream().map(HttpRequestMatcher::getExpectation).iterator();
    }

    // the values a suggested fix must not copy: with redactSecretsInLog on, also every value the mismatch's mask hides,
    // in each spelling it hides it in
    private org.mockserver.fixture.SensitiveValueMatcher fixSensitiveValues(Expectation expectation, HttpRequest request, org.mockserver.fixture.SensitiveValueMatcher sensitiveValues) {
        org.mockserver.error.MismatchMask mask = org.mockserver.error.MismatchMask.forLog(configuration, expectation.getHttpRequest(), request);
        if (mask == null) {
            return sensitiveValues;
        }
        List<String> values = new ArrayList<>(LogEntry.eventLogRedactor(configuration).sensitiveValues(new RequestDefinition[]{request}, null));
        values.addAll(mask.values());
        // nor a mask, which would not match what the client sends
        values.add(org.mockserver.fixture.FixtureRedactor.REDACTED_PLACEHOLDER);
        values.add(org.mockserver.error.MismatchMask.MASKED_TEXT);
        return org.mockserver.fixture.SensitiveValueMatcher.of(values);
    }

    static final int EXPLAIN_REQUEST_EVALUATION_BUDGET = 500;

    private org.mockserver.llm.ExplanationNarrator explanationNarrator;

    private synchronized org.mockserver.llm.ExplanationNarrator getExplanationNarrator() {
        if (explanationNarrator == null) {
            explanationNarrator = new org.mockserver.llm.ExplanationNarrator(configuration);
        }
        return explanationNarrator;
    }

    /**
     * {@link #explain(HttpRequest)}, plus, with {@code ?narrate=true}, an AI-generated summary from the configured LLM
     * backend in a {@code narration} field; the LLM call runs off the calling thread and is bounded by its timeout.
     */
    CompletableFuture<HttpResponse> explainWithOptionalNarration(HttpRequest request) {
        if (!org.mockserver.llm.ExplanationNarrator.requested(request)) {
            return CompletableFuture.completedFuture(explain(request));
        }
        List<RequestDefinition> quoted = new ArrayList<>();
        HttpResponse deterministic = explain(request, quoted);
        quoted.addAll(expectationRequestMatchers(requestMatchers.sortedRequestMatchers(), EXPLAIN_REQUEST_EVALUATION_BUDGET));
        return getExplanationNarrator().narrate(deterministic, quoted, llmCompletionService, llmBackend);
    }

    /**
     * {@link #explainUnmatched(HttpRequest)}, plus, with {@code ?narrate=true}, an AI-generated summary as
     * {@link #explainWithOptionalNarration(HttpRequest)} adds.
     */
    CompletableFuture<HttpResponse> explainUnmatchedWithOptionalNarration(HttpRequest request) {
        if (!org.mockserver.llm.ExplanationNarrator.requested(request)) {
            return CompletableFuture.completedFuture(explainUnmatched(request));
        }
        List<RequestDefinition> quoted = new ArrayList<>();
        HttpResponse deterministic = explainUnmatched(request, quoted);
        quoted.addAll(expectationRequestMatchers(requestMatchers.retrieveRequestMatchers(null), EXPLAIN_UNMATCHED_MAX_EXPECTATIONS));
        return getExplanationNarrator().narrate(deterministic, quoted, llmCompletionService, llmBackend);
    }

    // the facts quote the expectations' matcher values too, so their credential values are scrubbed from the prompt
    private static List<RequestDefinition> expectationRequestMatchers(List<HttpRequestMatcher> matchers, int limit) {
        List<RequestDefinition> definitions = new ArrayList<>();
        for (HttpRequestMatcher matcher : matchers) {
            if (definitions.size() >= limit) {
                break;
            }
            if (matcher.getExpectation() != null && matcher.getExpectation().getHttpRequest() != null) {
                definitions.add(matcher.getExpectation().getHttpRequest());
            }
        }
        return definitions;
    }

    private void writeWhenComplete(HttpRequest request, ResponseWriter responseWriter, boolean warDeployment, CompletableFuture<HttpResponse> response) {
        if (warDeployment || response.isDone()) {
            HttpResponse completed;
            try {
                completed = response.join();
            } catch (Exception e) {
                completed = unexpectedFailure(request, e);
            }
            responseWriter.writeResponse(request, completed, true);
        } else {
            // a timed-out narration completes on the JDK's shared delay thread, so the write hops to the scheduler
            response.whenComplete((completed, throwable) -> scheduler.submit(() -> responseWriter.writeResponse(request, completed != null ? completed : unexpectedFailure(request, throwable), true)));
        }
    }

    private org.mockserver.templates.TemplateDryRun templateDryRun;

    private synchronized org.mockserver.templates.TemplateDryRun getTemplateDryRun() {
        if (templateDryRun == null) {
            templateDryRun = new org.mockserver.templates.TemplateDryRun(configuration);
        }
        return templateDryRun;
    }

    private static final java.util.Set<LogEntry.LogMessageType> EXPLAINABLE_REQUEST_TYPES = java.util.EnumSet.of(
        LogEntry.LogMessageType.RECEIVED_REQUEST, LogEntry.LogMessageType.EXPECTATION_RESPONSE, LogEntry.LogMessageType.FORWARDED_REQUEST,
        LogEntry.LogMessageType.NO_MATCH_RESPONSE
    );

    /**
     * Explains, for one recorded request (by its log {@code correlationId}), which expectation would serve it now and
     * why each expectation evaluated ahead of that one was passed over. Recomputed on demand against the current
     * expectations: nothing is recorded per request, so the result says whether the expectations changed since.
     *
     * @param request the control-plane request: {@code ?correlationId=} or a body {@code {"correlationId":"..."}}
     */
    public HttpResponse explain(HttpRequest request) {
        return explain(request, null);
    }

    private HttpResponse explain(HttpRequest request, List<RequestDefinition> quoted) {
        // the explanation reads the entries after the query returns them
        try (MockServerEventLog.LogRead ignored = mockServerLog.openRead()) {
            return explainReadingLog(request, quoted);
        }
    }

    private HttpResponse explainReadingLog(HttpRequest request, List<RequestDefinition> quoted) {
        final String timestamp = java.time.Instant.now().toString();
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String correlationId = request.getFirstQueryStringParameter("correlationId");
            if (isBlank(correlationId) && isNotBlank(request.getBodyAsString())) {
                try {
                    correlationId = objectMapper.readTree(request.getBodyAsJsonOrXmlString()).path("correlationId").asText("");
                } catch (Exception ignored) {
                    // not JSON: reported below as a missing correlationId
                }
            }
            if (isBlank(correlationId)) {
                return jsonError(request, withLogFields(RequestErrors.required("the request to explain is not named", "?correlationId", "give its correlation id as ?correlationId=<id> or a body {\"correlationId\":\"<id>\"}"), null, timestamp));
            }

            // read before the entries: a stream leaves the open set only after its response entry is published
            String openStreamExpectationId = openMockedStreams.expectationIdOf(correlationId);
            CompletableFuture<List<LogEntry>> entriesFuture = new CompletableFuture<>();
            mockServerLog.retrieveLogEntriesByCorrelationId(correlationId, entriesFuture::complete);
            List<LogEntry> entries = entriesFuture.get(configuration.maxFutureTimeoutInMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);

            LogEntry requestEntry = null;
            String arrivalExpectationId = null;
            boolean arrivalNoMatch = false;
            boolean arrivalForwardedWithoutExpectation = false;
            boolean arrivalRespondedWithoutExpectation = false;
            LogEntry forwardFailure = null;
            for (LogEntry entry : entries) {
                if (!EXPLAINABLE_REQUEST_TYPES.contains(entry.getType())) {
                    continue;
                }
                if (entry.getHttpRequest() != null && (requestEntry == null || entry.getType() == LogEntry.LogMessageType.RECEIVED_REQUEST && requestEntry.getType() != LogEntry.LogMessageType.RECEIVED_REQUEST)) {
                    requestEntry = entry;
                }
                // a failed forward's 502 is a NO_MATCH_RESPONSE too, carrying the id of the expectation whose forward failed
                boolean failedForward = entry.getType() == LogEntry.LogMessageType.NO_MATCH_RESPONSE && FORWARD_FAILURE_MESSAGE_FORMAT.equals(entry.getMessageFormat());
                if (failedForward && forwardFailure == null) {
                    forwardFailure = entry;
                }
                if (isNotBlank(entry.getExpectationId()) && entry.getType() != LogEntry.LogMessageType.RECEIVED_REQUEST) {
                    arrivalExpectationId = entry.getExpectationId();
                } else if (failedForward) {
                    arrivalForwardedWithoutExpectation = true;
                } else if (entry.getType() == LogEntry.LogMessageType.NO_MATCH_RESPONSE) {
                    arrivalNoMatch = true;
                } else if (entry.getType() == LogEntry.LogMessageType.FORWARDED_REQUEST) {
                    arrivalForwardedWithoutExpectation = true;
                } else if (entry.getType() == LogEntry.LogMessageType.EXPECTATION_RESPONSE) {
                    arrivalRespondedWithoutExpectation = true;
                }
            }
            if (arrivalExpectationId == null && openStreamExpectationId != null) {
                arrivalExpectationId = openStreamExpectationId;
            }
            if (requestEntry == null) {
                return jsonError(request, withLogFields(RequestErrors.notFound("no request is recorded with this correlationId", "?correlationId", correlationId,
                    "it may never have been received, or been cleared or evicted from the event log; raise maxLogEntries to keep more"), correlationId, timestamp));
            }
            if (!(requestEntry.getHttpRequest() instanceof HttpRequest)) {
                return jsonError(request, withLogFields(RequestErrors.invalid("the request cannot be explained", "?correlationId", "names a request that is not HTTP; only HTTP requests can be explained"), correlationId, timestamp));
            }
            HttpRequest recordedRequest = (HttpRequest) requestEntry.getHttpRequest();
            boolean bodyTruncated = recordedRequest.containsHeader(org.mockserver.log.MockServerEventLog.TRUNCATED_BODY_HEADER);
            if (bodyTruncated) {
                recordedRequest = recordedRequest.clone().removeHeader(org.mockserver.log.MockServerEventLog.TRUNCATED_BODY_HEADER);
            }

            org.mockserver.fixture.FixtureRedactor redactor = LogEntry.eventLogRedactor(configuration);
            org.mockserver.fixture.SensitiveValueMatcher sensitiveValues = org.mockserver.fixture.SensitiveValueMatcher.of(redactor == null ? null : redactor.sensitiveValues(new RequestDefinition[]{recordedRequest}, null));
            if (quoted != null) {
                quoted.add(recordedRequest);
            }

            com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
            resultNode.put("correlationId", correlationId);
            resultNode.put("timestamp", timestamp);
            resultNode.put("recomputed", true);
            resultNode.put("note", "recomputed now against the current expectations, scenario states and remaining Times, so it can differ from what happened when the request arrived");

            com.fasterxml.jackson.databind.node.ObjectNode requestNode = resultNode.putObject("request");
            requestNode.put("timestamp", requestEntry.getTimestamp());
            requestNode.put("method", recordedRequest.getMethod() != null ? recordedRequest.getMethod().getValue() : "");
            requestNode.put("path", org.mockserver.error.MismatchMask.pathForLog(configuration, activeExpectations(), recordedRequest.getPath() != null ? recordedRequest.getPath().getValue() : ""));
            if (bodyTruncated) {
                requestNode.put("bodyTruncated", true);
                requestNode.put("bodyTruncatedNote", "the event log kept only the first maxLoggedBodyBytes of this body, so body matching is re-checked against that truncated copy");
            }

            String arrivalOutcome = arrivalExpectationId != null ? "MATCHED"
                : arrivalNoMatch ? "NO_MATCH"
                : arrivalForwardedWithoutExpectation ? "FORWARDED_WITHOUT_EXPECTATION"
                : arrivalRespondedWithoutExpectation ? "RESPONDED_WITHOUT_EXPECTATION"
                : "UNKNOWN";
            com.fasterxml.jackson.databind.node.ObjectNode arrivalNode = resultNode.putObject("atArrival");
            arrivalNode.put("outcome", arrivalOutcome);
            if (arrivalExpectationId != null) {
                arrivalNode.put("expectationId", arrivalExpectationId);
                final String servedId = arrivalExpectationId;
                arrivalNode.put("expectationStillStored", requestMatchers.sortedRequestMatchers().stream()
                    .anyMatch(matcher -> matcher.getExpectation() != null && servedId.equals(matcher.getExpectation().getId())));
            }
            if (forwardFailure != null) {
                ForwardFailureExplainer.describeFailure(arrivalNode.putObject("forwardFailure"), forwardFailure, configuration);
            }

            long lastModified = requestMatchers.lastModifiedEpochMillis();
            // same-millisecond changes are ambiguous, so they count as changed
            resultNode.put("expectationsChangedSince", lastModified >= requestEntry.getEpochTime());
            if (lastModified > 0) {
                resultNode.put("expectationsLastChanged", java.time.Instant.ofEpochMilli(lastModified).toString());
            }

            com.fasterxml.jackson.databind.node.ObjectNode explanation = RequestMatchExplainer.explain(objectMapper, requestMatchers, configuration, recordedRequest, sensitiveValues, EXPLAIN_REQUEST_EVALUATION_BUDGET);
            String matchedNowId = explanation.has("matchedExpectation") ? explanation.path("matchedExpectation").path("expectationId").asText() : null;
            if ("MATCHED".equals(arrivalOutcome)) {
                resultNode.put("sameOutcomeAsAtArrival", arrivalExpectationId.equals(matchedNowId));
            } else if ("NO_MATCH".equals(arrivalOutcome) || "FORWARDED_WITHOUT_EXPECTATION".equals(arrivalOutcome)) {
                resultNode.put("sameOutcomeAsAtArrival", matchedNowId == null);
            }
            resultNode.setAll(explanation);

            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return explainFailure(request, e);
        }
    }

    /**
     * Lints the expectations in the body (one or an array), without storing them, or the active stored expectations
     * when the body is empty. Advisory: nothing is rejected or changed. See {@link ExpectationLinter}.
     */
    public HttpResponse lint(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            com.fasterxml.jackson.databind.node.ObjectNode result = isBlank(body)
                ? ExpectationLinter.lintStored(objectMapper, requestMatchers)
                : ExpectationLinter.lintJson(objectMapper, getExpectationSerializer(), body);
            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            try {
                return explainError(objectMapper, BAD_REQUEST.code(), "failed to lint expectations: " + e.getMessage(), null, java.time.Instant.now().toString());
            } catch (Exception jsonError) {
                return unexpectedFailure(request, jsonError);
            }
        }
    }

    static final int EXPLAIN_FORWARD_FAILURES_MAX = 20;

    /**
     * The most recent failed forwards in the event log, or the one with {@code correlationId}, each with the reason its
     * {@code 502} gave, redacted as the event log is. See {@link ForwardFailureExplainer}. Answers {@code 404} when a
     * {@code correlationId} is given and no failed forward is recorded with it.
     *
     * @param correlationId one request's log correlation id, or {@code null} for the most recent failures
     * @param limit         how many of the most recent failures, capped at {@value #EXPLAIN_FORWARD_FAILURES_MAX}
     */
    public HttpResponse explainForwardFailures(String correlationId, int limit) throws Exception {
        try (MockServerEventLog.LogRead ignored = mockServerLog.openRead()) {
            return explainForwardFailuresReadingLog(correlationId, limit);
        }
    }

    private HttpResponse explainForwardFailuresReadingLog(String correlationId, int limit) throws Exception {
        final String timestamp = java.time.Instant.now().toString();
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        CompletableFuture<List<LogEntry>> failuresFuture = new CompletableFuture<>();
        mockServerLog.retrieveForwardFailures(isBlank(correlationId) ? null : correlationId, Math.max(1, Math.min(limit, EXPLAIN_FORWARD_FAILURES_MAX)), failuresFuture::complete);
        List<LogEntry> failures = failuresFuture.get(configuration.maxFutureTimeoutInMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        if (isNotBlank(correlationId) && failures.isEmpty()) {
            return withLogFields(RequestErrors.notFound("no failed forward is recorded with this correlationId", "?correlationId", correlationId,
                "the request may not have been forwarded, its forward may have succeeded, or it was cleared or evicted from the event log; failed forwards are recorded only at logLevel INFO or more detailed"), correlationId, timestamp)
                .toResponse(null, ErrorForm.JSON);
        }
        com.fasterxml.jackson.databind.node.ObjectNode result = ForwardFailureExplainer.explain(objectMapper, failures, configuration);
        result.put("timestamp", timestamp);
        if (failures.isEmpty()) {
            result.put("note", "no failed forward is recorded; failed forwards are recorded only at logLevel INFO or more detailed, and are cleared or evicted with the event log (see maxLogEntries)");
        }
        return response()
            .withStatusCode(OK.code())
            .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
    }

    /**
     * Renders a template against a sample request without an expectation, as {@code PUT /mockserver/template/test}
     * does: on the dry run's own threads, completed within the template timeout plus a grace period.
     */
    public CompletableFuture<HttpResponse> testTemplate(HttpRequest request) {
        return getTemplateDryRun().test(request);
    }

    private static MockServerError clusterUnreachable(org.mockserver.cluster.ClusterFanInException exception) {
        return MockServerError.error(ErrorKind.UPSTREAM_FAILED, "not every cluster node answered, so the result would be incomplete")
            .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, "could not be reached")
                .location("cluster").found(String.join(", ", exception.getUnreachablePeers())).build())
            .fix("check every cluster node is running and reachable from this one, then try again")
            .build();
    }

    // MockServer's forward-target policy refused the host; its own message names the host and the setting
    private static MockServerError forwardTargetRefused(String summary, IllegalArgumentException blocked) {
        return MockServerError.error(ErrorKind.FORBIDDEN, summary)
            .problem(SchemaProblem.problem(SchemaProblem.Kind.NOT_ALLOWED, String.valueOf(blocked.getMessage())).location("host").build())
            .fix("send to a host the forward policy allows, or change forwardProxyAllowedHosts and forwardProxyDeniedHosts")
            .build();
    }

    private static MockServerError asyncApiUnavailable() {
        return MockServerError.error(ErrorKind.NOT_SUPPORTED, "AsyncAPI message-broker mocking is not installed")
            .fix("add org.mock-server:mockserver-async to the classpath at the same version as mockserver-core (the mockserver-bom manages that version); the standalone jar and the Docker images bundle it, and where a build does not, mounting the jar into /libs puts it on the classpath")
            .build();
    }

    // the event log did not answer in time: 503 naming the timeout, not a fault
    private HttpResponse explainFailure(HttpRequest request, Throwable throwable) {
        if (throwable instanceof java.util.concurrent.TimeoutException) {
            return jsonError(request, MockServerError.error(ErrorKind.TIMED_OUT, "the event log did not answer in time")
                .fix("try again, or raise maxFutureTimeoutInMillis, now " + configuration.maxFutureTimeoutInMillis() + "ms")
                .build());
        }
        return unexpectedFailure(request, throwable);
    }

    private static HttpResponse explainError(com.fasterxml.jackson.databind.ObjectMapper objectMapper, int statusCode, String error, String correlationId, String timestamp) throws com.fasterxml.jackson.core.JsonProcessingException {
        com.fasterxml.jackson.databind.node.ObjectNode errorNode = objectMapper.createObjectNode();
        errorNode.put("error", error);
        if (correlationId != null) {
            errorNode.put("correlationId", correlationId);
        }
        errorNode.put("timestamp", timestamp);
        return response()
            .withStatusCode(statusCode)
            .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(errorNode), MediaType.JSON_UTF_8);
    }

    public void log(LogEntry logEntry) {
        if (mockServerLog != null) {
            mockServerLog.add(logEntry);
        }
    }

    public HttpResponse retrieve(HttpRequest request) {
        return retrieve(request, null);
    }

    /**
     * @param boundNamespace the namespace whose active expectations a caller bound to namespaces is retrieving, used in
     *                       place of any the request names and without global expectations; null otherwise
     */
    private HttpResponse retrieve(HttpRequest request, String boundNamespace) {
        // a retrieve that returns the log entries themselves formats them after the query returns them
        try (MockServerEventLog.LogRead ignored = mockServerLog.openRead()) {
            return retrieveReadingLog(request, boundNamespace);
        } catch (org.mockserver.matchers.UnusableMatcherException unusable) {
            throw unusableRequestMatcher(request, unusable, "nothing was retrieved");
        }
    }

    private static MockServerErrorException unusableRequestMatcher(HttpRequest request, org.mockserver.matchers.UnusableMatcherException unusable, String outcome) {
        return unusableRequestMatcher(request, unusable, outcome, "$", "");
    }

    /**
     * A clear, retrieve or verification whose request matcher cannot be built, such as one holding a schema that does
     * not compile, answered 400 the same way whether it filters expectations or the log. Built only on that failure.
     *
     * @param location the location of the request matcher in the request body, such as {@code $.httpRequest}
     * @param pointer  the same place as a JSON pointer, such as {@code /httpRequest}
     */
    private static MockServerErrorException unusableRequestMatcher(HttpRequest request, org.mockserver.matchers.UnusableMatcherException unusable, String outcome, String location, String pointer) {
        String bodyLocation = location + ".body";
        String bodyPointer = pointer + "/body";
        List<SchemaProblem> problems = new ArrayList<>();
        long notShown = 0;
        RequestDefinition requestDefinition = unusable.getRequestDefinition();
        Body<?> body = requestDefinition instanceof HttpRequest ? ((HttpRequest) requestDefinition).getBody() : null;
        if (body instanceof XmlSchemaBody && ((XmlSchemaBody) body).getValue() != null) {
            org.mockserver.validator.SchemaProblemReport report = org.mockserver.validator.xmlschema.XmlSchemaValidator.compileProblems(((XmlSchemaBody) body).getValue(), ((XmlSchemaBody) body).getSourceUri());
            for (SchemaProblem problem : report.getProblems()) {
                problems.add(SchemaProblem.problem(SchemaProblem.Kind.SCHEMA_INVALID, "XML schema is invalid: " + org.mockserver.validator.jsonschema.JsonSchemaDefinitionChecker.withoutCredentials(problem.line()))
                    .schemaType(SchemaProblem.SchemaType.XML_SCHEMA).location(bodyLocation).pointer(bodyPointer).build());
            }
            notShown = Math.max(0, report.getErrorCount() - report.getProblems().size());
        } else if (body instanceof JsonSchemaBody && ((JsonSchemaBody) body).getValue() != null && ((JsonSchemaBody) body).getValue().trim().endsWith("}")) {
            org.mockserver.validator.jsonschema.JsonSchemaDefinitionChecker.Result result = org.mockserver.validator.jsonschema.JsonSchemaDefinitionChecker.check(((JsonSchemaBody) body).getValue(), false);
            for (String problem : result.getCompileProblems()) {
                problems.add(SchemaProblem.problem(SchemaProblem.Kind.SCHEMA_INVALID, "JSON schema " + problem)
                    .schemaType(SchemaProblem.SchemaType.JSON_SCHEMA).location(bodyLocation).pointer(bodyPointer).build());
            }
            notShown = result.getOmittedCompileProblems();
        }
        if (problems.isEmpty()) {
            // MockServer's own words for why the matcher cannot be built, one problem per line it lists
            String[] lines = String.valueOf(unusable.getMessage()).split("\\R");
            String heading = lines[0].replaceFirst(",? ?\\d+ errors?:$", "");
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].startsWith(" - ")) {
                    problems.add(SchemaProblem.problem(SchemaProblem.Kind.OTHER, heading + ": " + lines[i].substring(3)).build());
                }
            }
            if (problems.isEmpty()) {
                SchemaProblem.Builder problem = SchemaProblem.problem(SchemaProblem.Kind.OTHER, String.join(" ", lines));
                problems.add((body instanceof JsonSchemaBody || body instanceof XmlSchemaBody ? problem.location(bodyLocation).pointer(bodyPointer) : problem).build());
            }
        }
        return new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, "invalid request matcher, so " + outcome)
            .problems(problems)
            .problemsNotShown(notShown)
            .credentials(org.mockserver.error.Credentials.in(request.getBodyAsJsonOrXmlString()))
            .build());
    }

    private HttpResponse retrieveReadingLog(HttpRequest request, String boundNamespace) {
        final String logCorrelationId = UUIDService.getNonSecureUUID();
        CompletableFuture<HttpResponse> httpResponseFuture = new CompletableFuture<>();
        HttpResponse response = response().withStatusCode(OK.code());
        if (request != null) {
            try {
                // The body is either a request matcher or an ExpectationId pointer (i.e. {"id": "..."}),
                // exactly as for clear and verify. An ExpectationId is resolved to the request definition
                // of that expectation, so recorded requests, responses and log messages are filtered by
                // the same request that verify(ExpectationId) filters them by. The id must be parsed
                // BEFORE the body reaches the request definition serializer, which rejects {"id": "..."}
                // on schema validation.
                final String body = isNotBlank(request.getBodyAsString()) ? request.getBodyAsJsonOrXmlString() : null;
                final ExpectationId expectationId = body != null ? parseExpectationId(body) : null;
                final RequestDefinition requestDefinition;
                if (expectationId != null) {
                    if (boundNamespace != null) {
                        requireInBoundNamespace(expectationId, boundNamespace);
                    }
                    requestDefinition = resolveExpectationIdAnswering400(expectationId);
                    if (requestDefinition == null) {
                        // fail closed - a filter that resolved to nothing must not degrade into "match everything"
                        throw RequestErrors.unknownExpectationId(expectationId.getId());
                    }
                } else {
                    requestDefinition = body != null ? getRequestDefinitionSerializer().deserialize(body) : request();
                }
                if (requestDefinition != null) {
                    requestDefinition.withLogCorrelationId(logCorrelationId);
                }
                Format format = parameter(request, "format", Format.class, "JSON");
                RetrieveType type = parameter(request, "type", RetrieveType.class, "REQUESTS");
                final String correlationIdFilter = request.getFirstQueryStringParameter("correlationId");
                // Optional namespace (tenant) filter for ACTIVE_EXPECTATIONS retrieval:
                // ?namespace=T (or the configured namespace header) returns only that
                // tenant's expectations plus global (no-namespace) expectations.
                final String namespaceFilter = boundNamespace != null ? boundNamespace : resolveNamespaceFilter(request);
                final ExpectationFilter expectationFilter = ExpectationFilter.fromControlPlaneRequest(request).requireComplete(false);
                if (expectationFilter.hasSelection() && type != RetrieveType.ACTIVE_EXPECTATIONS) {
                    throw new IllegalArgumentException("metadata and unmatched filters only apply to active_expectations retrieval");
                }
                if (expectationFilter.hasPaging() && type != RetrieveType.ACTIVE_EXPECTATIONS && type != RetrieveType.RECORDED_EXPECTATIONS) {
                    throw new IllegalArgumentException("limit and offset only apply to active_expectations and recorded_expectations retrieval");
                }

                // T1.9 cluster verify/retrieve fan-in. When ?fanInLocalOnly=true the caller is a peer
                // fan-in query — serve ONLY this node's log (infinite-recursion guard). Otherwise, when
                // fan-in is enabled and configured, REQUESTS/REQUEST_RESPONSES retrieval aggregates each
                // peer's LOCAL log with this node's before formatting.
                final boolean fanInLocalOnly = Boolean.parseBoolean(request.getFirstQueryStringParameter("fanInLocalOnly"));
                final boolean applyFanIn = !fanInLocalOnly
                    && clusterFanIn != null
                    && clusterFanIn.enabled()
                    && (type == RetrieveType.REQUESTS || type == RetrieveType.REQUEST_RESPONSES);

                // Record-and-forward one-command round-trip (Unit R): when ?forwardUnmatchedTo=<upstream>
                // is supplied, enable record-and-forward of unmatched requests to that upstream for the
                // session. Subsequent traffic that matches no expectation is forwarded to the upstream and
                // captured as a recorded expectation, which the same/next retrieve returns (deduplicated and
                // templatized when deduplicateRecordedExpectations is on) in the requested format. Recording
                // is inherently traffic-driven: this call only arms recording — it does not synthesise traffic.
                final String forwardUnmatchedTo = request.getFirstQueryStringParameter(FORWARD_UNMATCHED_TO_PARAMETER);
                if (isNotBlank(forwardUnmatchedTo)) {
                    final HttpResponse forwardSetupError = enableRecordAndForward(forwardUnmatchedTo, logCorrelationId);
                    if (forwardSetupError != null) {
                        return forwardSetupError;
                    }
                }

                switch (type) {
                    case LOGS: {
                        // Materialize the (cheap) List<LogEntry> on the disruptor consumer thread, then
                        // format the response body on THIS caller thread — formatting potentially many large
                        // captured log entries inside the single log-consumer callback raced the retrieve future
                        // timeout and stalled all further logging (see awaitRetrieve / bug #3).
                        List<LogEntry> logEntries = awaitRetrieve(
                            consumer -> {
                                if (isNotBlank(correlationIdFilter)) {
                                    mockServerLog.retrieveLogEntriesByCorrelationId(correlationIdFilter, consumer);
                                } else {
                                    mockServerLog.retrieveMessageLogEntries(requestDefinition, consumer);
                                }
                            },
                            logCorrelationId, request
                        );
                        if (format == Format.LOG_ENTRIES) {
                            response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getLogEntrySerializer().serialize(logEntries, writer)));
                            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                                mockServerLogger.logEvent(
                                    new LogEntry()
                                        .setType(RETRIEVED)
                                        .setLogLevel(Level.INFO)
                                        .setCorrelationId(logCorrelationId)
                                        .setHttpRequest(requestDefinition)
                                        .setMessageFormat("retrieved log entries in log_entries format that match:{}")
                                        .setArguments(requestDefinition)
                                );
                            }
                        } else {
                            // a message argument that cannot be written as JSON is shown by its fields, as the
                            // rendered message shows it, so then the text is built again from the rendered messages
                            response.withBody(writtenBody(MediaType.PLAIN_TEXT_UTF_8, writer -> writeLogs(logEntries, writer, false), ioe -> renderedLogs(logEntries)));
                            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                                mockServerLogger.logEvent(
                                    new LogEntry()
                                        .setType(RETRIEVED)
                                        .setLogLevel(Level.INFO)
                                        .setCorrelationId(logCorrelationId)
                                        .setHttpRequest(requestDefinition)
                                        .setMessageFormat("retrieved logs that match:{}")
                                        .setArguments(requestDefinition)
                                );
                            }
                        }
                        httpResponseFuture.complete(response);
                        break;
                    }
                    case REQUESTS: {
                        LogEntry logEntry = mockServerLogger.isEnabledForInstance(Level.INFO)
                            ? new LogEntry()
                            .setType(RETRIEVED)
                            .setLogLevel(Level.INFO)
                            .setCorrelationId(logCorrelationId)
                            .setHttpRequest(requestDefinition)
                            .setMessageFormat("retrieved requests in " + format.name().toLowerCase() + " that match:{}")
                            .setArguments(requestDefinition)
                            : null;
                        switch (format) {
                            case JAVA: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                response.withBody(writtenBody(MediaType.create("application", "java").withCharset(UTF_8), writer -> getRequestDefinitionSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case JSON: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getRequestDefinitionSerializer().serializeRecordedRequests(true, requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case LOG_ENTRIES: {
                                List<LogEntry> logEntries = awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRequestLogEntries(requestDefinition, consumer),
                                    logCorrelationId, request
                                );
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getLogEntrySerializer().serialize(logEntries, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case OPENAPI: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writeOpenApi(exporter.expectationsFromRequests(requests), writer), exporter::openApiFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case POSTMAN: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writePostmanCollection(exporter.expectationsFromRequests(requests), writer), exporter::postmanFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case BRUNO: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response
                                    .withBody(writtenBinaryBody(out -> exporter.writeBrunoCollection(exporter.expectationsFromRequests(requests), out), exporter::brunoFailure))
                                    .withHeader(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE.toString(), "application/zip")
                                    .withHeader("content-disposition", "attachment; filename=\"mockserver-requests.bruno.zip\"");
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case HAR: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                java.util.List<org.mockserver.model.LogEventRequestAndResponse> pairs = new java.util.ArrayList<>(requests.size());
                                for (org.mockserver.model.RequestDefinition r : requests) {
                                    if (r instanceof org.mockserver.model.HttpRequest) {
                                        pairs.add(new org.mockserver.model.LogEventRequestAndResponse()
                                            .withHttpRequest((org.mockserver.model.HttpRequest) r));
                                    }
                                }
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getHarConverter().serialize(pairs, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case CURL: {
                                List<RequestDefinition> requests = retrieveRequestsPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                List<HttpRequest> httpRequests = new java.util.ArrayList<>(requests.size());
                                for (RequestDefinition r : requests) {
                                    if (r instanceof HttpRequest) {
                                        httpRequests.add((HttpRequest) r);
                                    }
                                }
                                response.withBody(writtenBody(MediaType.PLAIN_TEXT_UTF_8, writer -> writeCurlCommands(httpRequests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case JAVASCRIPT:
                            case PYTHON:
                            case GO:
                            case CSHARP:
                            case RUBY:
                            case RUST:
                            case PHP:
                                response.withBody(format.name() + " not supported for REQUESTS (use RECORDED_EXPECTATIONS)", MediaType.create("text", "plain").withCharset(UTF_8));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                        }
                        break;
                    }
                    case REQUEST_RESPONSES: {
                        LogEntry logEntry = mockServerLogger.isEnabledForInstance(Level.INFO)
                            ? new LogEntry()
                            .setType(RETRIEVED)
                            .setLogLevel(Level.INFO)
                            .setCorrelationId(logCorrelationId)
                            .setHttpRequest(requestDefinition)
                            .setMessageFormat("retrieved requests and responses in " + format.name().toLowerCase() + " that match:{}")
                            .setArguments(requestDefinition)
                            : null;
                        switch (format) {
                            case JAVA:
                            case JAVASCRIPT:
                            case PYTHON:
                            case GO:
                            case CSHARP:
                            case RUBY:
                            case RUST:
                            case PHP:
                                response.withBody(format.name() + " not supported for REQUEST_RESPONSES", MediaType.create("text", "plain").withCharset(UTF_8));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            case JSON: {
                                // Materialize the (cheap) redacted list on the disruptor consumer thread, then
                                // serialize on THIS caller thread — serializing potentially many large captured
                                // bodies inside the single log-consumer callback raced the retrieve future timeout
                                // and stalled all further logging (#3).
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getHttpRequestResponseSerializer().serialize(pairs, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case LOG_ENTRIES: {
                                List<LogEntry> logEntries = awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRequestResponseMessageLogEntries(requestDefinition, consumer),
                                    logCorrelationId, request
                                );
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getLogEntrySerializer().serialize(logEntries, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case HAR: {
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getHarConverter().serialize(pairs, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case OPENAPI: {
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writeOpenApi(exporter.expectationsFromPairs(pairs), writer), exporter::openApiFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case POSTMAN: {
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writePostmanCollection(exporter.expectationsFromPairs(pairs), writer), exporter::postmanFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case BRUNO: {
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response
                                    .withBody(writtenBinaryBody(out -> exporter.writeBrunoCollection(exporter.expectationsFromPairs(pairs), out), exporter::brunoFailure))
                                    .withHeader(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE.toString(), "application/zip")
                                    .withHeader("content-disposition", "attachment; filename=\"mockserver-traffic.bruno.zip\"");
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case CURL: {
                                List<LogEventRequestAndResponse> pairs = retrieveRequestResponsesPossiblyFanIn(requestDefinition, logCorrelationId, request, applyFanIn);
                                List<HttpRequest> httpRequests = new java.util.ArrayList<>(pairs.size());
                                for (LogEventRequestAndResponse pair : pairs) {
                                    if (pair.getHttpRequest() instanceof HttpRequest) {
                                        httpRequests.add((HttpRequest) pair.getHttpRequest());
                                    }
                                }
                                response.withBody(writtenBody(MediaType.PLAIN_TEXT_UTF_8, writer -> writeCurlCommands(httpRequests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                        }
                        break;
                    }
                    case RECORDED_EXPECTATIONS: {
                        LogEntry logEntry = mockServerLogger.isEnabledForInstance(Level.INFO)
                            ? new LogEntry()
                            .setType(RETRIEVED)
                            .setLogLevel(Level.INFO)
                            .setCorrelationId(logCorrelationId)
                            .setHttpRequest(requestDefinition)
                            .setMessageFormat("retrieved recorded expectations in " + format.name().toLowerCase() + " that match:{}")
                            .setArguments(requestDefinition)
                            : null;
                        switch (format) {
                            case JAVA: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("application", "java").withCharset(UTF_8), writer -> getRecordedExpectationToJavaSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case JAVASCRIPT: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("application", "javascript").withCharset(UTF_8), writer -> getExpectationToJavaScriptSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case PYTHON: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("text", "x-python").withCharset(UTF_8), writer -> getExpectationToPythonSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case GO: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("text", "x-go").withCharset(UTF_8), writer -> getExpectationToGoSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case CSHARP: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("text", "x-csharp").withCharset(UTF_8), writer -> getExpectationToCSharpSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case RUBY: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("text", "x-ruby").withCharset(UTF_8), writer -> getExpectationToRubySerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case RUST: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("text", "x-rust").withCharset(UTF_8), writer -> getExpectationToRustSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case PHP: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.create("application", "x-httpd-php").withCharset(UTF_8), writer -> getExpectationToPhpSerializer().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case JSON: {
                                List<Expectation> requests = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getExpectationSerializerThatSerializesBodyDefault().serialize(requests, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case LOG_ENTRIES: {
                                List<LogEntry> logEntries = expectationFilter.page(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectationLogEntries(requestDefinition, consumer),
                                    logCorrelationId, request
                                ));
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getLogEntrySerializer().serialize(logEntries, writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case OPENAPI: {
                                List<Expectation> expectations = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writeOpenApi(expectations, writer), exporter::openApiFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case POSTMAN: {
                                List<Expectation> expectations = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> exporter.writePostmanCollection(expectations, writer), exporter::postmanFailure));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case BRUNO: {
                                List<Expectation> expectations = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                ExpectationExportSerializer exporter = getExpectationExportSerializer();
                                response
                                    .withBody(writtenBinaryBody(out -> exporter.writeBrunoCollection(expectations, out), exporter::brunoFailure))
                                    .withHeader(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE.toString(), "application/zip")
                                    .withHeader("content-disposition", "attachment; filename=\"mockserver-recorded.bruno.zip\"");
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case HAR: {
                                List<Expectation> expectations = postProcessRecordedExpectations(awaitRetrieve(
                                    consumer -> mockServerLog.retrieveRecordedExpectations(requestDefinition, consumer),
                                    logCorrelationId, request
                                ), request);
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getHarConverter().serialize(expectationsToLogEvents(expectations), writer)));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                            }
                            case CURL:
                                response.withBody("CURL not supported for RECORDED_EXPECTATIONS", MediaType.create("text", "plain").withCharset(UTF_8));
                                if (logEntry != null) {
                                    mockServerLogger.logEvent(logEntry);
                                }
                                httpResponseFuture.complete(response);
                                break;
                        }
                        break;
                    }
                    case ACTIVE_EXPECTATIONS: {
                        // An expectation id identifies exactly one expectation, so filter on the id
                        // itself rather than on the request definition it resolved to - matching by
                        // request definition would also return every other expectation whose matcher
                        // matches the same request, and would miss expectations (OpenAPI, schema or
                        // regex matchers) whose own definition does not match their matcher.
                        List<Expectation> expectations;
                        if (expectationId != null) {
                            expectations = requestMatchers
                                .retrieveActiveExpectations(null)
                                .stream()
                                .filter(expectation -> expectationId.getId().equals(expectation.getId()))
                                .collect(Collectors.toList());
                        } else {
                            expectations = requestMatchers.retrieveActiveExpectations(requestDefinition);
                        }
                        if (boundNamespace != null) {
                            // a caller bound to namespaces sees only the one it acts on, not global expectations
                            expectations = expectations.stream()
                                .filter(expectation -> boundNamespace.equals(expectation.getNamespace()))
                                .collect(Collectors.toList());
                        } else if (isNotBlank(namespaceFilter)) {
                            // Tenant view: keep this namespace's expectations plus global
                            // (no-namespace) expectations; hide other tenants' expectations.
                            expectations = expectations.stream()
                                .filter(expectation -> isBlank(expectation.getNamespace()) || namespaceFilter.equals(expectation.getNamespace()))
                                .collect(Collectors.toList());
                        }
                        if (expectationFilter.hasSelection()) {
                            expectations = expectations.stream()
                                .filter(expectation -> expectationFilter.matches(expectation, configuration))
                                .collect(Collectors.toList());
                        }
                        expectations = expectationFilter.page(expectations);
                        final List<Expectation> selected = expectations;
                        switch (format) {
                            case JAVA:
                                response.withBody(writtenBody(MediaType.create("application", "java").withCharset(UTF_8), writer -> getExpectationToJavaSerializer().serialize(selected, writer)));
                                break;
                            case JAVASCRIPT:
                                response.withBody(writtenBody(MediaType.create("application", "javascript").withCharset(UTF_8), writer -> getExpectationToJavaScriptSerializer().serialize(selected, writer)));
                                break;
                            case PYTHON:
                                response.withBody(writtenBody(MediaType.create("text", "x-python").withCharset(UTF_8), writer -> getExpectationToPythonSerializer().serialize(selected, writer)));
                                break;
                            case GO:
                                response.withBody(writtenBody(MediaType.create("text", "x-go").withCharset(UTF_8), writer -> getExpectationToGoSerializer().serialize(selected, writer)));
                                break;
                            case CSHARP:
                                response.withBody(writtenBody(MediaType.create("text", "x-csharp").withCharset(UTF_8), writer -> getExpectationToCSharpSerializer().serialize(selected, writer)));
                                break;
                            case RUBY:
                                response.withBody(writtenBody(MediaType.create("text", "x-ruby").withCharset(UTF_8), writer -> getExpectationToRubySerializer().serialize(selected, writer)));
                                break;
                            case RUST:
                                response.withBody(writtenBody(MediaType.create("text", "x-rust").withCharset(UTF_8), writer -> getExpectationToRustSerializer().serialize(selected, writer)));
                                break;
                            case PHP:
                                response.withBody(writtenBody(MediaType.create("application", "x-httpd-php").withCharset(UTF_8), writer -> getExpectationToPhpSerializer().serialize(selected, writer)));
                                break;
                            case JSON:
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getExpectationSerializer().serialize(selected, writer)));
                                break;
                            case LOG_ENTRIES:
                                response.withBody("LOG_ENTRIES not supported for ACTIVE_EXPECTATIONS", MediaType.create("text", "plain").withCharset(UTF_8));
                                break;
                            case OPENAPI:
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getExpectationExportSerializer().writeOpenApi(selected, writer), getExpectationExportSerializer()::openApiFailure));
                                break;
                            case POSTMAN:
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getExpectationExportSerializer().writePostmanCollection(selected, writer), getExpectationExportSerializer()::postmanFailure));
                                break;
                            case BRUNO:
                                response
                                    .withBody(writtenBinaryBody(out -> getExpectationExportSerializer().writeBrunoCollection(selected, out), getExpectationExportSerializer()::brunoFailure))
                                    .withHeader(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE.toString(), "application/zip")
                                    .withHeader("content-disposition", "attachment; filename=\"mockserver-expectations.bruno.zip\"");
                                break;
                            case HAR:
                                response.withBody(writtenBody(MediaType.JSON_UTF_8, writer -> getHarConverter().serialize(expectationsToLogEvents(selected), writer)));
                                break;
                            case CURL:
                                response.withBody("CURL not supported for ACTIVE_EXPECTATIONS", MediaType.create("text", "plain").withCharset(UTF_8));
                                break;
                        }
                        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setType(RETRIEVED)
                                    .setLogLevel(Level.INFO)
                                    .setCorrelationId(logCorrelationId)
                                    .setHttpRequest(requestDefinition)
                                    .setMessageFormat("retrieved " + expectations.size() + " active expectations in " + format.name().toLowerCase() + " that match:{}")
                                    .setArguments(requestDefinition)
                            );
                        }
                        httpResponseFuture.complete(response);
                        break;
                    }
                    case METRICS: {
                        if (!configuration.metricsEnabled()) {
                            response.withBody("{}", MediaType.JSON_UTF_8);
                        } else {
                            StringBuilder metricsJson = new StringBuilder("{");
                            Metrics.Name[] names = Metrics.Name.values();
                            for (int i = 0; i < names.length; i++) {
                                metricsJson.append("\"").append(names[i].name()).append("\":").append(Metrics.get(names[i]));
                                if (i < names.length - 1) {
                                    metricsJson.append(",");
                                }
                            }
                            metricsJson.append("}");
                            response.withBody(metricsJson.toString(), MediaType.JSON_UTF_8);
                        }
                        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setType(RETRIEVED)
                                    .setLogLevel(Level.INFO)
                                    .setCorrelationId(logCorrelationId)
                                    .setHttpRequest(requestDefinition)
                                    .setMessageFormat("retrieved metrics")
                            );
                        }
                        httpResponseFuture.complete(response);
                        break;
                    }
                }

                try {
                    return httpResponseFuture.get(configuration.maxFutureTimeoutInMillis(), MILLISECONDS);
                } catch (ExecutionException | InterruptedException | TimeoutException ex) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setCorrelationId(logCorrelationId)
                            .setMessageFormat("exception handling request:{}error:{}")
                            .setArguments(request, ex.getMessage())
                            .setThrowable(ex)
                    );
                    throw new RuntimeException("Exception retrieving state for " + request, ex);
                }
            } catch (ClusterFanInException cfe) {
                // fail-closed: a retrieve that cannot reach all cluster peers returns an error
                // (502) rather than a partial result that would silently under-report traffic.
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setCorrelationId(logCorrelationId)
                        .setMessageFormat("cluster retrieve fan-in failed:{}")
                        .setArguments(cfe.getMessage())
                );
                return jsonError(request, clusterUnreachable(cfe));
            } catch (IllegalArgumentException iae) {
                logRequestFailure(request, iae, logCorrelationId);
                throw iae;
            } catch (OutOfMemoryError oome) {
                // The whole response is built in memory, so a heap too small for it, or a response past
                // the size of one array, surfaces here. Left to propagate, an Error is answered by none
                // of the frontends: over Netty the caller's connection is closed with no response.
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setCorrelationId(logCorrelationId)
                        .setMessageFormat("retrieve response too large to build in memory for request:{}error:{}")
                        .setArguments(request, oome.getMessage())
                        .setThrowable(oome)
                );
                return MockServerError.error(ErrorKind.INTERNAL_ERROR, "the retrieve response is too large to build in memory")
                    .fix("send a request matcher that matches fewer requests, clear the log, or keep less in it (maxLogEntries, maxEventLogSizeInBytes, maxLoggedBodyBytes); or give MockServer more memory")
                    .correlationId(logCorrelationId)
                    .build().toResponse(request, ErrorForm.TEXT);
            }
        } else {
            return response().withStatusCode(200);
        }
    }

    /**
     * Writes the plain-text LOGS retrieve: each entry's message is written as it is rendered or, with
     * {@code rendered}, rendered to a String first.
     */
    private void writeLogs(List<LogEntry> logEntries, Writer writer, boolean rendered) throws IOException {
        for (int i = 0; i < logEntries.size(); i++) {
            LogEntry messageLogEntry = logEntries.get(i);
            writer
                .append(messageLogEntry.getTimestamp())
                .append(" - ");
            if (rendered) {
                writer.append(messageLogEntry.getMessage(configuration));
            } else {
                messageLogEntry.writeMessage(configuration, writer);
            }
            if (i < logEntries.size() - 1) {
                writer.append(LOG_SEPARATOR);
            }
        }
        writer.append(NEW_LINE);
    }

    private String renderedLogs(List<LogEntry> logEntries) {
        StringWriter writer = new StringWriter();
        try {
            writeLogs(logEntries, writer, true);
        } catch (IOException ioe) {
            throw new UncheckedIOException(ioe);
        }
        return writer.toString();
    }

    @FunctionalInterface
    private interface ResponseText {
        void writeTo(Writer writer) throws IOException;
    }

    @FunctionalInterface
    private interface ResponseBytes {
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * Writes a retrieve response's text straight into the bytes the frontend writes, encoded in the
     * charset of {@code mediaType}: the response is never built as one String, nor copied as bytes.
     */
    private static StringBody writtenBody(MediaType mediaType, ResponseText text) {
        return writtenBody(mediaType, text, ioe -> {
            throw new UncheckedIOException(ioe);
        });
    }

    /**
     * As {@link #writtenBody(MediaType, ResponseText)}, answering {@code onFailure}'s text if writing
     * fails: the response is built whole before it is written, so what was written is discarded.
     */
    private static StringBody writtenBody(MediaType mediaType, ResponseText text, Function<IOException, String> onFailure) {
        SegmentedBytes bytes = new SegmentedBytes();
        try (Writer writer = bytes.writer(mediaType.getCharset())) {
            text.writeTo(writer);
        } catch (IOException ioe) {
            return new StringBody(onFailure.apply(ioe), mediaType);
        }
        return StringBody.fromSegmentedBytes(bytes, mediaType);
    }

    /**
     * Writes a binary retrieve response straight into the bytes the frontend writes, answering
     * {@code onFailure}'s bytes if writing fails, discarding what was written.
     */
    private static BinaryBody writtenBinaryBody(ResponseBytes content, Function<IOException, byte[]> onFailure) {
        SegmentedBytes bytes = new SegmentedBytes();
        try {
            content.writeTo(bytes);
        } catch (IOException ioe) {
            return new BinaryBody(onFailure.apply(ioe));
        }
        return BinaryBody.fromSegmentedBytes(bytes, null);
    }

    /**
     * Materialize a retrieve result list off the single disruptor log-consumer thread and return it to the
     * CALLER, so any heavy serialization (JSON/HAR/OpenAPI/etc. over large captured response bodies) runs on
     * the caller thread rather than inside the log-consumer callback. Previously the whole list was serialized
     * inside the consumer callback (on the one log-processing thread): with many large captured streaming
     * bodies that both raced the retrieve future timeout ({@code maxFutureTimeoutInMillis}) AND stalled all
     * further logging (filling the ring buffer and dropping events) — see bug #3. The list the consumer
     * receives is already fully materialized and redacted (cheap to produce), so only its construction runs on
     * the consumer thread; the expensive serialize(...) now runs here. The consumer runs after the disruptor
     * has drained prior log writes, so the list is a consistent snapshot.
     */
    private <T> T awaitRetrieve(Consumer<Consumer<T>> retriever, String logCorrelationId, HttpRequest request) {
        CompletableFuture<T> listFuture = new CompletableFuture<>();
        retriever.accept(listFuture::complete);
        try {
            return listFuture.get(configuration.maxFutureTimeoutInMillis(), MILLISECONDS);
        } catch (ExecutionException | InterruptedException | TimeoutException ex) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setCorrelationId(logCorrelationId)
                    .setMessageFormat("exception handling request:{}error:{}")
                    .setArguments(request, ex.getMessage())
                    .setThrowable(ex)
            );
            throw new RuntimeException("Exception retrieving state for " + request, ex);
        }
    }

    /**
     * T1.9 test seam: inject a {@link ClusterFanIn} coordinator (with a mocked
     * {@link ClusterFanIn.PeerAccessor}) so fan-in merge logic can be unit-tested
     * without a real multi-node cluster.
     */
    public void setClusterFanIn(ClusterFanIn clusterFanIn) {
        this.clusterFanIn = clusterFanIn;
    }

    /**
     * Retrieve this node's local matching requests and, when fan-in applies, concatenate every
     * peer's LOCAL matching requests. Fail-closed: an unreachable peer throws
     * {@link ClusterFanInException} (surfaced as a 502 by {@link #retrieve(HttpRequest)}).
     */
    private List<RequestDefinition> retrieveRequestsPossiblyFanIn(RequestDefinition requestDefinition, String logCorrelationId, HttpRequest request, boolean applyFanIn) {
        List<RequestDefinition> local = awaitRetrieve(
            consumer -> mockServerLog.retrieveRequests(requestDefinition, consumer),
            logCorrelationId, request
        );
        if (!applyFanIn) {
            return local;
        }
        ClusterFanIn.FanInResult<List<RequestDefinition>> remote = clusterFanIn.fanInRequests(requestDefinition);
        if (remote.hasUnreachablePeers()) {
            throw new ClusterFanInException(remote.unreachablePeers());
        }
        List<RequestDefinition> merged = new ArrayList<>(local);
        merged.addAll(remote.merged());
        return merged;
    }

    /**
     * Retrieve this node's local matching request-response pairs and, when fan-in applies,
     * concatenate every peer's LOCAL pairs. Fail-closed like {@link #retrieveRequestsPossiblyFanIn}.
     */
    private List<LogEventRequestAndResponse> retrieveRequestResponsesPossiblyFanIn(RequestDefinition requestDefinition, String logCorrelationId, HttpRequest request, boolean applyFanIn) {
        List<LogEventRequestAndResponse> local = awaitRetrieve(
            consumer -> mockServerLog.retrieveRequestResponses(requestDefinition, consumer),
            logCorrelationId, request
        );
        if (!applyFanIn) {
            return local;
        }
        ClusterFanIn.FanInResult<List<LogEventRequestAndResponse>> remote = clusterFanIn.fanInRequestResponses(requestDefinition);
        if (remote.hasUnreachablePeers()) {
            throw new ClusterFanInException(remote.unreachablePeers());
        }
        List<LogEventRequestAndResponse> merged = new ArrayList<>(local);
        merged.addAll(remote.merged());
        return merged;
    }

    public Future<String> verify(Verification verification) {
        CompletableFuture<String> result = new CompletableFuture<>();
        verify(verification, result::complete);
        return result;
    }

    public void verify(Verification verification, Consumer<String> resultConsumer) {
        if (verification.getExpectationId() != null) {
            // check valid expectation id and populate for error message
            verification.withRequest(resolveExpectationId(verification.getExpectationId()));
        }
        if (verification.getHttpResponse() != null) {
            rejectUnverifiable(Collections.singletonList(verification.getHttpRequest()), WITH_A_RESPONSE);
        }
        if (verification.getDisposition() != null) {
            rejectUnverifiable(Collections.singletonList(verification.getHttpRequest()), BY_DISPOSITION);
        }
        // T1.9 count-based verify fan-in. When enabled, aggregate each peer's LOCAL match
        // count with this node's before evaluating VerificationTimes, so a verify behind a
        // load balancer reflects fleet-wide traffic rather than only the node it hit.
        // Scoped to request-only verification (no httpResponse, no expectationId): response-aware
        // verify and expectationId-based verify aggregation are documented deferred boundaries and
        // stay node-local. Fail-closed: an unreachable peer yields a verification failure rather
        // than a partial (potentially wrong) result.
        if (clusterFanIn != null && clusterFanIn.enabled()
            && verification.getHttpResponse() == null
            && verification.getExpectationId() == null) {
            ClusterFanIn.FanInResult<List<RequestDefinition>> remote = clusterFanIn.fanInRequests(verification.getHttpRequest());
            if (remote.hasUnreachablePeers()) {
                resultConsumer.accept("Verification could not be evaluated cluster-wide: unreachable peer(s) " + remote.unreachablePeers());
                return;
            }
            mockServerLog.verify(verification, remote.merged().size(), resultConsumer);
            return;
        }
        mockServerLog.verify(verification, resultConsumer);
    }

    public Future<String> verify(VerificationSequence verification) {
        CompletableFuture<String> result = new CompletableFuture<>();
        verify(verification, result::complete);
        return result;
    }

    public void verify(VerificationSequence verificationSequence, Consumer<String> resultConsumer) {
        if (verificationSequence.getExpectationIds() != null && !verificationSequence.getExpectationIds().isEmpty()) {
            verificationSequence.withRequests(resolveExpectationIds(verificationSequence.getExpectationIds()));
        }
        if (verificationSequence.getHttpResponses() != null && !verificationSequence.getHttpResponses().isEmpty()) {
            rejectUnverifiable(verificationSequence.getHttpRequests(), WITH_A_RESPONSE);
        }
        mockServerLog.verify(verificationSequence, resultConsumer);
    }

    /**
     * A verification whose request matcher cannot be built, such as one holding a schema that does not compile, or
     * that saving it in an expectation would refuse as never matching, is refused as a 400 naming the problem, not
     * failed as a 406 (or, for a count of zero, passed) as if the requests had been counted.
     */
    private void requireUsableVerificationMatchers(HttpRequest request, List<? extends RequestDefinition> requestDefinitions, boolean sequence) {
        if (requestDefinitions == null) {
            return;
        }
        for (int i = 0; i < requestDefinitions.size(); i++) {
            String field = sequence ? "httpRequests[" + i + "]" : "httpRequest";
            try {
                mockServerLog.requireUsableMatcher(requestDefinitions.get(i));
            } catch (org.mockserver.matchers.UnusableMatcherException unusable) {
                throw unusableRequestMatcher(request, unusable, "nothing was verified", "$." + field, RequestErrors.pointer("$." + field));
            }
            MockServerError.Builder neverMatches = ExpectationSchemaCheck.verificationRefusal(requestDefinitions.get(i), field, "invalid request matcher, so nothing was verified");
            if (neverMatches != null) {
                throw new MockServerErrorException(neverMatches.credentials(org.mockserver.error.Credentials.in(request.getBodyAsJsonOrXmlString())).build());
            }
        }
    }

    private static final String WITH_A_RESPONSE = "with a response, because they have no HTTP response";
    private static final String BY_DISPOSITION = "by disposition, which counts only mocked or forwarded HTTP requests";

    /**
     * A DNS query or binary message is counted from its received-request entry, which is all that is recorded of it,
     * with the id of the expectation that answered it. A verification that counts other entries would count zero and
     * never() would pass, so it is rejected as invalid input (400), not as a failed verification (406), which a client
     * polling for "never matched" reads as success.
     */
    private static void rejectUnverifiable(List<RequestDefinition> requestDefinitions, String how) {
        if (requestDefinitions != null) {
            for (RequestDefinition requestDefinition : requestDefinitions) {
                if (requestDefinition instanceof DnsRequestDefinition || requestDefinition instanceof BinaryRequestDefinition) {
                    throw new IllegalArgumentException("DNS and binary requests cannot be verified " + how + ", found:" + NEW_LINE + requestDefinition);
                }
            }
        }
    }

    public boolean handle(HttpRequest request, ResponseWriter responseWriter, boolean warDeployment) {
        try {
            return handleRequest(request, responseWriter, warDeployment);
        } catch (MockServerErrorException clientMistake) {
            throw clientMistake;
        } catch (IllegalArgumentException clientMistake) {
            throw inHouseFormat(request, clientMistake);
        }
    }

    // a check's plain IllegalArgumentException still reaches the caller with a kind, a location where its message names one, and a fix
    private static IllegalArgumentException inHouseFormat(HttpRequest request, IllegalArgumentException clientMistake) {
        String path = request.getPath() == null ? "" : request.getPath().getValue();
        String operation = path.startsWith(PATH_PREFIX + "/") ? path.substring(PATH_PREFIX.length()) : path;
        if (LEGACY_ERROR_PATHS.contains(operation) || operation.startsWith("/mcp")
            || (request.getBodyAsString() != null && request.getBodyAsString().contains("specUrlOrPayload"))) {
            return clientMistake;
        }
        MockServerError listed = listedProblems(clientMistake.getMessage(), request.getBodyAsString());
        if (listed != null) {
            return new MockServerErrorException(listed);
        }
        return new MockServerErrorException(RequestErrors.fromException(ErrorKind.INVALID_REQUEST, "the request was refused",
            new IllegalArgumentException(withoutEchoedBody(clientMistake.getMessage(), request.getBodyAsString()))));
    }

    // a check that lists its problems, such as an invalid XML schema ("..., 2 errors:" then a " - " line each), keeps every one
    private static MockServerError listedProblems(String message, String body) {
        String[] lines = message == null ? new String[0] : message.split("\\R");
        Matcher header = lines.length < 2 ? null : LISTED_PROBLEMS_HEADER.matcher(lines[0].trim());
        if (header == null || !header.matches()) {
            return null;
        }
        MockServerError.Builder error = MockServerError.error(ErrorKind.INVALID_REQUEST, header.group(1).isBlank() ? "the request was refused" : header.group(1));
        int kept = 0;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("- ")) {
                return null;
            }
            String problem = withoutEchoedBody(line.substring(2), body);
            if (problem != null) {
                error.problem(RequestErrors.described(problem));
                kept++;
            }
        }
        return kept == 0 ? null : error.build();
    }

    // the first line of a check's message, unless it quotes the request body back
    private static String withoutEchoedBody(String message, String body) {
        if (message == null) {
            return null;
        }
        String firstLine = message.split("\\R", 2)[0].trim();
        String excerpt = body == null ? "" : body.trim();
        excerpt = excerpt.length() > 20 ? excerpt.substring(0, 20) : excerpt;
        return firstLine.isEmpty() || (excerpt.length() > 1 && firstLine.contains(excerpt)) ? null : firstLine;
    }

    private static final Pattern LISTED_PROBLEMS_HEADER = Pattern.compile("(.*?),? ?\\d+ errors?:");
    private static final Set<String> LEGACY_ERROR_PATHS = Set.of(
        "/openapi", "/loadScenario/generateFromOpenAPI", "/contractTest", "/trafficValidate", "/lint", "/baseline/compare", "/template/test"
    );

    private boolean handleRequest(HttpRequest request, ResponseWriter responseWriter, boolean warDeployment) {

        request.withLogCorrelationId(UUIDService.getNonSecureUUID());
        if (request.getReceivedTimestamp() == null) {
            request.withReceivedTimestamp(org.mockserver.time.EpochService.currentTimeMillis());
        }
        setPort(request);
        String requestPath = request.getPath() == null ? null : request.getPath().getValue();
        boolean pathCandidate = requestPath == null || isControlPlanePathCandidate(requestPath);
        if (pathCandidate && !request.isAddressedToAnotherHost() && isForwardedByAMockServer(request.getHeader(getUniqueLoopPreventionHeaderName()))) {
            // a proxy client's request that a MockServer, this one or another, forwarded: serving it would grant the
            // forward's identity, such as that MockServer's client certificate, to the proxy client
            request.markAddressedToAnotherHost();
        }
        boolean controlPlanePathCandidate = pathCandidate && !request.isAddressedToAnotherHost();
        if (controlPlanePathCandidate && isControlPlaneRequest(request)) {
            // before ANY entry is made: a LogEntry masks a marked request when the request is set on it, so an
            // entry made first would hold the live request and be masked only if the event log copied it late
            request.markControlPlaneRequest();
        }

        if (mockServerLogger.isEnabledForInstance(Level.TRACE)) {
            if (!controlPlanePathCandidate && isControlPlaneRequest(request)) {
                // the configured liveness path: only this entry can log it, so it is checked only when it does
                request.markControlPlaneRequest();
            }
            // before processAction removes the proxy hop's credential, and rendered later on another thread
            HttpRequest logged = ProxyAuthenticationValidator.withoutProxyCredential(request, configuration.proxyAuthenticationUsername(), configuration.proxyAuthenticationPassword());
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.TRACE)
                    .setHttpRequest(logged)
                    .setMessageFormat(RECEIVED_REQUEST_MESSAGE_FORMAT)
                    .setArguments(logged)
            );
        }

        if (request.getFirstHeader(ORIGIN.toString()).length() > 0 && isControlPlaneOriginRefused(request)) {
            writeControlPlaneOriginRefused(request, responseWriter);
            return true;
        }

        // Cheapest-first gate: a path that can be no control-plane route skips the whole per-method
        // scan below and is declined (false) exactly as it would be after falling through it, so the
        // caller proceeds to data-plane handling. Only fast-reject a definitely-non-candidate path;
        // a null path keeps the original chain so its behaviour is unchanged.
        if (!controlPlanePathCandidate) {
            return false;
        }

        if (extensionAdminRoutes != null && extensionAdminRoutes.handle(request, responseWriter, warDeployment)) {
            return true;
        }

        // Loading an OpenAPI spec may fetch a URL with blocking I/O. On an event-loop thread that fetch stalls
        // until it times out when the URL is served by this server on the same loop, and writing recorded bodies
        // to files would stall the loop for the whole write, and an AsyncAPI load may wait for its brokers, so these
        // requests are dispatched on the scheduler, which writes the response. A servlet container, or a synchronous
        // scheduler, has no event loop and needs the response written before handle() returns.
        if (!warDeployment && scheduler.getExecutorService() != null
            && (mayLoadOpenAPISpec(request) || writesRecordedBodyFiles(request) || loadsAsyncApiSpec(request))) {
            dispatchOffTheEventLoop(request, responseWriter);
            return true;
        }
        return dispatch(request, responseWriter, warDeployment);
    }

    private boolean dispatch(HttpRequest request, ResponseWriter responseWriter, boolean warDeployment) {
        try {
            return withControlPlaneRequestBudgets(() -> dispatchWithinBuildBudget(request, responseWriter, warDeployment));
        } finally {
            // a namespace-bound request that was not refused is recorded as AUTHORIZED, however it ended
            recordPendingNamespaceAudit();
        }
    }

    /**
     * Runs one control-plane request (a REST call, or a whole MCP JSON-RPC batch) within the budgets it shares: one
     * template-building budget, so many outputSchema expectations cannot hold the thread, and one total for the
     * schema text of every OpenAPI request matcher it builds. A nested call shares the outer budgets.
     */
    public <T> T withControlPlaneRequestBudgets(java.util.function.Supplier<T> work) {
        // a request that fails keeps none of the spec and schema parses it cached
        return WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> StructuredOutputTemplate.withBuildBudget(() -> org.mockserver.openapi.OpenAPIRequestMatcherTotal.withRequestTotal(configuration, work)));
    }

    private boolean dispatchWithinBuildBudget(HttpRequest request, ResponseWriter responseWriter, boolean warDeployment) {
        if (request.matches("PUT")) {

            CompletableFuture<Boolean> canHandle = new CompletableFuture<>();

            if (request.matches("PUT", PATH_PREFIX + "/expectation", "/expectation")) {

                ControlPlaneNamespaceBinding namespaceBinding = namespacedControlPlaneRequestAuthenticated(request, responseWriter);
                // a bound caller's body is checked before it is parsed into expectations, which can read a spec or schema
                ExpectationSerializer.DeserializedExpectations deserialized = namespaceBinding != null
                    && !(namespaceBinding.isRestricted() && refusedServerResourceUse(request, responseWriter, request.getBodyAsJsonOrXmlString()))
                    ? getExpectationSerializer().deserializeArrayWithCallerNamespaces(request.getBodyAsJsonOrXmlString(), false)
                    : null;
                if (deserialized != null && (!namespaceBinding.isRestricted() || keepToBoundNamespaces(request, responseWriter, namespaceBinding, deserialized))) {
                    List<Expectation> upsertedExpectations = new ArrayList<>();
                    Set<String> skippedIds = new HashSet<>();
                    // refuse the whole request before any entry is saved, as for an entry that is not valid JSON
                    ExpectationSchemaCheck.checkAll(deserialized.expectations());
                    ExpectationActionCheck.checkAll(deserialized.expectations());
                    ExpectationCompileCheck.checkAll(deserialized.expectations());
                    // held before any is added, so a batch that would fill a namespace adds none of its expectations;
                    // for a bound caller each add also re-checks, under the monitor, that its id is not another namespace's
                    boolean idTaken = false;
                    try (RequestMatchers.NamespaceQuotaReservation reservation = namespaceBinding.isRestricted()
                        ? requestMatchers.reserveNamespaceQuota(Arrays.asList(deserialized.expectations()), namespaceBinding::allows)
                        : requestMatchers.reserveNamespaceQuota(Arrays.asList(deserialized.expectations()))) {
                        // each add still goes through add(Expectation...), which takes the reservation from this thread
                        boolean underReservation = !reservation.holdsNothing();
                        try {
                            if (underReservation) {
                                addingUnderReservation.set(reservation);
                            }
                            for (Expectation expectation : deserialized.expectations()) {
                                if (!warDeployment || validateSupportedFeatures(expectation, request, responseWriter)) {
                                    upsertedExpectations.addAll(add(expectation));
                                } else {
                                    skippedIds.add(expectation.getId());
                                }
                            }
                        } finally {
                            if (underReservation) {
                                addingUnderReservation.remove();
                            }
                        }
                    } catch (RequestMatchers.ExpectationIdTakenException taken) {
                        // another namespace stored the id after keepToBoundNamespaces checked it
                        idTaken = true;
                        writeNamespaceBoundRefusal(request, responseWriter, "an expectation in a namespace this caller may not use", OTHER_NAMESPACE_FIX);
                    }
                    if (!idTaken) {
                        // pruned only after the adds, so an add() that throws leaves the key's previous version answering
                        pruneCallerNamespaces(deserialized, skippedIds);

                        responseWriter.writeResponse(request, ExpectationLinter.adviseOnUpsert(mockServerLogger, upsertedExpectations, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8)), true);
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/lint")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, lint(request), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/openapi", "/openapi")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    importOpenAPI(request, responseWriter);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/wsdl", "/wsdl")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        List<Expectation> upsertedExpectations = add(
                            new org.mockserver.mock.wsdl.WsdlExpectationGenerator()
                                .generate(request.getBodyAsJsonOrXmlString())
                                .toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (IllegalArgumentException iae) {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.ERROR)
                                .setMessageFormat("exception handling request for wsdl expectation:{}error:{}")
                                .setArguments(request, iae.getMessage())
                                .setThrowable(iae)
                        );
                        writeError(request, responseWriter, RequestErrors.fromException(ErrorKind.INVALID_REQUEST, "the WSDL document could not be read", iae));
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/graphql", "/graphql")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String path = request.getFirstQueryStringParameter("path");
                        // SDL / introspection documents are raw text (not JSON/XML), so read the
                        // body verbatim to preserve the exact schema the user submitted.
                        List<Expectation> upsertedExpectations = add(
                            new org.mockserver.graphql.GraphQLExpectationGenerator()
                                .generate(request.getBodyAsText(), path)
                                .toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (IllegalArgumentException iae) {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.ERROR)
                                .setMessageFormat("exception handling request for graphql expectation:{}error:{}")
                                .setArguments(request, iae.getMessage())
                                .setThrowable(iae)
                        );
                        writeError(request, responseWriter, RequestErrors.fromException(ErrorKind.INVALID_REQUEST, "the GraphQL schema could not be read", iae));
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/oidc", "/oidc")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        org.mockserver.oidc.OidcProviderConfiguration oidcConfig;
                        if (requestBody == null || requestBody.trim().isEmpty()) {
                            oidcConfig = new org.mockserver.oidc.OidcProviderConfiguration();
                        } else {
                            oidcConfig = RequestErrors.read(ObjectMapperFactory.createObjectMapper(), requestBody,
                                org.mockserver.oidc.OidcProviderConfiguration.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid OIDC provider configuration");
                        }
                        List<Expectation> upsertedExpectations = add(
                            new org.mockserver.oidc.OidcProviderGenerator()
                                .generate(oidcConfig)
                                .toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for oidc provider:{}error:{}"), "invalid OIDC provider configuration");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/saml", "/saml")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        org.mockserver.saml.SamlProviderConfiguration samlConfig;
                        if (requestBody == null || requestBody.trim().isEmpty()) {
                            samlConfig = new org.mockserver.saml.SamlProviderConfiguration();
                        } else {
                            samlConfig = RequestErrors.read(ObjectMapperFactory.createObjectMapper(), requestBody,
                                org.mockserver.saml.SamlProviderConfiguration.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid SAML provider configuration");
                        }
                        List<Expectation> upsertedExpectations = add(
                            new org.mockserver.saml.SamlProviderGenerator()
                                .generate(samlConfig)
                                .toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for saml provider:{}error:{}"), "invalid SAML provider configuration");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/scim", "/scim")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        org.mockserver.scim.ScimProviderConfiguration scimConfig;
                        if (requestBody == null || requestBody.trim().isEmpty()) {
                            scimConfig = new org.mockserver.scim.ScimProviderConfiguration();
                        } else {
                            scimConfig = RequestErrors.read(ObjectMapperFactory.createObjectMapper(), requestBody,
                                org.mockserver.scim.ScimProviderConfiguration.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid SCIM provider configuration");
                        }
                        List<Expectation> upsertedExpectations = add(
                            new org.mockserver.scim.ScimProviderGenerator()
                                .generate(scimConfig)
                                .toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for scim provider:{}error:{}"), "invalid SCIM provider configuration");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/import", "/import")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String formatParam = request.getFirstQueryStringParameter("format");
                        org.mockserver.imports.ImportRedaction.Options redactionOptions = buildImportRedactionOptions(request);

                        // Recorded-traffic re-import: reload a persisted NDJSON archive of recorded
                        // request/response pairs back into the event log so they are retrievable like
                        // in-memory recordings. Unlike the expectation importers below this reads NDJSON
                        // (one HttpRequestAndHttpResponse per line) and can source it from disk via
                        // ?source=disk (or when the body is empty), reading the configured
                        // persistedRecordedRequestsPath.
                        if ("recording".equalsIgnoreCase(formatParam)) {
                            String sourceParam = request.getFirstQueryStringParameter("source");
                            String ndjson = request.getBodyAsJsonOrXmlString();
                            boolean fromDisk = "disk".equalsIgnoreCase(sourceParam) || ndjson == null || ndjson.trim().isEmpty();
                            if (fromDisk) {
                                // capture buffers lines until the event-log consumer ends a batch; flush so
                                // this read sees every exchange the consumer has already recorded
                                if (recordedRequestsFileSystemPersistence != null) {
                                    recordedRequestsFileSystemPersistence.flush();
                                }
                                java.nio.file.Path archivePath = java.nio.file.Paths.get(configuration.persistedRecordedRequestsPath());
                                if (!java.nio.file.Files.exists(archivePath)) {
                                    throw new MockServerErrorException(RequestErrors.invalid("the import could not be read", null, "no recorded-requests archive has been persisted to read",
                                        "set persistedRecordedRequestsPath to where the archive is, or send the archive in the request body"));
                                }
                                ndjson = new String(java.nio.file.Files.readAllBytes(archivePath), java.nio.charset.StandardCharsets.UTF_8);
                            }
                            org.mockserver.imports.RecordedTrafficImporter.Result recordingResult =
                                new org.mockserver.imports.RecordedTrafficImporter(mockServerLogger).importRecordedTraffic(ndjson, redactionOptions);
                            List<org.mockserver.model.HttpRequestAndHttpResponse> pairs = recordingResult.getPairs();
                            for (org.mockserver.model.HttpRequestAndHttpResponse pair : pairs) {
                                mockServerLog.importRecordedRequestResponse(pair.getHttpRequest(), pair.getHttpResponse());
                            }
                            HttpResponse recordingResponse = response()
                                .withStatusCode(CREATED.code())
                                .withBody(new org.mockserver.serialization.HttpRequestAndHttpResponseSerializer(mockServerLogger).serialize(pairs), MediaType.JSON_UTF_8);
                            // surface how many crash-truncated / malformed lines were skipped so a
                            // recovery import is not silently lossy (the intact exchanges still import)
                            if (recordingResult.getSkippedLineCount() > 0) {
                                recordingResponse.withHeader("x-mockserver-recorded-requests-skipped", String.valueOf(recordingResult.getSkippedLineCount()));
                            }
                            responseWriter.writeResponse(request, recordingResponse, true);
                        } else {
                            String requestBody = request.getBodyAsJsonOrXmlString();
                            if (requestBody == null || requestBody.trim().isEmpty()) {
                                throw new IllegalArgumentException("import request body is required — must be a HAR, Postman collection, Pact contract, WireMock stub, Mountebank imposter or Mockoon environment JSON document");
                            }
                            List<Expectation> importedExpectations;
                            // Migration importers (WireMock / Mountebank / Mockoon) return an ImportResult
                            // carrying structured warnings for every foreign construct that could not be
                            // faithfully mapped; when non-null the response body includes those warnings.
                            List<org.mockserver.imports.ImportWarning> importWarnings = null;
                            if ("har".equalsIgnoreCase(formatParam)) {
                                importedExpectations = new org.mockserver.imports.HarImporter().importExpectations(requestBody, redactionOptions);
                            } else if ("postman".equalsIgnoreCase(formatParam)) {
                                importedExpectations = new org.mockserver.imports.PostmanCollectionImporter().importExpectations(requestBody, redactionOptions);
                            } else if ("pact".equalsIgnoreCase(formatParam)) {
                                importedExpectations = new org.mockserver.mock.pact.PactImporter().importExpectations(requestBody, redactionOptions);
                            } else if ("wiremock".equalsIgnoreCase(formatParam)) {
                                org.mockserver.imports.ImportResult result = new org.mockserver.imports.WireMockImporter(configuration).importExpectations(requestBody, redactionOptions, request.getFirstQueryStringParameter("filesDirectory"));
                                importedExpectations = result.getExpectations();
                                importWarnings = result.getWarnings();
                            } else if ("mountebank".equalsIgnoreCase(formatParam)) {
                                org.mockserver.imports.ImportResult result = new org.mockserver.imports.MountebankImporter().importExpectations(requestBody, redactionOptions);
                                importedExpectations = result.getExpectations();
                                importWarnings = result.getWarnings();
                            } else if ("mockoon".equalsIgnoreCase(formatParam)) {
                                org.mockserver.imports.ImportResult result = new org.mockserver.imports.MockoonImporter().importExpectations(requestBody, redactionOptions);
                                importedExpectations = result.getExpectations();
                                importWarnings = result.getWarnings();
                            } else if (formatParam != null && !formatParam.isEmpty()) {
                                throw new MockServerErrorException(RequestErrors.notOneOf("the import could not be read", "?format", formatParam, "har, postman, pact, wiremock, mountebank, mockoon, recording"));
                            } else {
                                // Auto-detect format from JSON structure
                                com.fasterxml.jackson.databind.JsonNode rootNode = ObjectMapperFactory.createObjectMapper().readTree(requestBody);
                                if (!rootNode.path("log").path("entries").isMissingNode()) {
                                    importedExpectations = new org.mockserver.imports.HarImporter().importExpectations(requestBody, redactionOptions);
                                } else if (!rootNode.path("info").isMissingNode() && !rootNode.path("item").isMissingNode()) {
                                    importedExpectations = new org.mockserver.imports.PostmanCollectionImporter().importExpectations(requestBody, redactionOptions);
                                } else if (!rootNode.path("interactions").isMissingNode() && rootNode.path("interactions").isArray()) {
                                    importedExpectations = new org.mockserver.mock.pact.PactImporter().importExpectations(requestBody, redactionOptions);
                                } else if (rootNode.path("mappings").isArray()
                                    || rootNode.path("request").path("urlPath").isTextual()
                                    || rootNode.path("request").path("urlPathPattern").isTextual()
                                    || rootNode.path("request").path("urlPattern").isTextual()
                                    || rootNode.path("response").path("jsonBody").isObject()
                                    || rootNode.path("response").path("fault").isTextual()) {
                                    org.mockserver.imports.ImportResult result = new org.mockserver.imports.WireMockImporter(configuration).importExpectations(requestBody, redactionOptions, request.getFirstQueryStringParameter("filesDirectory"));
                                    importedExpectations = result.getExpectations();
                                    importWarnings = result.getWarnings();
                                } else if (rootNode.path("imposters").isArray()
                                    || (rootNode.path("protocol").isTextual() && rootNode.path("stubs").isArray())) {
                                    org.mockserver.imports.ImportResult result = new org.mockserver.imports.MountebankImporter().importExpectations(requestBody, redactionOptions);
                                    importedExpectations = result.getExpectations();
                                    importWarnings = result.getWarnings();
                                } else if (rootNode.path("routes").isArray()) {
                                    org.mockserver.imports.ImportResult result = new org.mockserver.imports.MockoonImporter().importExpectations(requestBody, redactionOptions);
                                    importedExpectations = result.getExpectations();
                                    importWarnings = result.getWarnings();
                                } else {
                                    throw new IllegalArgumentException("unable to auto-detect import format — use ?format=har, ?format=postman, ?format=pact, ?format=wiremock, ?format=mountebank, ?format=mockoon or ?format=recording query parameter");
                                }
                            }
                            // Optional consolidation of imported exchanges (e.g. a HAR that
                            // captured the same endpoint many times) into reusable mocks —
                            // ?consolidate=true collapses by request shape into unlimited-times
                            // expectations (sequencing differing responses); ?parameterize=true
                            // additionally generalises volatile path/query/header/body values.
                            if ("true".equalsIgnoreCase(request.getFirstQueryStringParameter("consolidate"))
                                || "true".equalsIgnoreCase(request.getFirstQueryStringParameter("parameterize"))) {
                                boolean parameterizeImport = "true".equalsIgnoreCase(request.getFirstQueryStringParameter("parameterize"));
                                importedExpectations = RecordedExpectationPostProcessor.consolidate(importedExpectations, parameterizeImport);
                            }
                            List<Expectation> upsertedExpectations = add(
                                importedExpectations.toArray(new Expectation[0])
                            );
                            if (importWarnings != null) {
                                // Migration importer: return { "expectations": [...], "warnings": [...] }
                                // so no unmapped foreign construct is ever silently dropped.
                                com.fasterxml.jackson.databind.ObjectMapper importMapper = ObjectMapperFactory.createObjectMapper();
                                com.fasterxml.jackson.databind.node.ObjectNode importBody = importMapper.createObjectNode();
                                importBody.set("expectations", importMapper.readTree(getExpectationSerializer().serialize(upsertedExpectations)));
                                importBody.set("warnings", importMapper.valueToTree(importWarnings));
                                responseWriter.writeResponse(request, response()
                                    .withStatusCode(CREATED.code())
                                    .withBody(importMapper.writerWithDefaultPrettyPrinter().writeValueAsString(importBody), MediaType.JSON_UTF_8), true);
                            } else {
                                responseWriter.writeResponse(request, response()
                                    .withStatusCode(CREATED.code())
                                    .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                            }
                        }
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for import:{}error:{}"), "the import could not be read");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/recordings/promote", "/recordings/promote")) {

                // Server-side "promote recordings to active mocks": the REST equivalent of the
                // MCP create_expectations_from_recorded_traffic tool. Retrieves recorded
                // (FORWARDED_REQUEST) exchanges matching an optional request-matcher filter,
                // consolidates them into reusable mocks (unlimited times, path/value
                // parameterization, differing responses sequenced), redacts secrets, and
                // ACTIVATES them (adds to the active expectation set).
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        RequestDefinition filter = request();
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        if (isNotBlank(requestBody)) {
                            filter = getRequestDefinitionSerializer().deserialize(requestBody);
                        }

                        // Redact BEFORE consolidation (on by default; ?redactSensitiveData=false to
                        // disable) so promoted mocks never carry captured credentials. Consolidate by
                        // default (?consolidate=false promotes verbatim); ?parameterize defaults on and
                        // generalises volatile path/query/header/body values so a single recorded id
                        // does not pin the mock. Delegates to the shared promoteRecordings(...) so the
                        // REST endpoint and the promote_recordings MCP tool share one code path.
                        org.mockserver.imports.ImportRedaction.Options redactionOptions = buildImportRedactionOptions(request);
                        boolean consolidate = !"false".equalsIgnoreCase(request.getFirstQueryStringParameter("consolidate"));
                        boolean parameterize = !"false".equalsIgnoreCase(request.getFirstQueryStringParameter("parameterize"));

                        List<Expectation> activated = promoteRecordings(filter, consolidate, parameterize, redactionOptions);
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(activated), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request to promote recordings:{}error:{}"), "incorrect request matcher json format");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/baseline/compare", "/baseline/compare")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        if (requestBody == null || requestBody.trim().isEmpty()) {
                            throw new IllegalArgumentException("baseline compare request body is required — must be a JSON document with a \"baseline\" (and optional \"current\") array of expectations");
                        }
                        com.fasterxml.jackson.databind.JsonNode rootNode = ObjectMapperFactory.createObjectMapper().readTree(requestBody);
                        com.fasterxml.jackson.databind.JsonNode baselineNode = rootNode.get("baseline");
                        if (baselineNode == null || baselineNode.isNull()) {
                            throw new IllegalArgumentException("baseline compare request body must contain a \"baseline\" array of expectations");
                        }
                        // the baseline and current arrays of one request share one generated-example total
                        org.mockserver.openapi.examples.GenerationBudget importTotal = org.mockserver.openapi.examples.GenerationBudget.newImportTotal(configuration);
                        List<Expectation> baselineExpectations = java.util.Arrays.asList(
                            getExpectationSerializer().deserializeArray(baselineNode.toString(), true, importTotal));

                        List<Expectation> currentExpectations;
                        com.fasterxml.jackson.databind.JsonNode currentNode = rootNode.get("current");
                        if (currentNode == null || currentNode.isNull()) {
                            // no current supplied — diff against the live recorded expectations
                            currentExpectations = requestMatchers.retrieveActiveExpectations(null);
                        } else {
                            currentExpectations = java.util.Arrays.asList(
                                getExpectationSerializer().deserializeArray(currentNode.toString(), true, importTotal));
                        }

                        org.mockserver.mock.diff.BaselineDiffReport report =
                            new org.mockserver.mock.diff.BaselineDiffer().diffExpectations(baselineExpectations, currentExpectations);

                        responseWriter.writeResponse(request, response()
                            .withStatusCode(OK.code())
                            .withBody(ObjectMapperFactory.createObjectMapper().writeValueAsString(report), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailureAsText(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for baseline compare:{}error:{}"), "");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/contractTest", "/contractTest")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    handleContractTest(request, responseWriter, canHandle, warDeployment);
                } else {
                    canHandle.complete(true);
                }

            } else if (request.matches("PUT", PATH_PREFIX + "/trafficValidate", "/trafficValidate")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    handleTrafficValidate(request, responseWriter, canHandle, warDeployment);
                } else {
                    canHandle.complete(true);
                }

            } else if (request.matches("PUT", PATH_PREFIX + "/pact/import", "/pact/import")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String requestBody = request.getBodyAsJsonOrXmlString();
                        if (requestBody == null || requestBody.trim().isEmpty()) {
                            throw new IllegalArgumentException("Pact import request body is required — must be a Pact v3 contract JSON document");
                        }
                        org.mockserver.imports.ImportRedaction.Options redactionOptions = buildImportRedactionOptions(request);
                        List<Expectation> importedExpectations = new org.mockserver.mock.pact.PactImporter()
                            .importExpectations(requestBody, redactionOptions);
                        List<Expectation> upsertedExpectations = add(
                            importedExpectations.toArray(new Expectation[0])
                        );
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(CREATED.code())
                            .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), new LogEntry().setMessageFormat("exception handling request for pact import:{}error:{}"), "the Pact contract could not be read");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/pact/verify", "/pact/verify")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, handlePactVerify(request), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/pact", "/pact")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String consumer = request.getFirstQueryStringParameter("consumer");
                        String provider = request.getFirstQueryStringParameter("provider");
                        String pact = new org.mockserver.mock.pact.PactExporter()
                            .export(requestMatchers.retrieveActiveExpectations(null), consumer, provider);
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(OK.code())
                            .withBody(pact, MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, false, null, "the Pact contract could not be exported");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/mode", "/mode")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        MockMode mode = setMode(MockMode.parse(request.getFirstQueryStringParameter("mode")));
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(OK.code())
                            .withBody("{\"mode\":\"" + mode + "\",\"proxyUnmatchedRequests\":" + mode.proxyUnmatchedRequests() + "}", MediaType.JSON_UTF_8), true);
                    } catch (IllegalArgumentException iae) {
                        writeError(request, responseWriter, RequestErrors.notOneOf("invalid mode", "?mode", request.getFirstQueryStringParameter("mode"), "SIMULATE, SPY, CAPTURE"));
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/clear", "/clear")) {

                ControlPlaneNamespaceBinding namespaceBinding = namespacedControlPlaneRequestAuthenticated(request, responseWriter);
                if (namespaceBinding != null) {
                    if (!namespaceBinding.isRestricted()) {
                        clear(request);
                        responseWriter.writeResponse(request, OK);
                    } else if ("log".equalsIgnoreCase(request.getFirstQueryStringParameter("type"))) {
                        writeNamespaceBoundRefusal(request, responseWriter, "clearing the request log");
                    } else if (!refusedServerResourceUse(request, responseWriter, request.getBodyAsJsonOrXmlString())) {
                        clear(request, boundNamespace(request, namespaceBinding));
                        responseWriter.writeResponse(request, OK);
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/reset", "/reset")) {

                ControlPlaneNamespaceBinding namespaceBinding = namespacedControlPlaneRequestAuthenticated(request, responseWriter);
                if (namespaceBinding != null && namespaceBinding.isRestricted()) {
                    // a namespace-bound caller resets only its namespace's expectations, never the shared log and state
                    AUTHORIZED_RESET_AUDIT_ENTRY.remove();
                    requestMatchers.clearByNamespace(boundNamespace(request, namespaceBinding), UUIDService.getNonSecureUUID());
                    responseWriter.writeResponse(request, OK);
                } else if (namespaceBinding != null) {
                    org.mockserver.mock.audit.AuditEntry resetAuditEntry = AUTHORIZED_RESET_AUDIT_ENTRY.get();
                    AUTHORIZED_RESET_AUDIT_ENTRY.remove();
                    reset();
                    // reset() empties the audit trail too; the record of who reset it stays, as its first entry
                    if (resetAuditEntry != null) {
                        org.mockserver.mock.audit.AuditStore.getInstance().add(resetAuditEntry);
                    }
                    responseWriter.writeResponse(request, OK);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/clock", "/clock")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, handleClockPut(request), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/cassettes", "/cassettes")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleCassettesPut(request)), true);
                }
                canHandle.complete(true);

            } else if (chaosProfileName(request, "PUT", "/chaosExperiment/profiles/") != null) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosProfileSave(request, chaosProfileName(request, "PUT", "/chaosExperiment/profiles/"))), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/chaosExperiment", "/chaosExperiment")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosExperimentPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/loadScenario/start", "/loadScenario/start")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioStart(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/loadScenario/stop", "/loadScenario/stop")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioStop(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/loadScenario/generateFromOpenAPI", "/loadScenario/generateFromOpenAPI")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioGenerateFromOpenAPI(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/loadScenario/generateFromRecording", "/loadScenario/generateFromRecording")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioGenerateFromRecording(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/loadScenario", "/loadScenario")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/serviceChaos", "/serviceChaos")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleServiceChaosPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/tcpChaos", "/tcpChaos")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleTcpChaosPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/preemption", "/preemption")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handlePreemptionPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/grpcChaos", "/grpcChaos")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGrpcChaosPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/asyncapi/verify", "/asyncapi/verify")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleAsyncApiVerify(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/asyncapi/http", "/asyncapi/http")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleAsyncApiHttpImport(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/asyncapi", "/asyncapi")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleAsyncApiPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/breakpoint/matcher/remove", "/breakpoint/matcher/remove")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleBreakpointMatcherRemove(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/breakpoint/matcher/clear", "/breakpoint/matcher/clear")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleBreakpointMatcherClear(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/breakpoint/matchers", "/breakpoint/matchers")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleBreakpointMatcherList(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/breakpoint/matcher", "/breakpoint/matcher")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleBreakpointMatcherRegister(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/debugMismatch", "/debugMismatch")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, debugMismatch(request), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/explainUnmatched", "/explainUnmatched")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    writeWhenComplete(request, responseWriter, warDeployment, explainUnmatchedWithOptionalNarration(request));
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/explain")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    writeWhenComplete(request, responseWriter, warDeployment, explainWithOptionalNarration(request));
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/template/test")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    // rendered on the dry run's own threads, never this one; join() is bounded by its deadline
                    CompletableFuture<HttpResponse> dryRun = testTemplate(request);
                    if (warDeployment) {
                        responseWriter.writeResponse(request, dryRun.join(), true);
                    } else {
                        dryRun.thenAccept(dryRunResponse -> responseWriter.writeResponse(request, dryRunResponse, true));
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/retrieve", "/retrieve")) {

                ControlPlaneNamespaceBinding namespaceBinding = namespacedControlPlaneRequestAuthenticated(request, responseWriter);
                if (namespaceBinding != null) {
                    if (!namespaceBinding.isRestricted()) {
                        responseWriter.writeResponse(request, retrieve(request), true);
                    } else if (!"active_expectations".equalsIgnoreCase(request.getFirstQueryStringParameter("type"))) {
                        writeNamespaceBoundRefusal(request, responseWriter, "retrieving anything but active expectations");
                    } else if (isNotBlank(request.getFirstQueryStringParameter(FORWARD_UNMATCHED_TO_PARAMETER))) {
                        writeNamespaceBoundRefusal(request, responseWriter, "forwardUnmatchedTo");
                    } else if (!refusedServerResourceUse(request, responseWriter, request.getBodyAsJsonOrXmlString())) {
                        responseWriter.writeResponse(request, retrieve(request, boundNamespace(request, namespaceBinding)), true);
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/verify", "/verify")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    Verification verification = withPossibleTimes(getVerificationSerializer().deserialize(request.getBodyAsJsonOrXmlString()));
                    requireUsableVerificationMatchers(request, Collections.singletonList(verification.getHttpRequest()), false);
                    verify(verification, result -> {
                        if (isEmpty(result)) {
                            responseWriter.writeResponse(request, ACCEPTED);
                        } else {
                            responseWriter.writeResponse(request, MockServerError.verificationFailed(result).toResponse(request, ErrorForm.TEXT), true);
                        }
                        canHandle.complete(true);
                    });
                } else {
                    canHandle.complete(true);
                }

            } else if (request.matches("PUT", PATH_PREFIX + "/verifySequence", "/verifySequence")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    VerificationSequence verificationSequence = getVerificationSequenceSerializer().deserialize(request.getBodyAsJsonOrXmlString());
                    requireUsableVerificationMatchers(request, verificationSequence.getHttpRequests(), true);
                    verify(verificationSequence, result -> {
                        if (isEmpty(result)) {
                            responseWriter.writeResponse(request, ACCEPTED);
                        } else {
                            responseWriter.writeResponse(request, MockServerError.verificationFailed(result).toResponse(request, ErrorForm.TEXT), true);
                        }
                        canHandle.complete(true);
                    });
                } else {
                    canHandle.complete(true);
                }

            } else if (request.matches("PUT", PATH_PREFIX + "/llm/verifyAgentRun") || request.matches("PUT", PATH_PREFIX + "/llm/verifyToolCall")
                || request.matches("PUT", PATH_PREFIX + "/llm/verifyCostBudget") || request.matches("PUT", PATH_PREFIX + "/llm/verifyStructuredOutput")
                || request.matches("PUT", PATH_PREFIX + "/llm/explainAgentRun")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    writeWhenComplete(request, responseWriter, warDeployment, checkAgentRun(request, warDeployment));
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/verifySLO", "/verifySLO")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleVerifySlo(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/crud", "/crud")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                        CrudExpectationsDefinition definition = RequestErrors.read(objectMapper, request.getBodyAsJsonOrXmlString(), CrudExpectationsDefinition.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid CRUD resource definition");
                        if (definition.getBasePath() == null || definition.getBasePath().isEmpty()) {
                            writeError(request, responseWriter, RequestErrors.required("invalid CRUD resource definition", "$.basePath", "give the path the resource is served under, such as \"/users\""));
                        } else {
                            CrudDataStore store = new CrudDataStore(
                                definition.getIdField() != null ? definition.getIdField() : "id",
                                definition.getIdStrategy() != null ? definition.getIdStrategy() : CrudExpectationsDefinition.IdStrategy.AUTO_INCREMENT,
                                definition.getInitialData()
                            );
                            CrudActionHandler handler = new CrudActionHandler(store, definition.getBasePath());
                            crudDispatcher.register(definition.getBasePath(), handler);
                            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                                mockServerLogger.logEvent(
                                    new LogEntry()
                                        .setLogLevel(Level.INFO)
                                        .setMessageFormat("registered CRUD resource at base path:{}")
                                        .setArguments(definition.getBasePath())
                                );
                            }
                            com.fasterxml.jackson.databind.node.ObjectNode responseNode = objectMapper.createObjectNode();
                            responseNode.put("basePath", definition.getBasePath());
                            responseNode.put("idField", definition.getIdField() != null ? definition.getIdField() : "id");
                            responseNode.put("idStrategy", (definition.getIdStrategy() != null ? definition.getIdStrategy() : CrudExpectationsDefinition.IdStrategy.AUTO_INCREMENT).name());
                            responseNode.put("itemCount", store.size());
                            responseWriter.writeResponse(request, response()
                                .withStatusCode(CREATED.code())
                                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(responseNode), MediaType.JSON_UTF_8), true);
                        }
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), null, "invalid CRUD resource definition");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/grpc/descriptors", "/grpc/descriptors")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        byte[] bodyBytes = request.getBodyAsRawBytes();
                        if (bodyBytes != null && bodyBytes.length > 0) {
                            grpcDescriptorStore.loadDescriptorSet(bodyBytes);
                            responseWriter.writeResponse(request, response()
                                .withStatusCode(CREATED.code())
                                .withBody("{\"status\":\"loaded\"}", MediaType.JSON_UTF_8), true);
                        } else {
                            writeError(request, responseWriter, RequestErrors.invalid("invalid gRPC descriptor set", null, "the body is empty", GRPC_DESCRIPTOR_HINT));
                        }
                    } catch (Exception e) {
                        if (isInvalidDescriptorSet(e)) {
                            writeError(request, responseWriter, RequestErrors.invalid("invalid gRPC descriptor set", null, descriptorProblem(e), GRPC_DESCRIPTOR_HINT));
                        } else {
                            writeEndpointFailure(request, responseWriter, e, isClientError(e), null, "invalid gRPC descriptor set");
                        }
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/grpc/services", "/grpc/services")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                        com.fasterxml.jackson.databind.node.ArrayNode servicesArray = objectMapper.createArrayNode();
                        for (java.util.Map.Entry<String, com.google.protobuf.Descriptors.ServiceDescriptor> entry : grpcDescriptorStore.getAllServices().entrySet()) {
                            com.fasterxml.jackson.databind.node.ObjectNode serviceNode = objectMapper.createObjectNode();
                            serviceNode.put("name", entry.getKey());
                            com.fasterxml.jackson.databind.node.ArrayNode methodsArray = serviceNode.putArray("methods");
                            for (com.google.protobuf.Descriptors.MethodDescriptor method : entry.getValue().getMethods()) {
                                com.fasterxml.jackson.databind.node.ObjectNode methodNode = objectMapper.createObjectNode();
                                methodNode.put("name", method.getName());
                                methodNode.put("inputType", method.getInputType().getFullName());
                                methodNode.put("outputType", method.getOutputType().getFullName());
                                methodNode.put("clientStreaming", method.isClientStreaming());
                                methodNode.put("serverStreaming", method.isServerStreaming());
                                methodsArray.add(methodNode);
                            }
                            servicesArray.add(serviceNode);
                        }
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(OK.code())
                            .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(servicesArray), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, false, null, "the gRPC services could not be listed");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/grpc/health", "/grpc/health")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGrpcHealthPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/grpc/clear", "/grpc/clear")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    grpcDescriptorStore.reset();
                    responseWriter.writeResponse(request, OK);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/wasm/modules", "/wasm/modules")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    if (!configuration.wasmEnabled()) {
                        writeError(request, responseWriter, RequestErrors.featureDisabled("WASM support is disabled", "wasmEnabled", "false"));
                    } else {
                        try {
                            String moduleName = request.getFirstQueryStringParameter("name");
                            if (isBlank(moduleName)) {
                                writeError(request, responseWriter, RequestErrors.described("invalid WASM module upload", "query parameter 'name' is required"));
                            } else {
                                byte[] bodyBytes = request.getBodyAsRawBytes();
                                if (bodyBytes != null && bodyBytes.length > 0) {
                                    MockServerError rejection = null;
                                    org.mockserver.wasm.WasmStore store = org.mockserver.wasm.WasmStore.getInstance();
                                    try {
                                        store.checkCanStore(moduleName, bodyBytes.length);
                                        // parsed outside the shared cache, and cached only while the store holds it
                                        org.mockserver.wasm.WasmRuntime upload = org.mockserver.wasm.WasmRuntime.unshared(bodyBytes, configuration);
                                        try {
                                            long weight = upload.checkBeforeParse();
                                            store.checkCanStore(moduleName, bodyBytes.length, weight);
                                            upload.validateWithinBudget();
                                            store.put(moduleName, bodyBytes, weight);
                                            store.ifStored(moduleName, bodyBytes, upload::cacheParsedModule);
                                        } finally {
                                            upload.release();
                                        }
                                    } catch (org.mockserver.wasm.WasmStore.WasmModuleLimitException overLimit) {
                                        rejection = wasmRejection("the WASM module was not loaded", REQUEST_ENTITY_TOO_LARGE, overLimit.getMessage());
                                    } catch (org.mockserver.wasm.WasmRuntime.WasmValidationException refused) {
                                        rejection = wasmRejection("the WASM module was not loaded", wasmValidationStatus(refused), refused.getMessage());
                                    }
                                    if (rejection != null) {
                                        writeError(request, responseWriter, rejection);
                                    } else {
                                        responseWriter.writeResponse(request, withDashboardCORS(request, response()
                                            .withStatusCode(CREATED.code())
                                            .withBody(ObjectMapperFactory.createObjectMapper().createObjectNode()
                                                .put("status", "loaded")
                                                .put("moduleName", moduleName)
                                                .toString(), MediaType.JSON_UTF_8)), true);
                                    }
                                } else {
                                    writeError(request, responseWriter, RequestErrors.invalid("invalid WASM module upload", null, "the body is empty", "send the compiled .wasm bytes as the body"));
                                }
                            }
                        } catch (Exception e) {
                            writeEndpointFailure(request, responseWriter, e, false, null, "the WASM module could not be loaded");
                        }
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/files/store", "/files/store")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        String bodyString = request.getBodyAsJsonOrXmlString();
                        if (isNotBlank(bodyString)) {
                            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(bodyString);
                            if (node.has("name") && node.has("content")) {
                                String fileName = node.get("name").asText();
                                String content = node.get("content").asText();
                                byte[] fileContent;
                                if (node.has("base64") && node.get("base64").asBoolean()) {
                                    fileContent = java.util.Base64.getDecoder().decode(content);
                                } else {
                                    fileContent = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                                }
                                fileStore.store(fileName, fileContent);
                                responseWriter.writeResponse(request, response()
                                    .withStatusCode(CREATED.code())
                                    .withBody("{\"name\":\"" + fileName + "\",\"size\":" + fileContent.length + "}", MediaType.JSON_UTF_8), true);
                            } else {
                                writeError(request, responseWriter, RequestErrors.required("invalid file store request", node.has("name") ? "$.content" : "$.name", "give the file's name and its content, with \"base64\": true for binary content"));
                            }
                        } else {
                            writeError(request, responseWriter, RequestErrors.required("invalid file store request", "$.name", "send a JSON body with the file's name and content"));
                        }
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), null, "invalid file store request");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/files/retrieve", "/files/retrieve")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(request.getBodyAsJsonOrXmlString());
                        String fileName = node.has("name") ? node.get("name").asText() : null;
                        if (isBlank(fileName)) {
                            writeError(request, responseWriter, RequestErrors.required("invalid file request", "$.name", "give the name of a stored file"));
                        } else {
                            byte[] content = fileStore.retrieve(fileName);
                            if (content != null) {
                                responseWriter.writeResponse(request, response()
                                    .withStatusCode(OK.code())
                                    .withBody(content), true);
                            } else {
                                writeError(request, responseWriter, RequestErrors.notFound("no file is stored with this name", "$.name", fileName, "list the stored files with PUT /mockserver/files/list"));
                            }
                        }
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), null, "invalid file retrieve request");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/files/list", "/files/list")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                        responseWriter.writeResponse(request, response()
                            .withStatusCode(OK.code())
                            .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(fileStore.listFiles()), MediaType.JSON_UTF_8), true);
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, false, null, "the files could not be listed");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/files/delete", "/files/delete")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    try {
                        com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(request.getBodyAsJsonOrXmlString());
                        String fileName = node.has("name") ? node.get("name").asText() : null;
                        if (isBlank(fileName)) {
                            writeError(request, responseWriter, RequestErrors.required("invalid file request", "$.name", "give the name of a stored file"));
                        } else if (fileStore.delete(fileName)) {
                            responseWriter.writeResponse(request, OK);
                        } else {
                            writeError(request, responseWriter, RequestErrors.notFound("no file is stored with this name", "$.name", fileName, "list the stored files with PUT /mockserver/files/list"));
                        }
                    } catch (Exception e) {
                        writeEndpointFailure(request, responseWriter, e, isClientError(e), null, "invalid file delete request");
                    }
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/generateExpectation", "/generateExpectation")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGenerateExpectation(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT") && request.getPath() != null
                && request.getPath().getValue() != null
                && (request.getPath().getValue().startsWith(PATH_PREFIX + "/scenario/")
                    || request.getPath().getValue().startsWith("/scenario/"))) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleScenarioPut(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/replay", "/replay")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    handleReplay(request, responseWriter, canHandle);
                } else {
                    canHandle.complete(true);
                }

            } else if (request.matches("PUT", PATH_PREFIX + "/diff", "/diff")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleDiff(request)), true);
                }
                canHandle.complete(true);

            } else if (request.matches("PUT", PATH_PREFIX + "/drift/clear", "/drift/clear")) {

                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    org.mockserver.mock.drift.DriftStore.getInstance().clear();
                    responseWriter.writeResponse(request, withDashboardCORS(request, response()
                        .withStatusCode(OK.code())
                        .withBody("{\"status\":\"cleared\"}", MediaType.JSON_UTF_8)), true);
                }
                canHandle.complete(true);

            } else {

                canHandle.complete(false);

            }

            try {
                return canHandle.get(configuration.maxFutureTimeoutInMillis(), MILLISECONDS);
            } catch (InterruptedException | ExecutionException | TimeoutException ex) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setMessageFormat("exception handling request:{}error:{}")
                        .setArguments(request, ex.getMessage())
                        .setThrowable(ex)
                );
                return false;
            }

        } else if (request.matches("GET")) {

            if (request.matches("GET", PATH_PREFIX + "/clock", "/clock")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, handleClockGet(request), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/config", "/config")) {
                // Effective configuration: each property's resolved value and the source tier that
                // supplied it, with sensitive values redacted (mirrors the --print-config CLI flag);
                // ?nonDefault=true leaves out the properties at their built-in default.
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    boolean nonDefaultOnly = "true".equalsIgnoreCase(request.getFirstQueryStringParameter("nonDefault"));
                    responseWriter.writeResponse(request, withDashboardCORS(request, response()
                        .withStatusCode(OK.code())
                        .withBody(ConfigurationProperties.effectiveConfigurationAsJson(nonDefaultOnly), MediaType.JSON_UTF_8)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/proxyConfiguration", "/proxyConfiguration")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleProxyConfiguration(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/cassettes", "/cassettes")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleCassettesGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/breakpoint/matchers", "/breakpoint/matchers")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleBreakpointMatcherList(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/chaosExperiment/profiles", "/chaosExperiment/profiles")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosProfileList(request)), true);
                }
                return true;
            }
            if (chaosProfileName(request, "GET", "/chaosExperiment/profiles/") != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosProfileGet(request, chaosProfileName(request, "GET", "/chaosExperiment/profiles/"))), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/chaosExperiment/history", "/chaosExperiment/history")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosExperimentHistoryGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/chaosExperiment", "/chaosExperiment")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosExperimentGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/loadScenario", "/loadScenario")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioGet(request)), true);
                }
                return true;
            }
            if (loadScenarioReportName(request) != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioReport(request, loadScenarioReportName(request), request.getFirstQueryStringParameter("format"))), true);
                }
                return true;
            }
            if (loadScenarioName(request, "GET") != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioGetOne(request, loadScenarioName(request, "GET"))), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/serviceChaos", "/serviceChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleServiceChaosGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/tcpChaos", "/tcpChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleTcpChaosGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/preemption", "/preemption")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handlePreemptionGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/grpcChaos", "/grpcChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGrpcChaosGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/mode", "/mode")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    boolean proxyFlag = configuration.attemptToProxyIfNoMatchingExpectation();
                    // report the last explicitly-set mode when it still agrees with the live flag
                    // (so CAPTURE round-trips), otherwise derive the mode from the flag
                    MockMode mode = (mockMode != null && mockMode.proxyUnmatchedRequests() == proxyFlag)
                        ? mockMode
                        : MockMode.fromProxyFlag(proxyFlag);
                    responseWriter.writeResponse(request, response()
                        .withStatusCode(OK.code())
                        .withBody("{\"mode\":\"" + mode + "\",\"proxyUnmatchedRequests\":" + mode.proxyUnmatchedRequests() + "}", MediaType.JSON_UTF_8), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/wasm/modules", "/wasm/modules")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    if (!configuration.wasmEnabled()) {
                        writeError(request, responseWriter, RequestErrors.featureDisabled("WASM support is disabled", "wasmEnabled", "false"));
                    } else {
                        try {
                            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                            com.fasterxml.jackson.databind.node.ArrayNode modulesArray = objectMapper.createArrayNode();
                            for (String name : org.mockserver.wasm.WasmStore.getInstance().listNames()) {
                                modulesArray.add(name);
                            }
                            responseWriter.writeResponse(request, withDashboardCORS(request, response()
                                .withStatusCode(OK.code())
                                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(modulesArray), MediaType.JSON_UTF_8)), true);
                        } catch (Exception e) {
                            writeEndpointFailure(request, responseWriter, e, false, null, "the WASM modules could not be listed");
                        }
                    }
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/asyncapi", "/asyncapi")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleAsyncApiGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/drift", "/drift")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleDriftGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/logEntryBody", "/logEntryBody")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLogEntryBodyGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/audit", "/audit")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleAuditGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/grpc/health", "/grpc/health")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGrpcHealthGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET", PATH_PREFIX + "/cluster", "/cluster")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleClusterGet(request)), true);
                }
                return true;
            }
            if (request.matches("GET") && request.getPath() != null
                && request.getPath().getValue() != null
                && (request.getPath().getValue().startsWith(PATH_PREFIX + "/scenario/")
                    || request.getPath().getValue().startsWith("/scenario/")
                    || request.getPath().getValue().equals(PATH_PREFIX + "/scenario")
                    || request.getPath().getValue().equals("/scenario"))) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleScenarioGet(request)), true);
                }
                return true;
            }
            return false;

        } else if (request.matches("PATCH")) {

            if (request.matches("PATCH", PATH_PREFIX + "/serviceChaos", "/serviceChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleServiceChaosPatch(request)), true);
                }
                return true;
            }
            if (request.matches("PATCH", PATH_PREFIX + "/tcpChaos", "/tcpChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleTcpChaosPatch(request)), true);
                }
                return true;
            }
            if (request.matches("PATCH", PATH_PREFIX + "/grpcChaos", "/grpcChaos")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleGrpcChaosPatch(request)), true);
                }
                return true;
            }
            return false;

        } else if (request.matches("DELETE")) {

            if (request.matches("DELETE", PATH_PREFIX + "/wasm/modules", "/wasm/modules")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    if (!configuration.wasmEnabled()) {
                        writeError(request, responseWriter, RequestErrors.featureDisabled("WASM support is disabled", "wasmEnabled", "false"));
                    } else {
                        String moduleName = request.getFirstQueryStringParameter("name");
                        if (isBlank(moduleName)) {
                            writeError(request, responseWriter, RequestErrors.described("invalid WASM module removal", "query parameter 'name' is required"));
                        } else if (org.mockserver.wasm.WasmStore.getInstance().contains(moduleName)) {
                            org.mockserver.wasm.WasmStore.getInstance().remove(moduleName);
                            responseWriter.writeResponse(request, withDashboardCORS(request, response().withStatusCode(OK.code())), true);
                        } else {
                            writeError(request, responseWriter, RequestErrors.notFound("no WASM module is loaded with this name", "?name", moduleName, "list the loaded modules with GET /mockserver/wasm/modules"));
                        }
                    }
                }
                return true;
            }
            if (chaosProfileName(request, "DELETE", "/chaosExperiment/profiles/") != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosProfileDelete(request, chaosProfileName(request, "DELETE", "/chaosExperiment/profiles/"))), true);
                }
                return true;
            }
            if (request.matches("DELETE", PATH_PREFIX + "/chaosExperiment", "/chaosExperiment")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosExperimentDelete(request)), true);
                }
                return true;
            }
            if (request.matches("DELETE", PATH_PREFIX + "/loadScenario", "/loadScenario")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioDeleteAll(request)), true);
                }
                return true;
            }
            if (loadScenarioName(request, "DELETE") != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleLoadScenarioDeleteOne(request, loadScenarioName(request, "DELETE"))), true);
                }
                return true;
            }
            if (request.matches("DELETE", PATH_PREFIX + "/cassettes", "/cassettes")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleCassettesDelete(request)), true);
                }
                return true;
            }
            if (request.matches("DELETE", PATH_PREFIX + "/preemption", "/preemption")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handlePreemptionDelete()), true);
                }
                return true;
            }
            return false;

        } else if (request.matches("POST")) {

            if (chaosProfileName(request, "POST", "/chaosExperiment/apply/") != null) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    responseWriter.writeResponse(request, withDashboardCORS(request, handleChaosProfileApply(request, chaosProfileName(request, "POST", "/chaosExperiment/apply/"))), true);
                }
                return true;
            }
            if (request.matches("POST", PATH_PREFIX + "/wasm/test", "/wasm/test")) {
                if (controlPlaneRequestAuthenticated(request, responseWriter)) {
                    if (!configuration.wasmEnabled()) {
                        writeError(request, responseWriter, RequestErrors.featureDisabled("WASM support is disabled", "wasmEnabled", "false"));
                    } else {
                        responseWriter.writeResponse(request, withDashboardCORS(request, handleWasmTest(request)), true);
                    }
                }
                return true;
            }
            return false;

        } else {

            return false;

        }

    }

    private static MockServerError wasmRejection(String summary, io.netty.handler.codec.http.HttpResponseStatus status, String reason) {
        ErrorKind kind = status.code() == REQUEST_ENTITY_TOO_LARGE.code() ? ErrorKind.TOO_LARGE : status.code() == SERVICE_UNAVAILABLE.code() ? ErrorKind.UNAVAILABLE : ErrorKind.INVALID_REQUEST;
        return MockServerError.error(kind, summary).problem(RequestErrors.described(reason)).build();
    }

    private static io.netty.handler.codec.http.HttpResponseStatus wasmValidationStatus(org.mockserver.wasm.WasmRuntime.WasmValidationException refused) {
        switch (refused.getReason()) {
            case TOO_LARGE:
                return REQUEST_ENTITY_TOO_LARGE;
            case BUSY:
                return SERVICE_UNAVAILABLE;
            default:
                return BAD_REQUEST;
        }
    }

    /**
     * Test a WASM module against a sample request without a live expectation.
     * <p>
     * Accepts {@code { "module": "<base64>", "request": { method, path, headers, body } }}
     * and returns {@code { "matched": true|false }}, so IDEs/users can validate a module
     * against a sample request. Fails closed: invalid modules report {@code matched=false}.
     */
    private HttpResponse handleWasmTest(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        // an inline module is parsed outside the shared cache, so testing it never displaces a stored module
        org.mockserver.wasm.WasmRuntime inlineRuntime = null;
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return jsonError(request, RequestErrors.required("invalid WASM test request", "$.module", "give the module as base64-encoded WASM bytes, or name a loaded module in moduleName"));
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);
            String moduleField = node.has("module") && !node.get("module").isNull() ? node.get("module").asText() : null;
            byte[] wasmBytes;
            if (isNotBlank(moduleField)) {
                try {
                    wasmBytes = java.util.Base64.getDecoder().decode(moduleField);
                } catch (IllegalArgumentException e) {
                    return invalidJson(request, "invalid WASM test request", "'module' is not base64: give the compiled .wasm bytes, base64-encoded");
                }
                try {
                    org.mockserver.wasm.WasmStore.checkModuleSize(wasmBytes.length);
                    inlineRuntime = org.mockserver.wasm.WasmRuntime.unshared(wasmBytes, configuration);
                    inlineRuntime.validateWithinBudget();
                } catch (org.mockserver.wasm.WasmStore.WasmModuleLimitException tooLarge) {
                    return jsonError(request, wasmRejection("invalid WASM test request", REQUEST_ENTITY_TOO_LARGE, tooLarge.getMessage()));
                } catch (org.mockserver.wasm.WasmRuntime.WasmValidationException refused) {
                    // an invalid inline module reports matched=false, as live matching fails closed
                    if (refused.getReason() == org.mockserver.wasm.WasmRuntime.WasmValidationException.Reason.INVALID) {
                        return response()
                            .withStatusCode(OK.code())
                            .withBody(objectMapper.createObjectNode().put("matched", false).toString(), MediaType.JSON_UTF_8);
                    }
                    return jsonError(request, wasmRejection("invalid WASM test request", wasmValidationStatus(refused), refused.getMessage()));
                }
            } else if (node.has("moduleName") && !node.get("moduleName").isNull()) {
                String moduleName = node.get("moduleName").asText();
                wasmBytes = org.mockserver.wasm.WasmStore.getInstance().get(moduleName);
                if (wasmBytes == null) {
                    return jsonError(request, RequestErrors.notFound("no WASM module is loaded with this name", "$.moduleName", moduleName, "list the loaded modules with GET /mockserver/wasm/modules"));
                }
            } else {
                return jsonError(request, RequestErrors.required("invalid WASM test request", "$.module", "give the module as base64-encoded WASM bytes, or name a loaded module in moduleName"));
            }

            com.fasterxml.jackson.databind.JsonNode requestNode = node.get("request");
            String method = "";
            String path = "";
            String sampleBody = null;
            org.mockserver.wasm.WasmRequest wasmRequest;
            if (requestNode != null && requestNode.isObject()) {
                method = requestNode.has("method") && !requestNode.get("method").isNull() ? requestNode.get("method").asText() : "";
                path = requestNode.has("path") && !requestNode.get("path").isNull() ? requestNode.get("path").asText() : "";
                sampleBody = requestNode.has("body") && !requestNode.get("body").isNull() ? requestNode.get("body").asText() : null;
                wasmRequest = new org.mockserver.wasm.WasmRequest(method, path, null, null, null, sampleBody);
                addWasmMultiValued(requestNode.get("headers"), wasmRequest::withHeader);
                addWasmMultiValued(requestNode.get("queryStringParameters"), wasmRequest::withQueryStringParameter);
                com.fasterxml.jackson.databind.JsonNode cookiesNode = requestNode.get("cookies");
                if (cookiesNode != null && cookiesNode.isObject()) {
                    java.util.Iterator<String> cookieNames = cookiesNode.fieldNames();
                    while (cookieNames.hasNext()) {
                        String name = cookieNames.next();
                        com.fasterxml.jackson.databind.JsonNode valueNode = cookiesNode.get(name);
                        wasmRequest.withCookie(name, valueNode == null || valueNode.isNull() ? null : valueNode.asText());
                    }
                }
            } else {
                wasmRequest = org.mockserver.wasm.WasmRequest.ofBody(sampleBody);
            }

            org.mockserver.wasm.WasmRuntime runtime = inlineRuntime != null ? inlineRuntime : new org.mockserver.wasm.WasmRuntime(wasmBytes, configuration);
            boolean matched = runtime.callMatch(wasmRequest);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("matched", matched);
            // Optionally exercise the shape_response export (ABI v3): when the caller supplies a candidate
            // "response", return the shaped response the module would produce (or null when it does not shape
            // / opts out / fails), so IDEs can preview response shaping without a live expectation.
            com.fasterxml.jackson.databind.JsonNode candidateResponseNode = node.get("response");
            if (candidateResponseNode != null && candidateResponseNode.isObject()) {
                addWasmShapedResponse(result, runtime, wasmRequest, candidateResponseNode);
            }
            return response()
                .withStatusCode(OK.code())
                .withBody(result.toString(), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return failedJson(request, "invalid WASM test request", e);
        } finally {
            // the response holds only JSON, so the inline parsed form is not needed once it is built
            if (inlineRuntime != null) {
                inlineRuntime.release();
            }
        }
    }

    /**
     * Exercise a module's {@code shape_response} export against a caller-supplied candidate response and
     * add the shaped result to {@code result} under {@code "shaped"} (or {@code null} when the module does
     * not shape, opts out, or fails — the endpoint stays fail-safe). Used by {@code POST /wasm/test}.
     */
    private static void addWasmShapedResponse(com.fasterxml.jackson.databind.node.ObjectNode result,
                                              org.mockserver.wasm.WasmRuntime runtime,
                                              org.mockserver.wasm.WasmRequest wasmRequest,
                                              com.fasterxml.jackson.databind.JsonNode responseNode) {
        try {
            Integer statusCode = responseNode.has("statusCode") && responseNode.get("statusCode").isNumber()
                ? responseNode.get("statusCode").intValue() : null;
            String body = responseNode.has("body") && !responseNode.get("body").isNull()
                ? responseNode.get("body").asText() : null;
            java.util.Map<String, java.util.List<String>> headers = new java.util.LinkedHashMap<>();
            com.fasterxml.jackson.databind.JsonNode headersNode = responseNode.get("headers");
            if (headersNode != null && headersNode.isObject()) {
                java.util.Iterator<String> names = headersNode.fieldNames();
                while (names.hasNext()) {
                    String name = names.next();
                    com.fasterxml.jackson.databind.JsonNode valuesNode = headersNode.get(name);
                    java.util.List<String> values = new java.util.ArrayList<>();
                    if (valuesNode != null && valuesNode.isArray()) {
                        for (com.fasterxml.jackson.databind.JsonNode v : valuesNode) {
                            if (!v.isNull()) {
                                values.add(v.asText());
                            }
                        }
                    } else if (valuesNode != null && !valuesNode.isNull()) {
                        values.add(valuesNode.asText());
                    }
                    headers.put(name, values);
                }
            }
            org.mockserver.wasm.WasmResponse shaped = runtime
                .callShape(wasmRequest, new org.mockserver.wasm.WasmResponse(statusCode, headers, body));
            if (shaped == null) {
                result.putNull("shaped");
                return;
            }
            com.fasterxml.jackson.databind.node.ObjectNode shapedNode = result.putObject("shaped");
            if (shaped.getStatusCode() == null) {
                shapedNode.putNull("statusCode");
            } else {
                shapedNode.put("statusCode", shaped.getStatusCode());
            }
            com.fasterxml.jackson.databind.node.ObjectNode shapedHeaders = shapedNode.putObject("headers");
            if (shaped.getHeaders() != null) {
                for (java.util.Map.Entry<String, java.util.List<String>> entry : shaped.getHeaders().entrySet()) {
                    com.fasterxml.jackson.databind.node.ArrayNode values = shapedHeaders.putArray(entry.getKey());
                    if (entry.getValue() != null) {
                        for (String value : entry.getValue()) {
                            values.add(value);
                        }
                    }
                }
            }
            if (shaped.getBody() == null) {
                shapedNode.putNull("body");
            } else {
                shapedNode.put("body", shaped.getBody());
            }
        } catch (Exception e) {
            // fail-safe: a broken shaper never breaks the test endpoint
            result.putNull("shaped");
        }
    }

    /**
     * Add a {@code name -> [values]} (or {@code name -> value}) JSON object from the sample
     * request into the {@link org.mockserver.wasm.WasmRequest} envelope, used for both the
     * {@code headers} and {@code queryStringParameters} fields of the {@code /wasm/test} payload.
     */
    private static void addWasmMultiValued(com.fasterxml.jackson.databind.JsonNode node, java.util.function.BiConsumer<String, String> add) {
        if (node == null || !node.isObject()) {
            return;
        }
        java.util.Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            com.fasterxml.jackson.databind.JsonNode valuesNode = node.get(name);
            if (valuesNode != null && valuesNode.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode v : valuesNode) {
                    add.accept(name, v.isNull() ? null : v.asText());
                }
            } else if (valuesNode != null) {
                add.accept(name, valuesNode.isNull() ? null : valuesNode.asText());
            }
        }
    }

    private HttpResponse handleClockPut(HttpRequest request) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return jsonError(request, RequestErrors.required("invalid clock request", "$.action", "give one of freeze, advance or reset"));
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);
            String action = node.has("action") ? node.get("action").asText() : null;
            if (isBlank(action)) {
                return jsonError(request, RequestErrors.required("invalid clock request", "$.action", "give one of freeze, advance or reset"));
            }
            switch (action.toLowerCase()) {
                case "freeze": {
                    java.time.Instant instant = null;
                    if (node.has("instant") && !node.get("instant").isNull()) {
                        try {
                            instant = java.time.Instant.parse(node.get("instant").asText());
                        } catch (Exception e) {
                            return jsonError(request, RequestErrors.invalid("invalid clock request", "$.instant", "is not an ISO-8601 instant", "give a time such as 2024-01-01T00:00:00Z"));
                        }
                    }
                    if (instant != null && !representableInEpochMillis(instant)) {
                        return invalidJson(request, "invalid clock request", "'instant' is outside the range MockServer's clock can represent");
                    }
                    TimeService.freeze(instant);
                    break;
                }
                case "advance": {
                    long durationMillis = 0;
                    if (node.has("durationMillis") && !node.get("durationMillis").isNull()) {
                        durationMillis = node.get("durationMillis").asLong(0);
                    }
                    if (durationMillis <= 0) {
                        return jsonError(request, RequestErrors.invalid("invalid clock request", "$.durationMillis", "must be a positive number", "give how many milliseconds to move the clock forward"));
                    }
                    // the clock is reported in epoch milliseconds, so it must not move past Long.MAX_VALUE of them
                    long currentEpochMillis = TimeService.now().toEpochMilli();
                    if (durationMillis > Long.MAX_VALUE - currentEpochMillis) {
                        return invalidJson(request, "invalid clock request", "'durationMillis' must be at most " + (Long.MAX_VALUE - currentEpochMillis) + ", or the clock would pass the latest time it can represent");
                    }
                    TimeService.advance(java.time.Duration.ofMillis(durationMillis));
                    break;
                }
                case "reset": {
                    TimeService.reset();
                    break;
                }
                default: {
                    return jsonError(request, RequestErrors.invalid("invalid clock request", "$.action", "is not an action", "give one of freeze, advance or reset"));
                }
            }
            // success response
            java.time.Instant currentInstant = TimeService.now();
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("clock " + action.toLowerCase() + ", current instant:{}")
                        .setArguments(currentInstant)
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
            resultNode.put("status", action.toLowerCase());
            resultNode.put("currentInstant", currentInstant.toString());
            resultNode.put("currentEpochMillis", currentInstant.toEpochMilli());
            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return failedJson(request, "invalid clock request", e);
        }
    }

    private static boolean representableInEpochMillis(java.time.Instant instant) {
        try {
            instant.toEpochMilli();
            return true;
        } catch (ArithmeticException e) {
            return false;
        }
    }

    private HttpResponse handleClockGet(HttpRequest request) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            java.time.Instant currentInstant = TimeService.now();
            com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
            resultNode.put("currentInstant", currentInstant.toString());
            resultNode.put("currentEpochMillis", currentInstant.toEpochMilli());
            resultNode.put("frozen", TimeService.isFrozen());
            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /**
     * Serves the copy-paste proxy-setup information — the active Certificate Authority certificate path
     * and PEM (public certificate only, never the private key), the HTTPS proxy URL, and OS-specific
     * environment-variable blocks — the same information printed on startup. Returns the plain-text
     * copy-paste block when the request Accepts text/plain, otherwise a JSON document.
     */
    private HttpResponse handleProxyConfiguration(HttpRequest request) {
        try {
            org.mockserver.socket.tls.KeyAndCertificateFactory keyAndCertificateFactory =
                org.mockserver.socket.tls.KeyAndCertificateFactoryFactory.createKeyAndCertificateFactory(configuration, mockServerLogger);
            String caCertificatePath = keyAndCertificateFactory.writeCertificateAuthorityToDisk();
            List<Integer> ports = getPort() == null ? Collections.emptyList() : Collections.singletonList(getPort());
            org.mockserver.socket.tls.ProxySetupInfo info =
                new org.mockserver.socket.tls.ProxySetupInfo(caCertificatePath, ports, configuration, System.getProperty("os.name"));

            String acceptHeader = request.getFirstHeader("Accept");
            if (acceptHeader != null && acceptHeader.toLowerCase().contains("text/plain")) {
                return response()
                    .withStatusCode(OK.code())
                    .withBody(info.copyPasteText(), MediaType.create("text", "plain").withCharset(UTF_8));
            }

            // public certificate only — the private key is never read or exposed here
            String caCertificatePem = "";
            try {
                caCertificatePem = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(caCertificatePath)), UTF_8);
            } catch (Exception ignore) {
                // PEM contents are best-effort; the path is still returned
            }

            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            com.fasterxml.jackson.databind.node.ObjectNode resultNode = objectMapper.createObjectNode();
            resultNode.put("caCertificatePath", info.caCertificatePath());
            resultNode.put("caCertificatePem", caCertificatePem);
            resultNode.put("httpsProxy", info.httpsProxyUrl());
            com.fasterxml.jackson.databind.node.ObjectNode environmentVariables = resultNode.putObject("environmentVariables");
            environmentVariables.put("unix", info.unixEnvBlock());
            environmentVariables.put("powershell", info.powershellEnvBlock());
            resultNode.put("usingDefaultCa", info.usingDefaultCa());
            if (info.warning() != null) {
                resultNode.put("warning", info.warning());
            } else {
                resultNode.putNull("warning");
            }
            return response()
                .withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(resultNode), MediaType.JSON_UTF_8);
        } catch (Throwable throwable) {
            // Throwable (not just Exception) so a third-party custom KeyAndCertificateFactory that throws
            // AbstractMethodError/Error still yields a response here rather than propagating (matches the
            // fail-soft LifeCycle.logProxySetup path).
            return unexpectedFailure(request, throwable);
        }
    }

    private HttpResponse handleServiceChaosPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return serviceChaosError(request, "request body is required with a 'host' field (and a 'chaos' object), or 'clear':true to clear all");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            boolean clearAll = node.path("clear").asBoolean(false);
            String host = node.path("host").asText(null);
            org.mockserver.mock.action.http.ServiceChaosRegistry registry = org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance();
            // 'clear' (clear all) and 'host' (single-host operation) are mutually exclusive
            if (clearAll && !isBlank(host)) {
                return serviceChaosError(request, "cannot specify both 'clear' and 'host'");
            }
            // clear all service-scoped chaos
            if (clearAll) {
                registry.reset();
                logServiceChaos(request, "cleared all service-scoped chaos", null);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "cleared");
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            if (isBlank(host)) {
                return serviceChaosError(request, "'host' field is required");
            }
            // remove the host's chaos when requested or when no chaos object is supplied
            if (node.path("remove").asBoolean(false) || !node.hasNonNull("chaos")) {
                registry.remove(host);
                logServiceChaos(request, "removed service-scoped chaos for host:{}", host);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "removed");
                result.put("host", host);
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            // optional time-to-live (auto-revert): the registration auto-expires after this many ms
            long ttlMillis = 0L;
            if (node.hasNonNull("ttlMillis")) {
                ttlMillis = node.path("ttlMillis").asLong(0L);
                if (ttlMillis < 1) {
                    return serviceChaosError(request, "'ttlMillis' must be >= 1 when supplied");
                }
            }
            // register/replace — deserialize through the DTO so range validation runs
            org.mockserver.serialization.model.HttpChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.HttpChaosProfileDTO.class);
            org.mockserver.model.HttpChaosProfile profile = dto.buildObject();
            registry.put(host, profile, ttlMillis);
            logServiceChaos(request, ttlMillis > 0
                ? "registered service-scoped chaos (ttl " + ttlMillis + "ms) for host:{}"
                : "registered service-scoped chaos for host:{}", host);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "registered");
            result.put("host", host);
            if (ttlMillis > 0) {
                result.put("ttlMillis", ttlMillis);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            // thrown by HttpChaosProfile validation (e.g. errorStatus out of range)
            return failedJson(request, "invalid chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid service chaos request", e);
        }
    }

    private HttpResponse handleServiceChaosPatch(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return serviceChaosError(request, "request body is required with 'host' and 'chaos' fields");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            String host = node.path("host").asText(null);
            if (isBlank(host)) {
                return serviceChaosError(request, "'host' field is required");
            }
            if (!node.hasNonNull("chaos")) {
                return serviceChaosError(request, "'chaos' field is required with at least one field to patch");
            }
            org.mockserver.serialization.model.HttpChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.HttpChaosProfileDTO.class);
            org.mockserver.model.HttpChaosProfile partial = dto.buildObject();
            org.mockserver.mock.action.http.ServiceChaosRegistry registry = org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance();
            org.mockserver.model.HttpChaosProfile updated = registry.patch(host, partial);
            logServiceChaos(request, "patched service-scoped chaos for host:{}", host);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "patched");
            result.put("host", host);
            if (updated != null) {
                result.set("chaos", objectMapper.valueToTree(new org.mockserver.serialization.model.HttpChaosProfileDTO(updated)));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid service chaos request", e);
        }
    }

    /**
     * Add CORS headers to a dashboard-facing control-plane response without requiring
     * {@code enableCORSForAPI}, for the origins {@code controlPlaneCorsAllowOrigin} allows (by
     * default a loopback origin, or a same-host origin on a rebinding-safe host). {@code CORSHeaders.addControlPlaneCORSHeaders} is
     * idempotent ({@code setHeaderIfNotAlreadyExists}), so it composes safely with the CORS that
     * {@code ResponseWriter} also applies.
     */
    private HttpResponse withDashboardCORS(HttpRequest request, HttpResponse response) {
        corsHeaders.addControlPlaneCORSHeaders(request, response);
        return response;
    }

    private HttpResponse handleServiceChaosGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.ServiceChaosRegistry registry = org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ObjectNode services = result.putObject("services");
            registry.entries().forEach((host, profile) ->
                services.set(host, objectMapper.valueToTree(new org.mockserver.serialization.model.HttpChaosProfileDTO(profile))));
            // remaining time-to-live (ms) for any TTL-bearing registration, so an operator/orchestrator can see the countdown
            java.util.Map<String, Long> ttlRemaining = registry.ttlRemainingMillis();
            if (!ttlRemaining.isEmpty()) {
                com.fasterxml.jackson.databind.node.ObjectNode ttlNode = result.putObject("ttlRemainingMillis");
                ttlRemaining.forEach((h, ms) -> ttlNode.put(h, ms.longValue()));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private void logServiceChaos(HttpRequest request, String messageFormat, String host) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            LogEntry entry = new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                .setLogLevel(Level.INFO)
                .setHttpRequest(request)
                .setMessageFormat(messageFormat);
            if (host != null) {
                entry.setArguments(host);
            }
            mockServerLogger.logEvent(entry);
        }
    }

    private HttpResponse serviceChaosError(HttpRequest request, String message) {
        return invalidJson(request, "invalid service chaos request", message);
    }

    // --- Chaos Experiment endpoint helpers ---

    private HttpResponse handleChaosExperimentPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return chaosExperimentError(request, "request body is required with an experiment definition");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentDefinition definition =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentDefinition.fromJson(node);
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator orchestrator =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance();
            String error = orchestrator.start(definition);
            if (error != null) {
                return chaosExperimentError(request, error);
            }
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("started chaos experiment:{}")
                        .setArguments(definition.name)
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "started");
            result.put("name", definition.name);
            result.put("stages", definition.stages.size());
            result.put("loop", definition.loop);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid experiment definition", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid chaos experiment request", e);
        }
    }

    /**
     * Handle {@code PUT /mockserver/verifySLO}: parse the body into an
     * {@link org.mockserver.slo.SloCriteria}, evaluate it against the recorded
     * samples, and respond with the {@link org.mockserver.slo.SloVerdict} JSON.
     *
     * <p>Status mapping: {@code 200 OK} for a PASS or INCONCLUSIVE verdict,
     * {@code 406 NOT_ACCEPTABLE} for a FAIL verdict (so a CI gate can assert on
     * the status code alone), {@code 400 BAD_REQUEST} for a malformed body, and
     * {@code 403 FORBIDDEN} when SLO tracking is disabled. The body is always JSON.
     *
     * <p>The disabled case is deliberately NOT 400: 400 told the caller its criteria
     * were malformed when the criteria were fine and only the feature flag was off,
     * and every client library had to paper over it with a combined
     * "invalid criteria (or SLO tracking disabled)" message. 403 matches
     * {@code PUT /mockserver/loadScenario/start}, which is the same situation, and the
     * feature-disabled exception the clients already model.
     */
    private HttpResponse handleVerifySlo(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            if (!configuration.sloTrackingEnabled()) {
                return jsonError(request, RequestErrors.featureDisabled("SLO tracking is not enabled", "sloTrackingEnabled", "false"));
            }
            org.mockserver.slo.SloCriteria criteria = getSloCriteriaSerializer().deserialize(request.getBodyAsJsonOrXmlString());
            org.mockserver.slo.SloVerdict verdict = new org.mockserver.slo.SloEvaluator().evaluate(criteria);
            int statusCode = verdict.getResult() == org.mockserver.slo.SloVerdict.Result.FAIL
                ? NOT_ACCEPTABLE.code()
                : OK.code();
            return response().withStatusCode(statusCode)
                .withBody(getSloCriteriaSerializer().serialize(verdict), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid SLO criteria", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid SLO verification request", e);
        }
    }

    private HttpResponse sloError(HttpRequest request, String message) {
        return invalidJson(request, "invalid SLO verification request", message);
    }

    private HttpResponse handleChaosExperimentGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator orchestrator =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance();
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentStatus status = orchestrator.getStatus();
            if (status == null) {
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "none");
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(status.toJson()), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleChaosExperimentHistoryGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator orchestrator =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance();
            java.util.List<org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentHistoryEntry> entries =
                orchestrator.getHistory(org.mockserver.mock.action.http.ChaosExperimentOrchestrator.MAX_HISTORY);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("count", entries.size());
            com.fasterxml.jackson.databind.node.ArrayNode historyArray = result.putArray("history");
            for (org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentHistoryEntry entry : entries) {
                historyArray.add(entry.toJson());
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleChaosExperimentDelete(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator orchestrator =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance();
            orchestrator.stop();
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setMessageFormat("stopped chaos experiment")
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "stopped");
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse chaosExperimentError(HttpRequest request, String message) {
        return invalidJson(request, "invalid chaos experiment request", message);
    }

    // --- Load Scenario endpoint helpers ---

    /**
     * Handle {@code PUT /mockserver/loadScenario}: deserialize the body into a
     * {@link org.mockserver.load.LoadScenario} and <em>load</em> (register) it into the registry under
     * its {@code name}. Loading does NOT run the scenario — it is staged in the {@code LOADED} state,
     * ready to be triggered by {@code PUT /mockserver/loadScenario/start}. Loading is allowed even when
     * {@code loadGenerationEnabled} is false (no traffic is generated). Returns 200 with
     * {@code {status:"loaded", name, state:"LOADED"}} on success, or 400 with {@code {error}} when the
     * scenario is invalid or exceeds a configured cap.
     */
    private HttpResponse handleLoadScenarioPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return loadScenarioError(request, "request body is required with a load scenario definition");
            }
            org.mockserver.load.LoadScenario scenario = getLoadScenarioSerializer().deserialize(body);
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.setConfiguration(configuration);
            // Validate the definition (name, steps, profile, caps) before registering so a bad scenario
            // fails at load time, not at trigger time.
            String error = orchestrator.validate(scenario);
            if (error != null) {
                return loadScenarioError(request, error);
            }
            // Store the normalised definition (re-serialised so the registry round-trips the exact
            // author shape, including startDelayMillis) keyed by name; loading the same name replaces.
            com.fasterxml.jackson.databind.JsonNode definition =
                objectMapper.readTree(getLoadScenarioSerializer().serialize(scenario));
            loadScenarioRegistry.load(scenario.getName(), definition);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("loaded load scenario:{}")
                        .setArguments(scenario.getName())
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "loaded");
            result.put("name", scenario.getName());
            result.put("state", loadScenarioStateFor(scenario.getName()).name());
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid load scenario definition", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /**
     * Handle {@code PUT /mockserver/loadScenario/generateFromOpenAPI}: seed an editable
     * {@link org.mockserver.load.LoadScenario} from an OpenAPI spec and <em>load</em> (register) it in
     * the {@code LOADED} state — exactly like {@code PUT /mockserver/loadScenario}, this generates no
     * traffic and is allowed even when {@code loadGenerationEnabled} is false. The generated scenario is
     * returned in the response so a client/UI can show and edit it before triggering a run.
     *
     * <p>Body (JSON): {@code { "name": "...", "specUrlOrPayload": <inline spec|url|file>,
     * "target": { "host":..., "port":..., "scheme":... } (optional),
     * "profile": <LoadProfile> (optional) }}. One step is generated per OpenAPI operation. Returns
     * {@code 200 { status:"loaded", name, state:"LOADED", scenario:<generated LoadScenario> }} on
     * success, or {@code 400 { error }} when the spec is missing/unparseable or the generated scenario
     * fails validation.
     */
    private HttpResponse handleLoadScenarioGenerateFromOpenAPI(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return openApiLoadScenarioError(objectMapper, "request body is required with a name and OpenAPI specUrlOrPayload");
            }
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(body);
            String name = root.path("name").isMissingNode() ? null : root.path("name").asText(null);
            if (isBlank(name)) {
                return openApiLoadScenarioError(objectMapper, "'name' is required");
            }
            String specUrlOrPayload = readOpenApiSpec(root);
            if (isBlank(specUrlOrPayload)) {
                return openApiLoadScenarioError(objectMapper, "'specUrlOrPayload' is required (inline OpenAPI spec, URL or file)");
            }
            org.mockserver.load.LoadScenarioFromOpenAPI.Target target = readGenerateTarget(root);
            org.mockserver.load.LoadProfile profile = null;
            if (root.has("profile") && !root.get("profile").isNull()) {
                // Deserialize via the DTO so the profile parses identically to PUT /loadScenario.
                org.mockserver.serialization.model.LoadProfileDTO profileDTO =
                    objectMapper.treeToValue(root.get("profile"), org.mockserver.serialization.model.LoadProfileDTO.class);
                profile = profileDTO != null ? profileDTO.buildObject() : null;
            }

            org.mockserver.load.LoadScenario scenario;
            try {
                scenario = org.mockserver.load.LoadScenarioFromOpenAPI.generate(name, specUrlOrPayload, target, profile, mockServerLogger, configuration);
            } catch (IllegalArgumentException e) {
                return openApiLoadScenarioError(objectMapper, "failed to generate load scenario from OpenAPI: " + e.getMessage());
            }

            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.setConfiguration(configuration);
            String error = orchestrator.validate(scenario);
            if (error != null) {
                return openApiLoadScenarioError(objectMapper, error);
            }
            // Round-trip through the serializer so the registry stores the exact author shape, matching
            // PUT /loadScenario.
            String serializedScenario = getLoadScenarioSerializer().serialize(scenario);
            com.fasterxml.jackson.databind.JsonNode definition = objectMapper.readTree(serializedScenario);
            loadScenarioRegistry.load(scenario.getName(), definition);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("generated and loaded load scenario:{}from OpenAPI with {}steps")
                        .setArguments(scenario.getName(), scenario.getSteps().size())
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "loaded");
            result.put("name", scenario.getName());
            result.put("state", loadScenarioStateFor(scenario.getName()).name());
            result.set("scenario", definition);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return openApiLoadScenarioError(objectMapper, "invalid generate-from-OpenAPI request: " + e.getMessage());
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return openApiLoadScenarioError(objectMapper, "failed to process generate-from-OpenAPI request: " + e.getMessage());
        }
    }

    /**
     * Reads the OpenAPI spec from a generate-from-OpenAPI request body, accepting it identically to the
     * {@code PUT /mockserver/openapi/expectation} surface: a {@code specUrlOrPayload} field holding an
     * inline JSON/YAML string, a URL or a file/classpath reference. When the field is an embedded JSON
     * object (an inline spec sent as JSON rather than a string) it is re-serialised to a payload string.
     */
    private String readOpenApiSpec(com.fasterxml.jackson.databind.JsonNode root) throws Exception {
        com.fasterxml.jackson.databind.JsonNode specNode = root.get("specUrlOrPayload");
        if (specNode == null || specNode.isNull()) {
            return null;
        }
        if (specNode.isObject()) {
            return ObjectMapperFactory.createObjectMapper().writeValueAsString(specNode);
        }
        return specNode.asText(null);
    }

    /** Reads the optional {@code target} object ({@code host}/{@code port}/{@code scheme}) from a generate request. */
    private org.mockserver.load.LoadScenarioFromOpenAPI.Target readGenerateTarget(com.fasterxml.jackson.databind.JsonNode root) {
        com.fasterxml.jackson.databind.JsonNode targetNode = root.get("target");
        if (targetNode == null || targetNode.isNull() || !targetNode.isObject()) {
            return null;
        }
        String host = targetNode.hasNonNull("host") ? targetNode.get("host").asText() : null;
        Integer port = targetNode.hasNonNull("port") ? targetNode.get("port").asInt() : null;
        String scheme = targetNode.hasNonNull("scheme") ? targetNode.get("scheme").asText() : null;
        return new org.mockserver.load.LoadScenarioFromOpenAPI.Target(host, port, scheme);
    }

    /**
     * Handle {@code PUT /mockserver/loadScenario/generateFromRecording}: seed an editable
     * {@link org.mockserver.load.LoadScenario} from traffic previously recorded by the proxy (the
     * {@code RECEIVED_REQUEST} entries held by the event log) and <em>load</em> (register) it in the
     * {@code LOADED} state — exactly like {@code PUT /mockserver/loadScenario}, this generates no traffic
     * and is allowed even when {@code loadGenerationEnabled} is false. The generated scenario is returned
     * so a client/UI can show and edit it before triggering a run.
     *
     * <p>Body (JSON): {@code { "name": "...", "mode": "VERBATIM"|"TEMPLATIZED" (default VERBATIM),
     * "requestFilter": <HttpRequest matcher> (optional — selects which recorded requests to include),
     * "maxSteps": <int> (optional, VERBATIM only), "target": { "host":..., "port":..., "scheme":... }
     * (optional, applied to every step), "profile": <LoadProfile> (optional) }}. Returns
     * {@code 200 { status:"loaded", name, state:"LOADED", scenario:<generated LoadScenario> }} on
     * success, or {@code 400 { error }} when the name is missing or there are no recorded requests to
     * convert.
     */
    private HttpResponse handleLoadScenarioGenerateFromRecording(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return loadScenarioError(request, "request body is required with a name");
            }
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(body);
            String name = root.path("name").isMissingNode() ? null : root.path("name").asText(null);
            if (isBlank(name)) {
                return loadScenarioError(request, "'name' is required");
            }

            org.mockserver.load.LoadScenarioFromRecording.Mode mode = org.mockserver.load.LoadScenarioFromRecording.Mode.VERBATIM;
            if (root.hasNonNull("mode")) {
                String modeText = root.get("mode").asText();
                try {
                    mode = org.mockserver.load.LoadScenarioFromRecording.Mode.valueOf(modeText.trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    return loadScenarioError(request, "invalid 'mode' (expected VERBATIM or TEMPLATIZED): " + modeText);
                }
            }
            Integer maxSteps = root.hasNonNull("maxSteps") ? root.get("maxSteps").asInt() : null;
            org.mockserver.load.LoadScenarioFromRecording.Target target = readRecordingTarget(root);
            org.mockserver.load.LoadProfile profile = null;
            if (root.has("profile") && !root.get("profile").isNull()) {
                org.mockserver.serialization.model.LoadProfileDTO profileDTO =
                    objectMapper.treeToValue(root.get("profile"), org.mockserver.serialization.model.LoadProfileDTO.class);
                profile = profileDTO != null ? profileDTO.buildObject() : null;
            }

            // Optional requestFilter narrows which recorded requests are converted; absent = all recorded.
            org.mockserver.model.RequestDefinition requestFilter = null;
            if (root.has("requestFilter") && !root.get("requestFilter").isNull()) {
                requestFilter = getHttpRequestSerializer().deserialize(objectMapper.writeValueAsString(root.get("requestFilter")));
            }

            // Pull the recorded (RECEIVED_REQUEST) requests from the event log, reusing the same
            // retrieval the recorded-requests control plane uses. retrieveRequests resolves on the event
            // log's disruptor thread, so block on the future to obtain the list synchronously here.
            java.util.concurrent.CompletableFuture<java.util.List<org.mockserver.model.RequestDefinition>> recordedFuture =
                new java.util.concurrent.CompletableFuture<>();
            mockServerLog.retrieveRequests(requestFilter, recordedFuture::complete);
            java.util.List<org.mockserver.model.RequestDefinition> recordedRequests =
                recordedFuture.get(configuration.maxFutureTimeoutInMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);

            org.mockserver.load.LoadScenario scenario;
            try {
                scenario = org.mockserver.load.LoadScenarioFromRecording.generate(name, recordedRequests, mode, maxSteps, target, profile);
            } catch (org.mockserver.load.LoadScenarioFromRecording.NoRecordedTrafficException e) {
                // 409, not 400: the body is well-formed and parsed - there is simply nothing recorded
                // yet. 400 told the caller its request was malformed and gave it no way to tell that
                // apart from "record some traffic first".
                return jsonError(request, RequestErrors.fromException(ErrorKind.CONFLICT, "the load scenario could not be generated from the recording", e));
            } catch (IllegalArgumentException e) {
                return failedJson(request, "invalid load scenario request", e);
            }

            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.setConfiguration(configuration);
            String error = orchestrator.validate(scenario);
            if (error != null) {
                return loadScenarioError(request, error);
            }
            String serializedScenario = getLoadScenarioSerializer().serialize(scenario);
            com.fasterxml.jackson.databind.JsonNode definition = objectMapper.readTree(serializedScenario);
            loadScenarioRegistry.load(scenario.getName(), definition);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("generated and loaded load scenario:{}from recorded traffic with {}steps")
                        .setArguments(scenario.getName(), scenario.getSteps().size())
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "loaded");
            result.put("name", scenario.getName());
            result.put("state", loadScenarioStateFor(scenario.getName()).name());
            result.set("scenario", definition);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid generate-from-recording request", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /** Reads the optional {@code target} object ({@code host}/{@code port}/{@code scheme}) from a generate-from-recording request. */
    private org.mockserver.load.LoadScenarioFromRecording.Target readRecordingTarget(com.fasterxml.jackson.databind.JsonNode root) {
        com.fasterxml.jackson.databind.JsonNode targetNode = root.get("target");
        if (targetNode == null || targetNode.isNull() || !targetNode.isObject()) {
            return null;
        }
        String host = targetNode.hasNonNull("host") ? targetNode.get("host").asText() : null;
        Integer port = targetNode.hasNonNull("port") ? targetNode.get("port").asInt() : null;
        String scheme = targetNode.hasNonNull("scheme") ? targetNode.get("scheme").asText() : null;
        return new org.mockserver.load.LoadScenarioFromRecording.Target(host, port, scheme);
    }

    /**
     * Handle {@code GET /mockserver/loadScenario}: list ALL registered scenarios, each with its
     * lifecycle {@code state}, {@code startDelayMillis}, full {@code definition} and — when active or
     * recently run — the live status fields.
     */
    private HttpResponse handleLoadScenarioGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode scenarios = result.putArray("scenarios");
            for (String name : loadScenarioRegistry.list()) {
                scenarios.add(loadScenarioNode(objectMapper, name));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /** Handle {@code GET /mockserver/loadScenario/{name}}: one scenario (definition + state + status), 404 if absent. */
    private HttpResponse handleLoadScenarioGetOne(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            if (!loadScenarioRegistry.contains(name)) {
                return jsonError(request, RequestErrors.notFound("no load scenario is registered with this name", "path", name, "list the registered scenarios with GET /mockserver/loadScenario"));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    loadScenarioNode(objectMapper, name)), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /**
     * Handle {@code GET /mockserver/loadScenario/{name}/report}: an end-of-run summary report derived
     * from the run's status snapshot (live snapshot for a running run, retained terminal snapshot for a
     * finished one). Returns JSON by default; {@code ?format=junit} returns a JUnit-XML {@code testsuite}
     * with {@code application/xml}. {@code 404} when the scenario is unknown / never ran. Read-only.
     */
    private HttpResponse handleLoadScenarioReport(HttpRequest request, String name, String format) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.LoadScenarioOrchestrator.LoadScenarioStatus status =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().statusFor(name);
            if (status == null) {
                return jsonError(request, RequestErrors.notFound("this load scenario has not been run", "path", name, "start it with PUT /mockserver/loadScenario/start, then ask for its report"));
            }
            if (format != null && format.equalsIgnoreCase("junit")) {
                return response().withStatusCode(OK.code())
                    .withBody(org.mockserver.load.LoadScenarioReport.toJUnitXml(status), MediaType.create("application", "xml"));
            }
            return response().withStatusCode(OK.code())
                .withBody(org.mockserver.load.LoadScenarioReport.toJson(status), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /** Handle {@code DELETE /mockserver/loadScenario/{name}}: remove from the registry (stop it if running). */
    private HttpResponse handleLoadScenarioDeleteOne(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.stop(name);
            orchestrator.evictTerminalSeries(name);
            boolean removed = loadScenarioRegistry.delete(name);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", removed ? "deleted" : "absent");
            result.put("name", name);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /** Handle {@code DELETE /mockserver/loadScenario}: clear the whole registry (stop all running). */
    private HttpResponse handleLoadScenarioDeleteAll(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.stopAll();
            for (String name : loadScenarioRegistry.list()) {
                orchestrator.evictTerminalSeries(name);
            }
            loadScenarioRegistry.clear();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "cleared");
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /**
     * Handle {@code PUT /mockserver/loadScenario/start}: trigger one or more registered scenarios to
     * run. Body is {@code {"names":["a","b"]}} or {@code {"name":"a"}}. Requires
     * {@code loadGenerationEnabled} (else 403); 404 if a name is not registered; 400 if it would exceed
     * the concurrent-scenario cap. Each scenario honours its own {@code startDelayMillis}.
     */
    private HttpResponse handleLoadScenarioStart(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            if (!configuration.loadGenerationEnabled()) {
                return jsonError(request, RequestErrors.featureDisabled("load generation is not enabled", "loadGenerationEnabled", "false"));
            }
            java.util.List<String> names = parseLoadScenarioNames(objectMapper, request.getBodyAsJsonOrXmlString(), false);
            if (names.isEmpty()) {
                return loadScenarioError(request, "request body must specify 'name' or 'names' of registered scenario(s) to start");
            }
            // Validate all names are registered before starting any (all-or-nothing on the unknown-name
            // check, so a typo does not partially start a batch).
            for (String name : names) {
                if (!loadScenarioRegistry.contains(name)) {
                    return jsonError(request, RequestErrors.notFound("no load scenario is registered with this name", "$.name", name, "list the registered scenarios with GET /mockserver/loadScenario"));
                }
            }
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.setConfiguration(configuration);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode started = result.putArray("started");
            for (String name : names) {
                org.mockserver.load.LoadScenario scenario =
                    getLoadScenarioSerializer().deserialize(loadScenarioRegistry.get(name).get().toString());
                String error = orchestrator.start(scenario, null);
                if (error != null) {
                    return loadScenarioError(request, error);
                }
                com.fasterxml.jackson.databind.node.ObjectNode entry = started.addObject();
                entry.put("name", name);
                entry.put("state", loadScenarioStateFor(name).name());
            }
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("started load scenario(s):{}")
                        .setArguments(names)
                );
            }
            result.put("status", "started");
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid load scenario start request", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /**
     * Handle {@code PUT /mockserver/loadScenario/stop}: stop one or more running scenarios. Body is
     * {@code {"names":[...]}}, {@code {"all":true}}, or an empty body (stop all running). Stopped
     * scenarios stay registered (state {@code STOPPED}) and can be re-started.
     */
    private HttpResponse handleLoadScenarioStop(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            String body = request.getBodyAsJsonOrXmlString();
            java.util.List<String> names = parseLoadScenarioNames(objectMapper, body, true);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode stopped = result.putArray("stopped");
            if (names == null) {
                // 'all' or empty body: stop every running scenario.
                for (String name : loadScenarioRegistry.list()) {
                    if (orchestrator.isActive(name)) {
                        orchestrator.stop(name);
                        com.fasterxml.jackson.databind.node.ObjectNode entry = stopped.addObject();
                        entry.put("name", name);
                        entry.put("state", loadScenarioStateFor(name).name());
                    }
                }
            } else {
                for (String name : names) {
                    orchestrator.stop(name);
                    com.fasterxml.jackson.databind.node.ObjectNode entry = stopped.addObject();
                    entry.put("name", name);
                    entry.put("state", loadScenarioStateFor(name).name());
                }
            }
            result.put("status", "stopped");
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid load scenario stop request", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid load scenario request", e);
        }
    }

    /**
     * Parse the {@code names}/{@code name}/{@code all} body of a start/stop request. When
     * {@code allowAll} and the body is empty or {@code {"all":true}}, returns {@code null} to signal
     * "all". Otherwise returns the list of names (possibly empty).
     */
    private java.util.List<String> parseLoadScenarioNames(com.fasterxml.jackson.databind.ObjectMapper objectMapper, String body, boolean allowAll) throws Exception {
        if (isBlank(body)) {
            return allowAll ? null : new java.util.ArrayList<>();
        }
        com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
        if (allowAll && node.has("all") && node.get("all").asBoolean(false)) {
            return null;
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        if (node.has("names") && node.get("names").isArray()) {
            node.get("names").forEach(n -> {
                if (n != null && n.isTextual() && !n.asText().isBlank()) {
                    names.add(n.asText());
                }
            });
        } else if (node.has("name") && node.get("name").isTextual()) {
            names.add(node.get("name").asText());
        }
        if (allowAll && names.isEmpty()) {
            return null;
        }
        return names;
    }

    /**
     * Build the JSON node for a single registered scenario: name, lifecycle state, startDelayMillis,
     * the full definition, and the live/terminal status fields when present.
     */
    private com.fasterxml.jackson.databind.node.ObjectNode loadScenarioNode(com.fasterxml.jackson.databind.ObjectMapper objectMapper, String name) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode node = objectMapper.createObjectNode();
        node.put("name", name);
        node.put("state", loadScenarioStateFor(name).name());
        com.fasterxml.jackson.databind.JsonNode definition = loadScenarioRegistry.get(name)
            .<com.fasterxml.jackson.databind.JsonNode>map(d -> d).orElse(null);
        long startDelayMillis = definition != null && definition.has("startDelayMillis")
            ? definition.get("startDelayMillis").asLong(0) : 0;
        node.put("startDelayMillis", startDelayMillis);
        if (definition != null) {
            node.set("definition", definition);
        }
        org.mockserver.mock.action.http.LoadScenarioOrchestrator.LoadScenarioStatus status =
            org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().statusFor(name);
        if (status != null) {
            node.put("elapsedMillis", status.elapsedMillis);
            node.put("currentVus", status.currentVus);
            if (status.stageIndex >= 0) {
                node.put("stageIndex", status.stageIndex);
            }
            if (status.stageType != null) {
                node.put("stageType", status.stageType);
                node.put("currentTarget", status.currentTarget);
            }
            node.put("requestsSent", status.requestsSent);
            node.put("succeeded", status.succeeded);
            node.put("failed", status.failed);
            node.put("p50Millis", status.p50Millis);
            node.put("p95Millis", status.p95Millis);
            node.put("p99Millis", status.p99Millis);
            node.put("p999Millis", status.p999Millis);
            node.put("droppedIterations", status.droppedIterations);
            if (status.verdict != null) {
                node.put("verdict", status.verdict);
            }
            if (status.abortedByThreshold) {
                node.put("abortedByThreshold", true);
            }
            if (status.thresholdResults != null && !status.thresholdResults.isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode thresholdResultsNode = node.putArray("thresholdResults");
                for (org.mockserver.mock.action.http.LoadScenarioOrchestrator.ThresholdResult result : status.thresholdResults) {
                    com.fasterxml.jackson.databind.node.ObjectNode resultNode = thresholdResultsNode.addObject();
                    if (result.metric != null) {
                        resultNode.put("metric", result.metric);
                    }
                    if (result.comparator != null) {
                        resultNode.put("comparator", result.comparator);
                    }
                    resultNode.put("threshold", result.threshold);
                    resultNode.put("observed", result.observed);
                    resultNode.put("satisfied", result.satisfied);
                }
            }
            if (status.checkResults != null && !status.checkResults.isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode checkResultsNode = node.putArray("checkResults");
                for (org.mockserver.mock.action.http.LoadScenarioOrchestrator.CheckResult result : status.checkResults) {
                    com.fasterxml.jackson.databind.node.ObjectNode resultNode = checkResultsNode.addObject();
                    if (result.step != null) {
                        resultNode.put("step", result.step);
                    }
                    if (result.source != null) {
                        resultNode.put("source", result.source);
                    }
                    if (result.detail != null && !result.detail.isEmpty()) {
                        resultNode.put("detail", result.detail);
                    }
                    if (result.comparator != null) {
                        resultNode.put("comparator", result.comparator);
                    }
                    if (result.value != null) {
                        resultNode.put("value", result.value);
                    }
                    resultNode.put("passed", result.passed);
                    resultNode.put("failed", result.failed);
                }
            }
            node.put("runId", status.runId);
            node.put("startedAt", status.startedAtEpochMillis);
            if (status.endedAtEpochMillis != null) {
                node.put("endedAt", status.endedAtEpochMillis);
            }
            if (status.labels != null && !status.labels.isEmpty()) {
                com.fasterxml.jackson.databind.node.ObjectNode labelsNode = node.putObject("labels");
                status.labels.forEach(labelsNode::put);
            }
        }
        return node;
    }

    /**
     * Resolve the lifecycle state of a registered scenario: the live run's state when active or its
     * retained terminal state when recently run, else {@code LOADED} (registered, idle).
     */
    private org.mockserver.load.LoadScenarioState loadScenarioStateFor(String name) {
        org.mockserver.mock.action.http.LoadScenarioOrchestrator.LoadScenarioStatus status =
            org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().statusFor(name);
        return status != null ? status.state : org.mockserver.load.LoadScenarioState.LOADED;
    }

    /**
     * If {@code request} is the given {@code method} on a path {@code /mockserver/loadScenario/{name}}
     * (with or without the prefix) where {name} is a single non-reserved segment, returns the decoded
     * {name}; otherwise {@code null}. {@code start} and {@code stop} are reserved sub-paths and never
     * matched as a name.
     */
    private String loadScenarioName(HttpRequest request, String method) {
        if (!request.getMethod().getValue().equals(method)) {
            return null;
        }
        String prefix = "/loadScenario/";
        String path = request.getPath().getValue();
        String rest = null;
        if (path.startsWith(PATH_PREFIX + prefix)) {
            rest = path.substring((PATH_PREFIX + prefix).length());
        } else if (path.startsWith(prefix)) {
            rest = path.substring(prefix.length());
        }
        if (rest == null || rest.isEmpty() || rest.contains("/")) {
            return null;
        }
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(rest, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            decoded = rest;
        }
        if ("start".equals(decoded) || "stop".equals(decoded)) {
            return null;
        }
        return decoded;
    }

    /**
     * If {@code request} is a {@code GET} on {@code /mockserver/loadScenario/{name}/report} (with or
     * without the prefix) where {name} is a single non-reserved segment, returns the decoded {name};
     * otherwise {@code null}. {@code start}/{@code stop} are reserved and never matched as a name.
     */
    private String loadScenarioReportName(HttpRequest request) {
        if (!request.getMethod().getValue().equals("GET")) {
            return null;
        }
        String prefix = "/loadScenario/";
        String suffix = "/report";
        String path = request.getPath().getValue();
        String rest = null;
        if (path.startsWith(PATH_PREFIX + prefix)) {
            rest = path.substring((PATH_PREFIX + prefix).length());
        } else if (path.startsWith(prefix)) {
            rest = path.substring(prefix.length());
        }
        if (rest == null || !rest.endsWith(suffix)) {
            return null;
        }
        String namePart = rest.substring(0, rest.length() - suffix.length());
        if (namePart.isEmpty() || namePart.contains("/")) {
            return null;
        }
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(namePart, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            decoded = namePart;
        }
        if ("start".equals(decoded) || "stop".equals(decoded)) {
            return null;
        }
        return decoded;
    }

    /**
     * Preload load scenario definitions from {@code loadScenarioInitializationJsonPath} into the
     * registry (LOADED state) at startup. Mirrors the expectation initialization-from-file mechanism.
     * Fail-soft: a malformed file logs a WARN and is skipped rather than aborting startup.
     */
    private void preloadLoadScenarios() {
        String path = configuration.loadScenarioInitializationJsonPath();
        if (isBlank(path)) {
            return;
        }
        try {
            String json = org.mockserver.file.FileReader.readFileFromClassPathOrPath(path);
            if (isBlank(json)) {
                return;
            }
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(json);
            java.util.List<com.fasterxml.jackson.databind.JsonNode> definitions = new java.util.ArrayList<>();
            if (root.isArray()) {
                root.forEach(definitions::add);
            } else if (root.isObject()) {
                definitions.add(root);
            }
            org.mockserver.serialization.LoadScenarioSerializer serializer = getLoadScenarioSerializer();
            org.mockserver.mock.action.http.LoadScenarioOrchestrator orchestrator =
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance();
            orchestrator.setConfiguration(configuration);
            int loaded = 0;
            for (com.fasterxml.jackson.databind.JsonNode def : definitions) {
                try {
                    org.mockserver.load.LoadScenario scenario = serializer.deserialize(def.toString());
                    String error = orchestrator.validate(scenario);
                    if (error != null) {
                        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                            mockServerLogger.logEvent(new LogEntry()
                                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION).setLogLevel(Level.WARN)
                                .setMessageFormat("skipping invalid preloaded load scenario '" + scenario.getName() + "': " + error));
                        }
                        continue;
                    }
                    com.fasterxml.jackson.databind.JsonNode normalised = objectMapper.readTree(serializer.serialize(scenario));
                    loadScenarioRegistry.load(scenario.getName(), normalised);
                    loaded++;
                } catch (Exception inner) {
                    if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                        mockServerLogger.logEvent(new LogEntry()
                            .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION).setLogLevel(Level.WARN)
                            .setMessageFormat("exception while preloading a load scenario, skipping it")
                            .setThrowable(inner));
                    }
                }
            }
            if (loaded > 0 && mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION).setLogLevel(Level.INFO)
                    .setMessageFormat("preloaded " + loaded + " load scenario(s) from:{}")
                    .setArguments(path));
            }
        } catch (Throwable throwable) {
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION).setLogLevel(Level.WARN)
                    .setMessageFormat("exception while preloading load scenarios, ignoring file:{}")
                    .setArguments(path).setThrowable(throwable));
            }
        }
    }

    private HttpResponse loadScenarioError(HttpRequest request, String message) {
        return invalidJson(request, "invalid load scenario request", message);
    }

    private HttpResponse openApiLoadScenarioError(com.fasterxml.jackson.databind.ObjectMapper objectMapper, String message) {
        try {
            return response().withStatusCode(BAD_REQUEST.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(
                    objectMapper.createObjectNode().put("error", message)), MediaType.JSON_UTF_8);
        } catch (Exception jsonError) {
            return unexpectedFailure(null, jsonError);
        }
    }

    // --- ADV3: saved chaos profile library endpoints ---

    /**
     * If {@code request} is the given {@code method} on a path that is
     * {@code prefix}{name} (with or without the {@code /mockserver} prefix),
     * returns the URL-decoded {name} segment; otherwise returns {@code null}.
     * Returns {@code null} for an empty or multi-segment trailing path so that a
     * bare {@code .../profiles} (no name) does not match a {name} route.
     */
    private String chaosProfileName(HttpRequest request, String method, String prefix) {
        if (!request.getMethod().getValue().equals(method)) {
            return null;
        }
        String path = request.getPath().getValue();
        String rest = null;
        if (path.startsWith(PATH_PREFIX + prefix)) {
            rest = path.substring((PATH_PREFIX + prefix).length());
        } else if (path.startsWith(prefix)) {
            rest = path.substring(prefix.length());
        }
        if (rest == null || rest.isEmpty() || rest.contains("/")) {
            return null;
        }
        try {
            return java.net.URLDecoder.decode(rest, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return rest;
        }
    }

    private HttpResponse handleChaosProfileSave(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return chaosExperimentError(request, "request body is required with a chaos profile (experiment) definition");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            // Validate it parses as an experiment definition before saving so a malformed
            // profile fails at save time rather than at apply time.
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentDefinition.fromJson(node);
            chaosProfileLibrary.save(name, node);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("saved chaos profile:{}")
                        .setArguments(name)
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "saved");
            result.put("name", name);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid chaos experiment request", e);
        }
    }

    private HttpResponse handleChaosProfileList(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode names = result.putArray("profiles");
            for (String name : chaosProfileLibrary.list()) {
                names.add(name);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleChaosProfileGet(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            java.util.Optional<com.fasterxml.jackson.databind.node.ObjectNode> profile = chaosProfileLibrary.get(name);
            if (profile.isEmpty()) {
                return jsonError(request, RequestErrors.notFound("no chaos profile is saved with this name", "path", name, "list the saved profiles with GET /mockserver/chaosExperiment/profiles"));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(profile.get()), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid chaos experiment request", e);
        }
    }

    private HttpResponse handleChaosProfileDelete(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            boolean removed = chaosProfileLibrary.delete(name);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", removed ? "deleted" : "absent");
            result.put("name", name);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid chaos experiment request", e);
        }
    }

    private HttpResponse handleChaosProfileApply(HttpRequest request, String name) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            java.util.Optional<com.fasterxml.jackson.databind.node.ObjectNode> profile = chaosProfileLibrary.get(name);
            if (profile.isEmpty()) {
                return jsonError(request, RequestErrors.notFound("no chaos profile is saved with this name", "path", name, "list the saved profiles with GET /mockserver/chaosExperiment/profiles"));
            }
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentDefinition definition =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.ExperimentDefinition.fromJson(profile.get());
            org.mockserver.mock.action.http.ChaosExperimentOrchestrator orchestrator =
                org.mockserver.mock.action.http.ChaosExperimentOrchestrator.getInstance();
            String error = orchestrator.start(definition);
            if (error != null) {
                return chaosExperimentError(request, error);
            }
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("applied saved chaos profile:{}")
                        .setArguments(name)
                );
            }
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "started");
            result.put("name", definition.name);
            result.put("stages", definition.stages.size());
            result.put("loop", definition.loop);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid saved chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid chaos experiment request", e);
        }
    }

    // --- TCP Chaos endpoint helpers ---

    private HttpResponse handleTcpChaosPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return tcpChaosError(request, "request body is required with a 'host' field (and a 'chaos' object), or 'clear':true to clear all");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            boolean clearAll = node.path("clear").asBoolean(false);
            String host = node.path("host").asText(null);
            org.mockserver.mock.action.http.TcpChaosRegistry registry = org.mockserver.mock.action.http.TcpChaosRegistry.getInstance();
            if (clearAll && !isBlank(host)) {
                return tcpChaosError(request, "cannot specify both 'clear' and 'host'");
            }
            if (clearAll) {
                registry.reset();
                logTcpChaos(request, "cleared all TCP-layer chaos", null);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "cleared");
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            if (isBlank(host)) {
                return tcpChaosError(request, "'host' field is required");
            }
            if (node.path("remove").asBoolean(false) || !node.hasNonNull("chaos")) {
                registry.remove(host);
                logTcpChaos(request, "removed TCP-layer chaos for host:{}", host);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "removed");
                result.put("host", host);
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            long ttlMillis = 0L;
            if (node.hasNonNull("ttlMillis")) {
                ttlMillis = node.path("ttlMillis").asLong(0L);
                if (ttlMillis < 1) {
                    return tcpChaosError(request, "'ttlMillis' must be >= 1 when supplied");
                }
            }
            org.mockserver.serialization.model.TcpChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.TcpChaosProfileDTO.class);
            org.mockserver.model.TcpChaosProfile profile = dto.buildObject();
            registry.put(host, profile, ttlMillis);
            logTcpChaos(request, ttlMillis > 0
                ? "registered TCP-layer chaos (ttl " + ttlMillis + "ms) for host:{}"
                : "registered TCP-layer chaos for host:{}", host);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "registered");
            result.put("host", host);
            if (ttlMillis > 0) {
                result.put("ttlMillis", ttlMillis);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid TCP chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid TCP chaos request", e);
        }
    }

    private HttpResponse handleTcpChaosPatch(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return tcpChaosError(request, "request body is required with 'host' and 'chaos' fields");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            String host = node.path("host").asText(null);
            if (isBlank(host)) {
                return tcpChaosError(request, "'host' field is required");
            }
            if (!node.hasNonNull("chaos")) {
                return tcpChaosError(request, "'chaos' field is required with at least one field to patch");
            }
            org.mockserver.serialization.model.TcpChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.TcpChaosProfileDTO.class);
            org.mockserver.model.TcpChaosProfile partial = dto.buildObject();
            org.mockserver.mock.action.http.TcpChaosRegistry registry = org.mockserver.mock.action.http.TcpChaosRegistry.getInstance();
            org.mockserver.model.TcpChaosProfile updated = registry.patch(host, partial);
            logTcpChaos(request, "patched TCP-layer chaos for host:{}", host);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "patched");
            result.put("host", host);
            if (updated != null) {
                result.set("chaos", objectMapper.valueToTree(new org.mockserver.serialization.model.TcpChaosProfileDTO(updated)));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid TCP chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid TCP chaos request", e);
        }
    }

    private HttpResponse handleTcpChaosGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.TcpChaosRegistry registry = org.mockserver.mock.action.http.TcpChaosRegistry.getInstance();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ObjectNode hosts = result.putObject("hosts");
            registry.entries().forEach((host, profile) ->
                hosts.set(host, objectMapper.valueToTree(new org.mockserver.serialization.model.TcpChaosProfileDTO(profile))));
            java.util.Map<String, Long> ttlRemaining = registry.ttlRemainingMillis();
            if (!ttlRemaining.isEmpty()) {
                com.fasterxml.jackson.databind.node.ObjectNode ttlNode = result.putObject("ttlRemainingMillis");
                ttlRemaining.forEach((h, ms) -> ttlNode.put(h, ms.longValue()));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private void logTcpChaos(HttpRequest request, String messageFormat, String host) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            LogEntry entry = new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                .setLogLevel(Level.INFO)
                .setHttpRequest(request)
                .setMessageFormat(messageFormat);
            if (host != null) {
                entry.setArguments(host);
            }
            mockServerLogger.logEvent(entry);
        }
    }

    private HttpResponse tcpChaosError(HttpRequest request, String message) {
        return invalidJson(request, "invalid TCP chaos request", message);
    }

    // --- Preemption / SIGTERM simulation endpoint helpers ---

    private HttpResponse handlePreemptionPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.model.PreemptionRequest preemptionRequest;
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                // an empty body starts a preemption with all defaults (drain = stopDrainMillis, mode = both)
                preemptionRequest = org.mockserver.model.PreemptionRequest.preemptionRequest();
            } else {
                preemptionRequest = RequestErrors.read(objectMapper, body, org.mockserver.model.PreemptionRequest.class, ErrorKind.INVALID_REQUEST, ErrorKind.INVALID_REQUEST, "invalid preemption request");
                if (preemptionRequest == null) {
                    preemptionRequest = org.mockserver.model.PreemptionRequest.preemptionRequest();
                }
            }
            org.mockserver.model.PreemptionRequest effective =
                org.mockserver.mock.action.http.PreemptionSimulator.getInstance().start(configuration, preemptionRequest);
            // No start-time channel orchestration: the cordon state is now authoritative, and an HTTP/2
            // GOAWAY (when the mode includes it) is emitted lazily by HttpRequestHandler on the next
            // request that hits a cordoned connection, so no per-channel registry is required.
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(request)
                    .setMessageFormat("started preemption simulation (mode " + effective.getMode()
                        + ", drain " + effective.getDrainMillis() + "ms"
                        + (effective.getTtlMillis() != null && effective.getTtlMillis() > 0 ? ", ttl " + effective.getTtlMillis() + "ms" : "") + ")"));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(preemptionStatusNode(objectMapper)), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid preemption request", e);
        }
    }

    private HttpResponse handlePreemptionGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(preemptionStatusNode(objectMapper)), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handlePreemptionDelete() {
        // Idempotent uncordon: a 200 whether or not a simulation was active.
        org.mockserver.mock.action.http.PreemptionSimulator.getInstance().uncordon();
        return response().withStatusCode(OK.code())
            .withBody("{\"state\":\"inactive\"}", MediaType.JSON_UTF_8);
    }

    private com.fasterxml.jackson.databind.node.ObjectNode preemptionStatusNode(com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        org.mockserver.mock.action.http.PreemptionSimulator simulator = org.mockserver.mock.action.http.PreemptionSimulator.getInstance();
        com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
        result.put("state", simulator.state());
        result.put("inFlight", simulator.inFlight());
        result.put("drainRemainingMillis", simulator.drainRemainingMillis());
        org.mockserver.model.PreemptionRequest.Mode mode = simulator.getMode();
        if (mode != null) {
            result.put("mode", mode.name());
        }
        return result;
    }

    // --- gRPC Chaos endpoint helpers ---

    private HttpResponse handleGrpcChaosPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return grpcChaosError(request, "request body is required with a 'service' field (and a 'chaos' object), or 'clear':true to clear all");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            boolean clearAll = node.path("clear").asBoolean(false);
            String service = node.has("service") ? node.path("service").asText("") : null;
            org.mockserver.mock.action.http.GrpcChaosRegistry registry = org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance();
            if (clearAll && service != null) {
                return grpcChaosError(request, "cannot specify both 'clear' and 'service'");
            }
            if (clearAll) {
                registry.reset();
                logGrpcChaos(request, "cleared all gRPC chaos", null);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "cleared");
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            if (service == null) {
                return grpcChaosError(request, "'service' field is required");
            }
            if (node.path("remove").asBoolean(false) || !node.hasNonNull("chaos")) {
                registry.remove(service);
                logGrpcChaos(request, "removed gRPC chaos for service:{}", service);
                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("status", "removed");
                result.put("service", service);
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
            long ttlMillis = 0L;
            if (node.hasNonNull("ttlMillis")) {
                ttlMillis = node.path("ttlMillis").asLong(0L);
                if (ttlMillis < 1) {
                    return grpcChaosError(request, "'ttlMillis' must be >= 1 when supplied");
                }
            }
            org.mockserver.serialization.model.GrpcChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.GrpcChaosProfileDTO.class);
            org.mockserver.model.GrpcChaosProfile profile = dto.buildObject();
            registry.put(service, profile, ttlMillis);
            logGrpcChaos(request, ttlMillis > 0
                ? "registered gRPC chaos (ttl " + ttlMillis + "ms) for service:{}"
                : "registered gRPC chaos for service:{}", service);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "registered");
            result.put("service", service);
            if (ttlMillis > 0) {
                result.put("ttlMillis", ttlMillis);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid gRPC chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid gRPC chaos request", e);
        }
    }

    private HttpResponse handleGrpcChaosPatch(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return grpcChaosError(request, "request body is required with 'service' and 'chaos' fields");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            String service = node.has("service") ? node.path("service").asText("") : null;
            if (service == null) {
                return grpcChaosError(request, "'service' field is required");
            }
            if (!node.hasNonNull("chaos")) {
                return grpcChaosError(request, "'chaos' field is required with at least one field to patch");
            }
            org.mockserver.serialization.model.GrpcChaosProfileDTO dto =
                objectMapper.treeToValue(node.get("chaos"), org.mockserver.serialization.model.GrpcChaosProfileDTO.class);
            org.mockserver.model.GrpcChaosProfile partial = dto.buildObject();
            org.mockserver.mock.action.http.GrpcChaosRegistry registry = org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance();
            org.mockserver.model.GrpcChaosProfile updated = registry.patch(service, partial);
            logGrpcChaos(request, "patched gRPC chaos for service:{}", service);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "patched");
            result.put("service", service);
            if (updated != null) {
                result.set("chaos", objectMapper.valueToTree(new org.mockserver.serialization.model.GrpcChaosProfileDTO(updated)));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (IllegalArgumentException e) {
            return failedJson(request, "invalid gRPC chaos profile", e);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid gRPC chaos request", e);
        }
    }

    private HttpResponse handleGrpcChaosGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.action.http.GrpcChaosRegistry registry = org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ObjectNode services = result.putObject("services");
            registry.entries().forEach((service, profile) ->
                services.set(service, objectMapper.valueToTree(new org.mockserver.serialization.model.GrpcChaosProfileDTO(profile))));
            java.util.Map<String, Long> ttlRemaining = registry.ttlRemainingMillis();
            if (!ttlRemaining.isEmpty()) {
                com.fasterxml.jackson.databind.node.ObjectNode ttlNode = result.putObject("ttlRemainingMillis");
                ttlRemaining.forEach((s, ms) -> ttlNode.put(s, ms.longValue()));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private void logGrpcChaos(HttpRequest request, String messageFormat, String service) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            LogEntry entry = new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                .setLogLevel(Level.INFO)
                .setHttpRequest(request)
                .setMessageFormat(messageFormat);
            if (service != null) {
                entry.setArguments(service);
            }
            mockServerLogger.logEvent(entry);
        }
    }

    private HttpResponse grpcChaosError(HttpRequest request, String message) {
        return invalidJson(request, "invalid gRPC chaos request", message);
    }

    // --- Scenario endpoint helpers ---

    /**
     * Extracts the scenario name from a request path.
     * Handles both {@code /mockserver/scenario/{name}} and {@code /scenario/{name}} prefixes.
     * Returns the full remaining path after the prefix (which may include "/trigger" suffix).
     */
    private String extractScenarioPath(HttpRequest request) {
        String path = request.getPath().getValue();
        String prefixFull = PATH_PREFIX + "/scenario/";
        String prefixShort = "/scenario/";
        if (path.startsWith(prefixFull)) {
            return path.substring(prefixFull.length());
        } else if (path.startsWith(prefixShort)) {
            return path.substring(prefixShort.length());
        }
        return null;
    }

    /**
     * Handles PUT /mockserver/scenario/{name} and PUT /mockserver/scenario/{name}/trigger.
     * <p>
     * PUT /mockserver/scenario/{name}:
     *   Body: {"state": "Running"} — set state immediately
     *   Body: {"state": "Running", "transitionAfterMs": 5000, "nextState": "Finished"} — set state and schedule timed transition
     * <p>
     * PUT /mockserver/scenario/{name}/trigger:
     *   Body: {"newState": "Step3"} — set state to newState immediately
     */
    private HttpResponse handleScenarioPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String scenarioPath = extractScenarioPath(request);
            if (isBlank(scenarioPath)) {
                return scenarioError(request, "scenario name is required in the path");
            }

            boolean isTrigger = scenarioPath.endsWith("/trigger");
            String scenarioName = isTrigger ? scenarioPath.substring(0, scenarioPath.length() - "/trigger".length()) : scenarioPath;

            if (isBlank(scenarioName)) {
                return scenarioError(request, "scenario name is required in the path");
            }

            ScenarioManager scenarioManager = requestMatchers.getScenarioManager();
            String body = request.getBodyAsJsonOrXmlString();

            if (isTrigger) {
                // PUT /mockserver/scenario/{name}/trigger — external trigger to set state
                if (isBlank(body)) {
                    return scenarioError(request, "request body is required with 'newState' field");
                }
                com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
                String newState = node.path("newState").asText(null);
                if (isBlank(newState)) {
                    return scenarioError(request, "'newState' field is required");
                }
                scenarioManager.setState(scenarioName, newState);
                logScenario(request, "triggered scenario state transition for scenario:{} to state:{}", scenarioName, newState);

                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("scenarioName", scenarioName);
                result.put("currentState", newState);
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            } else {
                // PUT /mockserver/scenario/{name} — set state, optionally schedule transition
                if (isBlank(body)) {
                    return scenarioError(request, "request body is required with 'state' field");
                }
                com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
                String state = node.path("state").asText(null);
                if (isBlank(state)) {
                    return scenarioError(request, "'state' field is required");
                }
                scenarioManager.setState(scenarioName, state);
                logScenario(request, "set scenario state for scenario:{} to state:{}", scenarioName, state);

                // optional timed transition
                Long transitionAfterMs = node.hasNonNull("transitionAfterMs") ? node.get("transitionAfterMs").asLong() : null;
                String nextState = node.path("nextState").asText(null);

                if (transitionAfterMs != null && transitionAfterMs > 0 && isNotBlank(nextState)) {
                    TimedScenarioTransition transition = new TimedScenarioTransition()
                        .withScenarioName(scenarioName)
                        .withCurrentState(state)
                        .withNextState(nextState)
                        .withTransitionAfterMs(transitionAfterMs);
                    scenarioManager.scheduleTransition(transition, scheduler);
                    logScenario(request, "scheduled timed transition for scenario:{} from state:{} to state:{} after {}ms",
                        scenarioName, state, nextState, String.valueOf(transitionAfterMs));
                }

                com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
                result.put("scenarioName", scenarioName);
                result.put("currentState", state);
                if (transitionAfterMs != null && transitionAfterMs > 0 && isNotBlank(nextState)) {
                    result.put("nextState", nextState);
                    result.put("transitionAfterMs", transitionAfterMs);
                }
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
            }
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid scenario request", e);
        }
    }

    /**
     * Handles GET /mockserver/scenario/{name} — returns the current state of a scenario.
     * When no name is supplied (GET /mockserver/scenario), returns the list of all known
     * scenarios and their current states (see {@link #handleScenarioList(HttpRequest)}).
     */
    private HttpResponse handleScenarioGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String scenarioPath = extractScenarioPath(request);
            if (isBlank(scenarioPath)) {
                return handleScenarioList(request);
            }

            ScenarioManager scenarioManager = requestMatchers.getScenarioManager();
            String currentState = scenarioManager.getState(scenarioPath);

            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("scenarioName", scenarioPath);
            result.put("currentState", currentState);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid scenario request", e);
        }
    }

    /**
     * Handles GET /mockserver/scenario — returns every known scenario and its current state
     * as {@code { "scenarios": [ { "scenarioName", "currentState" }, ... ] }} so the dashboard
     * can list existing scenarios without the caller having to know their names in advance.
     */
    private HttpResponse handleScenarioList(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            ScenarioManager scenarioManager = requestMatchers.getScenarioManager();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode scenarios = result.putArray("scenarios");
            for (java.util.Map.Entry<String, String> entry : scenarioManager.getAllStates().entrySet()) {
                com.fasterxml.jackson.databind.node.ObjectNode node = objectMapper.createObjectNode();
                node.put("scenarioName", entry.getKey());
                node.put("currentState", entry.getValue());
                scenarios.add(node);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    // --- Cassette registry endpoint helpers ---

    /**
     * Handles GET /mockserver/cassettes — lists every cassette tracked server-side as
     * {@code { "cassettes": [ { "path", "filename", "expectationCount", "origin", "lastUsed" } ] }},
     * most-recently-used first. The dashboard merges this with its per-browser list so cassettes
     * recorded/loaded anywhere (or seeded by automation) are visible across reloads and browsers.
     */
    private HttpResponse handleCassettesGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode cassettes = result.putArray("cassettes");
            for (CassetteRegistry.Entry entry : CassetteRegistry.getInstance().list()) {
                com.fasterxml.jackson.databind.node.ObjectNode node = objectMapper.createObjectNode();
                node.put("path", entry.path);
                node.put("filename", entry.filename);
                node.put("expectationCount", entry.expectationCount);
                node.put("origin", entry.origin);
                node.put("lastUsed", entry.lastUsedEpochMillis);
                cassettes.add(node);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /**
     * Handles PUT /mockserver/cassettes — registers (or updates) a cassette from a JSON body
     * {@code { "path", "filename"?, "expectationCount"?, "origin"? }}. {@code path} is required.
     */
    private HttpResponse handleCassettesPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return cassetteError(request, "request body is required with a 'path' field");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            String path = node.path("path").asText(null);
            if (isBlank(path)) {
                return cassetteError(request, "'path' field is required");
            }
            String filename = node.path("filename").asText(null);
            int expectationCount = node.path("expectationCount").asInt(-1);
            String origin = node.path("origin").asText(null);
            CassetteRegistry.Entry entry = CassetteRegistry.getInstance().register(path, filename, expectationCount, origin);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("path", entry.path);
            result.put("filename", entry.filename);
            result.put("expectationCount", entry.expectationCount);
            result.put("origin", entry.origin);
            result.put("lastUsed", entry.lastUsedEpochMillis);
            return response().withStatusCode(CREATED.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid cassette request", e);
        }
    }

    /**
     * Handles DELETE /mockserver/cassettes — removes a cassette by path, supplied either as the
     * {@code path} query parameter or a JSON body {@code { "path": "..." }}.
     */
    private HttpResponse handleCassettesDelete(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String path = request.getFirstQueryStringParameter("path");
            if (isBlank(path)) {
                String body = request.getBodyAsJsonOrXmlString();
                if (!isBlank(body)) {
                    path = objectMapper.readTree(body).path("path").asText(null);
                }
            }
            if (isBlank(path)) {
                return cassetteError(request, "'path' is required (query parameter or body field)");
            }
            boolean removed = CassetteRegistry.getInstance().remove(path);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("removed", removed);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid cassette request", e);
        }
    }

    private HttpResponse cassetteError(HttpRequest request, String message) {
        return invalidJson(request, "invalid cassette request", message);
    }

    private void logScenario(HttpRequest request, String messageFormat, String... args) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(request)
                    .setMessageFormat(messageFormat)
                    .setArguments((Object[]) args)
            );
        }
    }

    private HttpResponse scenarioError(HttpRequest request, String message) {
        return invalidJson(request, "invalid scenario request", message);
    }

    private HttpResponse handleGenerateExpectation(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return generateExpectationError(request, "request body is required with 'request' field");
            }
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(body);
            if (!node.hasNonNull("request")) {
                return generateExpectationError(request, "'request' field is required (the unmatched HttpRequest)");
            }
            boolean preview = node.path("preview").asBoolean(true);
            int limit = node.path("limit").asInt(1);
            if (limit < 1) {
                limit = 1;
            }
            if (limit > 5) {
                limit = 5;
            }

            // Deserialize the unmatched request
            HttpRequest unmatchedRequest;
            try {
                RequestDefinition rd = getRequestDefinitionSerializer().deserialize(
                    objectMapper.writeValueAsString(node.get("request")));
                if (rd instanceof HttpRequest) {
                    unmatchedRequest = (HttpRequest) rd;
                } else {
                    unmatchedRequest = request().withPath("/");
                }
            } catch (Exception deserializeEx) {
                return failedJson(request, "invalid generate-expectation request", deserializeEx);
            }

            // Retrieve context: up to 10 active expectations
            List<Expectation> contextExpectations = requestMatchers.retrieveActiveExpectations(null);
            if (contextExpectations.size() > 10) {
                contextExpectations = contextExpectations.subList(0, 10);
            }

            // Check if LLM is available
            org.mockserver.llm.client.LlmCompletionService service = this.llmCompletionService;
            org.mockserver.llm.client.LlmBackend backend = this.llmBackend;
            if (service == null || backend == null) {
                // Fallback: generate a simple template-based stub without LLM
                Expectation suggestion = generateSimpleStub(unmatchedRequest);
                List<Expectation> suggestions = Collections.singletonList(suggestion);
                if (!preview) {
                    requestMatchers.add(suggestion, Cause.API);
                }
                return buildGenerateExpectationResponse(objectMapper, suggestions, 0.5, preview,
                    "Generated from request pattern (no LLM backend configured)");
            }

            // Build prompt and call LLM
            org.mockserver.llm.StubGenerationPromptBuilder promptBuilder =
                new org.mockserver.llm.StubGenerationPromptBuilder(configuration.dataPlaneApiKeyAuthenticationHeader());
            String prompt = promptBuilder.build(unmatchedRequest, contextExpectations);

            ParsedConversation conversation = ParsedConversation.of(Collections.singletonList(
                new ParsedMessage(ParsedMessage.Role.USER, prompt, null, null)));
            java.util.Optional<org.mockserver.model.Completion> completionOpt = service.complete(backend, conversation);

            if (!completionOpt.isPresent() || isBlank(completionOpt.get().getText())) {
                // LLM call failed or returned empty — fall back to template
                Expectation suggestion = generateSimpleStub(unmatchedRequest);
                List<Expectation> suggestions = Collections.singletonList(suggestion);
                if (!preview) {
                    requestMatchers.add(suggestion, Cause.API);
                }
                return buildGenerateExpectationResponse(objectMapper, suggestions, 0.3, preview,
                    "LLM call returned no result, falling back to template");
            }

            String llmResponse = completionOpt.get().getText();

            // Parse LLM response as Expectation JSON
            List<Expectation> suggestions = new ArrayList<>();
            try {
                String jsonStr = extractJsonFromLlmResponse(llmResponse);
                Expectation[] parsed = getExpectationSerializer().deserializeArray(jsonStr, true);
                for (int i = 0; i < Math.min(parsed.length, limit); i++) {
                    suggestions.add(parsed[i]);
                }
            } catch (Exception parseEx) {
                // fallback to simple stub if LLM response unparseable
                suggestions.add(generateSimpleStub(unmatchedRequest));
            }

            if (!preview && !suggestions.isEmpty()) {
                for (Expectation suggestion : suggestions) {
                    requestMatchers.add(suggestion, Cause.API);
                }
            }

            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request)
                        .setMessageFormat("generated {} expectation suggestion(s) via LLM for path:{}")
                        .setArguments(suggestions.size(),
                            unmatchedRequest.getPath() != null ? unmatchedRequest.getPath().getValue() : "/")
                );
            }

            return buildGenerateExpectationResponse(objectMapper, suggestions, suggestions.isEmpty() ? 0.0 : 0.75, preview, null);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("failed to generate expectation:{}").setArguments(e.getMessage())
                        .setThrowable(e)
                );
            }
            return failedJson(request, "invalid generate-expectation request", e);
        }
    }

    private HttpResponse buildGenerateExpectationResponse(com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                                                          List<Expectation> suggestions, double confidence,
                                                          boolean preview, String explanation) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode suggestionsArray = result.putArray("suggestions");
            for (Expectation suggestion : suggestions) {
                suggestionsArray.add(objectMapper.readTree(getExpectationSerializer().serialize(suggestion)));
            }
            result.put("confidence", confidence);
            result.put("preview", preview);
            if (explanation != null) {
                result.put("explanation", explanation);
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception jsonError) {
            return unexpectedFailure(null, jsonError);
        }
    }

    private Expectation generateSimpleStub(HttpRequest unmatchedRequest) {
        String method = unmatchedRequest.getMethod() != null ? unmatchedRequest.getMethod().getValue() : "GET";
        int statusCode = "POST".equalsIgnoreCase(method) ? 201 : "DELETE".equalsIgnoreCase(method) ? 204 : 200;
        return new Expectation(
            HttpRequest.request()
                .withMethod(method)
                .withPath(unmatchedRequest.getPath() != null ? unmatchedRequest.getPath().getValue() : "/")
        ).thenRespond(
            HttpResponse.response()
                .withStatusCode(statusCode)
                .withBody("{\"status\":\"ok\"}", MediaType.JSON_UTF_8)
        );
    }

    private static String extractJsonFromLlmResponse(String text) {
        if (text == null) {
            return "{}";
        }
        String stripped = text.trim();
        // Strip markdown code fences if present
        if (stripped.startsWith("```")) {
            int start = stripped.indexOf('\n');
            int end = stripped.lastIndexOf("```");
            if (start > 0 && end > start) {
                stripped = stripped.substring(start + 1, end).trim();
            }
        }
        return stripped;
    }

    private HttpResponse generateExpectationError(HttpRequest request, String message) {
        return invalidJson(request, "invalid generate-expectation request", message);
    }

    private HttpResponse handleGrpcHealthPut(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return jsonError(request, RequestErrors.required("invalid gRPC health request", "$.status", "give the service and its status, one of UNKNOWN, SERVING, NOT_SERVING or SERVICE_UNKNOWN"));
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);
            String service = node.path("service").asText("");
            // The GET response exposes the default (empty-name) override under the "_default"
            // sentinel; map it back so removing/resetting the default row works.
            if ("_default".equals(service)) {
                service = "";
            }
            // A { service, remove: true } request clears that service's override (reverting it to
            // the default; an empty service resets the default itself) — used by the UI Reset button.
            if (node.path("remove").asBoolean(false)) {
                org.mockserver.grpc.GrpcHealthRegistry.getInstance().removeStatus(service);
                com.fasterxml.jackson.databind.node.ObjectNode removed = objectMapper.createObjectNode();
                removed.put("status", "removed");
                removed.put("service", service);
                return response().withStatusCode(OK.code())
                    .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(removed), MediaType.JSON_UTF_8);
            }
            String statusStr = node.path("status").asText(null);
            if (isBlank(statusStr)) {
                return jsonError(request, RequestErrors.required("invalid gRPC health request", "$.status", "give one of UNKNOWN, SERVING, NOT_SERVING or SERVICE_UNKNOWN"));
            }
            org.mockserver.grpc.ServingStatus status;
            try {
                status = org.mockserver.grpc.ServingStatus.valueOf(statusStr.toUpperCase());
            } catch (IllegalArgumentException e) {
                return jsonError(request, RequestErrors.invalid("invalid gRPC health request", "$.status", "is not a serving status", "give one of UNKNOWN, SERVING, NOT_SERVING or SERVICE_UNKNOWN"));
            }
            org.mockserver.grpc.GrpcHealthRegistry.getInstance().setStatus(service, status);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "registered");
            result.put("service", service);
            result.put("servingStatus", status.name());
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid gRPC health request", e);
        }
    }

    private HttpResponse handleGrpcHealthGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.grpc.GrpcHealthRegistry registry = org.mockserver.grpc.GrpcHealthRegistry.getInstance();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            registry.entries().forEach((service, status) ->
                result.put(service.isEmpty() ? "_default" : service, status.name()));
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleClusterGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.state.ClusterInfo clusterInfo = stateBackend.clusterInfo();
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("clustered", clusterInfo.clustered());
            result.put("nodeId", clusterInfo.nodeId());
            result.put("coordinator", clusterInfo.coordinator());
            if (clusterInfo.clusterName() != null) {
                result.put("clusterName", clusterInfo.clusterName());
            }
            result.put("memberCount", clusterInfo.members().size());
            com.fasterxml.jackson.databind.node.ArrayNode membersArray = objectMapper.createArrayNode();
            for (org.mockserver.state.ClusterInfo.Member member : clusterInfo.members()) {
                com.fasterxml.jackson.databind.node.ObjectNode memberNode = objectMapper.createObjectNode();
                memberNode.put("id", member.id());
                memberNode.put("coordinator", member.coordinator());
                memberNode.put("local", member.local());
                membersArray.add(memberNode);
            }
            result.set("members", membersArray);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleDriftGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String expectationId = request.getFirstQueryStringParameter("expectationId");
            int limit = 50;
            String limitParam = request.getFirstQueryStringParameter("limit");
            if (limitParam != null && !limitParam.isEmpty()) {
                try {
                    limit = Math.min(500, Integer.parseInt(limitParam));
                } catch (NumberFormatException ignored) {
                    // use default
                }
            }
            org.mockserver.mock.drift.DriftStore store = org.mockserver.mock.drift.DriftStore.getInstance();
            List<org.mockserver.mock.drift.DriftRecord> records = (expectationId != null && !expectationId.isEmpty())
                ? store.getByExpectationId(expectationId)
                : store.getRecent(limit);
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("count", records.size());
            result.set("drifts", objectMapper.valueToTree(records));
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleDiff(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return jsonError(request, RequestErrors.required("invalid request diff", "$.expected", "give the two requests to compare as expected and actual"));
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);
            if (!node.hasNonNull("expected") || !node.hasNonNull("actual")) {
                return jsonError(request, RequestErrors.required("invalid request diff", node.hasNonNull("expected") ? "$.actual" : "$.expected", "give the two requests to compare as expected and actual"));
            }
            RequestDefinition expectedDef = getRequestDefinitionSerializer().deserialize(
                objectMapper.writeValueAsString(node.get("expected")));
            RequestDefinition actualDef = getRequestDefinitionSerializer().deserialize(
                objectMapper.writeValueAsString(node.get("actual")));

            if (!(expectedDef instanceof HttpRequest) || !(actualDef instanceof HttpRequest)) {
                return jsonError(request, RequestErrors.invalid("invalid request diff", expectedDef instanceof HttpRequest ? "$.actual" : "$.expected", "is not an HTTP request", "give an HTTP request, with fields such as method, path and headers"));
            }

            org.mockserver.mock.diff.TrafficDiffEngine diffEngine = new org.mockserver.mock.diff.TrafficDiffEngine();
            java.util.List<org.mockserver.mock.diff.FieldDiff> diffs = diffEngine.diff(
                (HttpRequest) expectedDef, (HttpRequest) actualDef);

            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("diffCount", diffs.size());
            result.put("identical", diffs.isEmpty());
            com.fasterxml.jackson.databind.node.ArrayNode diffsArray = result.putArray("diffs");
            for (org.mockserver.mock.diff.FieldDiff diff : diffs) {
                diffsArray.add(objectMapper.valueToTree(diff));
            }
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return failedJson(request, "invalid request diff", e);
        }
    }

    /**
     * The single control-plane gate: authenticates the request and, when
     * {@code controlPlaneAuthorizationEnabled} is on, authorizes it (coarse read/mutate
     * role check), auditing the outcome. Returns true to proceed; on failure writes the
     * 401/403 response itself and returns false.
     * <p>
     * Public so control-plane choke points serviced directly in the Netty layer (e.g.
     * {@code PUT /mockserver/configuration}, which mutates live configuration outside
     * {@link #handle}) route through the SAME authn + authz + audit decision rather than
     * calling the legacy boolean authentication SPI directly — which would authenticate
     * but skip Wave-2 authorization, letting a read-only principal mutate. Operations
     * dispatched through {@link #handle} already call this internally.
     */
    public boolean controlPlaneRequestAuthenticated(HttpRequest request, ResponseWriter responseWriter) {
        return controlPlaneRequestAuthenticated(request, responseWriter, evaluateControlPlaneAuthentication(request, null, false));
    }

    private boolean controlPlaneRequestAuthenticated(HttpRequest request, ResponseWriter responseWriter, ControlPlaneAuthDecision decision) {
        switch (decision.outcome()) {
            case ALLOWED:
                return true;
            case FORBIDDEN:
                // verified principal, but its scopes/groups do not grant a role that
                // satisfies the operation's required role: deny with a generic 403. The
                // detail (granted vs required role) is logged server-side only so the
                // authorization policy is not disclosed to the client.
                writeError(request, responseWriter, MockServerError.error(ErrorKind.FORBIDDEN, decision.clientSafeMessage() != null
                    ? "Forbidden for control plane - " + decision.clientSafeMessage()
                    : "Forbidden for control plane").build());
                return false;
            case UNAUTHENTICATED:
            default:
                String message = decision.clientSafeMessage() != null
                    ? "Unauthorized for control plane - " + decision.clientSafeMessage()
                    : "Unauthorized for control plane";
                HttpResponse unauthorized = MockServerError.error(ErrorKind.UNAUTHORIZED, message).build().toResponse(request, ErrorForm.TEXT);
                if (decision.basicChallenge()) {
                    unauthorized.withHeader(WWW_AUTHENTICATE.toString(), BASIC_CHALLENGE);
                }
                responseWriter.writeResponse(request, unauthorized, true);
                return false;
        }
    }

    /**
     * The outcome of the control-plane authn + authz decision.
     * <ul>
     *   <li>{@code ALLOWED} — proceed (this is the value returned when no control-plane
     *       authentication is configured, so default behaviour is unchanged).</li>
     *   <li>{@code UNAUTHENTICATED} — no/invalid credentials → 401-equivalent.</li>
     *   <li>{@code FORBIDDEN} — verified principal lacks the required role → 403-equivalent.</li>
     * </ul>
     */
    public enum ControlPlaneAuthOutcome {ALLOWED, UNAUTHENTICATED, FORBIDDEN}

    /**
     * The decision of {@link #evaluateControlPlaneAuthentication(HttpRequest)}: an
     * {@link ControlPlaneAuthOutcome} plus, for the UNAUTHENTICATED case, an optional
     * client-safe message (only when the authentication handler produced one; the OIDC
     * path deliberately withholds detail from the client).
     */
    public static final class ControlPlaneAuthDecision {
        private static final ControlPlaneAuthDecision ALLOWED = new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.ALLOWED, null);
        private static final ControlPlaneAuthDecision FORBIDDEN = new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.FORBIDDEN, null);
        private final ControlPlaneAuthOutcome outcome;
        private final String clientSafeMessage;
        private final java.util.function.Supplier<String> principalIdentity;
        private final boolean basicChallenge;
        private final ControlPlaneNamespaceBinding namespaceBinding;

        private ControlPlaneAuthDecision(ControlPlaneAuthOutcome outcome, String clientSafeMessage) {
            this(outcome, clientSafeMessage, null, false);
        }

        private ControlPlaneAuthDecision(ControlPlaneAuthOutcome outcome, String clientSafeMessage, java.util.function.Supplier<String> principalIdentity) {
            this(outcome, clientSafeMessage, principalIdentity, false);
        }

        private ControlPlaneAuthDecision(ControlPlaneAuthOutcome outcome, String clientSafeMessage, java.util.function.Supplier<String> principalIdentity, boolean basicChallenge) {
            this(outcome, clientSafeMessage, principalIdentity, basicChallenge, ControlPlaneNamespaceBinding.UNRESTRICTED);
        }

        private ControlPlaneAuthDecision(ControlPlaneAuthOutcome outcome, String clientSafeMessage, java.util.function.Supplier<String> principalIdentity, boolean basicChallenge, ControlPlaneNamespaceBinding namespaceBinding) {
            this.outcome = outcome;
            this.clientSafeMessage = clientSafeMessage;
            this.principalIdentity = principalIdentity;
            this.basicChallenge = basicChallenge;
            this.namespaceBinding = namespaceBinding;
        }

        /**
         * @return the namespaces an allowed caller may use, {@link ControlPlaneNamespaceBinding#UNRESTRICTED} unless
         * {@code controlPlaneNamespaceMapping} binds it
         */
        public ControlPlaneNamespaceBinding namespaceBinding() {
            return namespaceBinding;
        }

        /**
         * @return whether an unauthenticated caller may answer with HTTP Basic credentials, so the 401 carries a
         * {@code WWW-Authenticate: Basic} challenge
         */
        public boolean basicChallenge() {
            return basicChallenge;
        }

        /**
         * @return whether an allowed request was authenticated by a control-plane authentication handler
         */
        public boolean authenticated() {
            return principalIdentity != null;
        }

        /**
         * @return the authenticated caller's identity (see {@link org.mockserver.authentication.AuthenticationHandler#principalIdentity}),
         * or null when the request was not authenticated or its handler cannot name the caller
         */
        public String principalIdentity() {
            return principalIdentity != null ? principalIdentity.get() : null;
        }

        public ControlPlaneAuthOutcome outcome() {
            return outcome;
        }

        public String clientSafeMessage() {
            return clientSafeMessage;
        }

        public boolean isAllowed() {
            return outcome == ControlPlaneAuthOutcome.ALLOWED;
        }
    }

    /**
     * Non-writing control-plane authn + authz decision, shared by
     * {@link #controlPlaneRequestAuthenticated(HttpRequest, ResponseWriter)} (which renders
     * a MockServer {@link HttpResponse}) and by control-plane choke points that must render
     * their own transport-specific rejection — notably the dashboard UI WebSocket upgrade,
     * which replies with a raw HTTP handshake response rather than a MockServer response.
     * <p>
     * Identical authn + authz + audit semantics to {@link #controlPlaneRequestAuthenticated}:
     * when no control-plane authentication handler is configured (the default) it returns
     * {@code ALLOWED} so behaviour is unchanged; when one is configured it enforces the SAME
     * authentication and (when enabled) Wave-2 authorization, records the SAME audit entry,
     * and logs the OIDC failure reason server-side only.
     */
    public ControlPlaneAuthDecision evaluateControlPlaneAuthentication(HttpRequest request) {
        return evaluateControlPlaneAuthentication(request, null, false);
    }

    /**
     * @return true when {@code controlPlaneNamespaceMapping} binds control plane callers to namespaces, or is malformed
     */
    public boolean controlPlaneNamespaceBindingConfigured() {
        return ControlPlaneNamespaceBinding.configured(controlPlaneAuthenticationSettings());
    }

    /**
     * The gate of a control plane operation that keeps to the caller's namespaces: as
     * {@link #controlPlaneRequestAuthenticated(HttpRequest, ResponseWriter)}, except that a caller bound to namespaces
     * is allowed when the namespace the request names, if any, is one of them.
     *
     * @return the caller's namespaces when it may proceed; null once the rejection has been written
     */
    private ControlPlaneNamespaceBinding namespacedControlPlaneRequestAuthenticated(HttpRequest request, ResponseWriter responseWriter) {
        ControlPlaneAuthDecision decision = evaluateControlPlaneAuthentication(request, null, true);
        return controlPlaneRequestAuthenticated(request, responseWriter, decision) ? decision.namespaceBinding() : null;
    }

    /**
     * The gate every extension admin route call passes, on the thread that runs it: as
     * {@link #controlPlaneRequestAuthenticated(HttpRequest, ResponseWriter)}, except that the route's read or mutate
     * classification comes from the extension rather than from the method.
     */
    private boolean extensionAdminRouteAllowed(HttpRequest request, ResponseWriter responseWriter, java.util.function.BooleanSupplier readOnly) {
        return controlPlaneRequestAuthenticated(request, responseWriter, evaluateControlPlaneAuthentication(request, readOnly, false));
    }

    /**
     * @param readOverride        whether the operation only reads state, asked only once the caller is authenticated, or
     *                            {@code null} to classify it from its method and path
     * @param allowNamespaceBound whether the operation keeps to the namespaces {@code controlPlaneNamespaceMapping}
     *                            binds the caller to, so a bound caller may use it
     */
    private ControlPlaneAuthDecision evaluateControlPlaneAuthentication(HttpRequest request, java.util.function.BooleanSupplier readOverride, boolean allowNamespaceBound) {
        if (request != null) {
            // every later log entry for this control-plane request carries it without credentials
            request.markControlPlaneRequest();
        }
        // Resolve through the getter, NOT the raw field: the handler may be derived from the live
        // configuration, so reading the field directly would miss a control-plane authentication
        // mechanism enabled after startup and fall through to the null => "authenticated" branch.
        ControlPlaneAuthenticationSettings settings = controlPlaneAuthenticationSettings();
        // never invite a browser to send a password over a connection without TLS
        boolean basicChallenge = controlPlaneAuthenticationHandler == null && Boolean.TRUE.equals(settings.controlPlaneBasicAuthenticationRequired())
            && (Boolean.TRUE.equals(request.isSecure()) || Boolean.TRUE.equals(settings.controlPlaneBasicAuthenticationAllowInsecure()));
        try {
            AuthenticationHandler resolvedControlPlaneAuthenticationHandler = getControlPlaneAuthenticationHandler(settings);
            org.mockserver.authentication.AuthenticationResult authenticationResult =
                resolvedControlPlaneAuthenticationHandler == null
                    ? org.mockserver.authentication.AuthenticationResult.authenticated(null, "none", java.util.Map.of(), java.util.Set.of())
                    : resolvedControlPlaneAuthenticationHandler.authenticate(request);
            if (authenticationResult.isAuthenticated()) {
                if (Boolean.TRUE.equals(settings.controlPlaneAuthorizationEnabled()) && !controlPlaneAuthorized(request, authenticationResult, settings.controlPlaneScopeMapping(), readOverride)) {
                    recordAudit(request, authenticationResult, "FORBIDDEN", readOverride);
                    return ControlPlaneAuthDecision.FORBIDDEN;
                }
                ControlPlaneNamespaceBinding namespaceBinding = controlPlaneNamespaceBinding(settings, authenticationResult);
                String namespaceRefusal = namespaceBinding == null
                    ? "controlPlaneNamespaceMapping is malformed"
                    : namespaceBinding.isRestricted() ? namespaceRefusal(request, namespaceBinding, allowNamespaceBound) : null;
                if (namespaceRefusal != null) {
                    recordAudit(request, authenticationResult, "FORBIDDEN", readOverride);
                    logNamespaceRefusal(request, authenticationResult, namespaceRefusal);
                    return new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.FORBIDDEN, namespaceRefusal);
                }
                if (namespaceBinding.isRestricted()) {
                    PENDING_NAMESPACE_AUDIT.set(new PendingNamespaceAudit(request, authenticationResult, readOverride));
                } else {
                    recordAudit(request, authenticationResult, "AUTHORIZED", readOverride);
                }
                if (resolvedControlPlaneAuthenticationHandler == null && !namespaceBinding.isRestricted()) {
                    return ControlPlaneAuthDecision.ALLOWED;
                }
                return new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.ALLOWED, null,
                    resolvedControlPlaneAuthenticationHandler == null ? null : () -> resolvedControlPlaneAuthenticationHandler.principalIdentity(request, authenticationResult),
                    false, namespaceBinding);
            }
        } catch (AuthenticationException authenticationException) {
            if (authenticationException.isClientSafeMessage()) {
                return new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.UNAUTHENTICATED, authenticationException.getMessage(), null, basicChallenge);
            }
            // OIDC path: log the detailed reason server-side only and withhold detail from
            // the client so the expected issuer/audience/scopes are not disclosed.
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new org.mockserver.log.model.LogEntry()
                        .setLogLevel(org.slf4j.event.Level.INFO)
                        .setHttpRequest(org.mockserver.authentication.CredentialRedaction.withoutCredentials(request))
                        .setMessageFormat("control plane request failed authentication:{}")
                        .setArguments(authenticationException.getMessage())
                        .setThrowable(authenticationException)
                );
            }
            return new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.UNAUTHENTICATED, null, null, basicChallenge);
        }
        return new ControlPlaneAuthDecision(ControlPlaneAuthOutcome.UNAUTHENTICATED, null, null, basicChallenge);
    }

    /**
     * @return the namespaces the caller may use, {@link ControlPlaneNamespaceBinding#UNRESTRICTED} when no mapping is
     * configured (a read and an emptiness check, nothing allocated), or null when the mapping is malformed
     */
    private volatile ControlPlaneAuthenticationSettings reportedMalformedNamespaceMapping;

    private ControlPlaneNamespaceBinding controlPlaneNamespaceBinding(ControlPlaneAuthenticationSettings settings, org.mockserver.authentication.AuthenticationResult authenticationResult) {
        Map<String, java.util.Set<String>> mapping;
        try {
            mapping = settings.controlPlaneNamespaceMapping();
        } catch (IllegalArgumentException malformed) {
            // logged once per configuration snapshot, not on every request it refuses
            if (reportedMalformedNamespaceMapping != settings && mockServerLogger.isEnabledForInstance(Level.ERROR)) {
                reportedMalformedNamespaceMapping = settings;
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.ERROR)
                        .setMessageFormat("refusing every control plane request because{}")
                        .setArguments(malformed.getMessage())
                );
            }
            return null;
        }
        if (mapping == null || mapping.isEmpty()) {
            return ControlPlaneNamespaceBinding.UNRESTRICTED;
        }
        return ControlPlaneNamespaceBinding.bind(mapping, authenticationResult);
    }

    /**
     * Why a caller bound to {@code binding} may not make {@code request}, or null when it may.
     */
    private String namespaceRefusal(HttpRequest request, ControlPlaneNamespaceBinding binding, boolean allowNamespaceBound) {
        if (!allowNamespaceBound) {
            return "this operation is not available to a caller that controlPlaneNamespaceMapping binds to namespaces";
        }
        if (binding.namespaces().isEmpty()) {
            return "controlPlaneNamespaceMapping binds this caller to no namespace";
        }
        String requested = resolveNamespaceFilter(request);
        if (requested != null && !binding.allows(requested)) {
            return "controlPlaneNamespaceMapping does not allow this caller the namespace the request names";
        }
        return null;
    }

    private void logNamespaceRefusal(HttpRequest request, org.mockserver.authentication.AuthenticationResult authenticationResult, String refusal) {
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            String method = request.getMethod() != null ? request.getMethod().getValue() : "";
            String operation = auditOperation(request.getPath() != null ? request.getPath().getValue() : "");
            String principal = authenticationResult != null && authenticationResult.getPrincipal() != null ? authenticationResult.getPrincipal() : "an anonymous caller";
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(org.mockserver.authentication.CredentialRedaction.withoutCredentials(request))
                    .setMessageFormat("control plane request forbidden:{}method:{}operation:{}by:{}")
                    .setArguments(refusal, method, operation, principal)
            );
        }
    }

    /**
     * Refuses, writing a 403 that names what was found but none of the body, JSON that reaches a server file, class,
     * callback client, named counter or another template ({@link ServerResourceUse}). A blank body is not refused.
     *
     * @return true when the refusal has been written
     */
    private boolean refusedServerResourceUse(HttpRequest request, ResponseWriter responseWriter, String json) {
        if (isBlank(json)) {
            return false;
        }
        String serverResourceUse = ServerResourceUse.of(json, !Boolean.TRUE.equals(configuration.velocityDisallowClassLoading()));
        if (serverResourceUse == null) {
            return false;
        }
        writeNamespaceBoundRefusal(request, responseWriter, "an expectation reaching server files, classes, callbacks, named counters or templates, which namespaces do not isolate (found "
            + serverResourceUse + "),");
        return true;
    }

    private static final String OTHER_NAMESPACE_FIX = "use one of the namespaces these credentials are mapped to, or ask an administrator";

    private void writeNamespaceBoundRefusal(HttpRequest request, ResponseWriter responseWriter, String what) {
        writeNamespaceBoundRefusal(request, responseWriter, what, "make this request with credentials controlPlaneNamespaceMapping does not bind to namespaces");
    }

    private void writeNamespaceBoundRefusal(HttpRequest request, ResponseWriter responseWriter, String what, String fix) {
        String message = "Forbidden for control plane - " + what + " is not available to a caller that controlPlaneNamespaceMapping binds to namespaces";
        PendingNamespaceAudit pending = PENDING_NAMESPACE_AUDIT.get();
        PENDING_NAMESPACE_AUDIT.remove();
        if (pending != null) {
            recordAudit(pending.request(), pending.authenticationResult(), "FORBIDDEN", pending.readOverride());
            logNamespaceRefusal(pending.request(), pending.authenticationResult(), what + " is not available to a caller that controlPlaneNamespaceMapping binds to namespaces");
        }
        writeError(request, responseWriter, MockServerError.error(ErrorKind.FORBIDDEN, message)
            .fix(fix)
            .build());
    }

    /**
     * A namespace-bound caller passed the gate, but the operation may still refuse it once it has read the body, so its
     * AUTHORIZED audit entry waits until the request is done: a refusal records FORBIDDEN instead.
     */
    private record PendingNamespaceAudit(HttpRequest request, org.mockserver.authentication.AuthenticationResult authenticationResult, java.util.function.BooleanSupplier readOverride) {
    }

    private static final ThreadLocal<PendingNamespaceAudit> PENDING_NAMESPACE_AUDIT = new ThreadLocal<>();

    private void recordPendingNamespaceAudit() {
        PendingNamespaceAudit pending = PENDING_NAMESPACE_AUDIT.get();
        if (pending != null) {
            PENDING_NAMESPACE_AUDIT.remove();
            recordAudit(pending.request(), pending.authenticationResult(), "AUTHORIZED", pending.readOverride());
        }
    }

    /**
     * Gives each expectation without a namespace the one the request acts on, and refuses, writing a 403, a batch that
     * names a namespace the caller may not use, replaces an expectation outside its namespaces, uses scenario state
     * (shared by every namespace), reaches a server file, class, callback client or another template
     * ({@link ServerResourceUse}), or prunes by {@code specKey}, whose expectations no namespace scopes.
     *
     * @return true when the batch may be added
     * @throws IllegalArgumentException when an expectation names no namespace and the caller may use several
     */
    private boolean keepToBoundNamespaces(HttpRequest request, ResponseWriter responseWriter, ControlPlaneNamespaceBinding binding, ExpectationSerializer.DeserializedExpectations deserialized) {
        if (!deserialized.callerNamespacePrefixes().isEmpty()) {
            writeNamespaceBoundRefusal(request, responseWriter, "an OpenAPI entry with a specKey");
            return false;
        }
        String requested = resolveNamespaceFilter(request);
        String defaultNamespace = requested != null ? requested : binding.soleNamespace();
        for (Expectation expectation : deserialized.expectations()) {
            String namespace = expectation.getNamespace() != null ? expectation.getNamespace() : defaultNamespace;
            if (namespace == null) {
                throw new IllegalArgumentException("give each expectation a namespace, or name one with the " + configuration.matchNamespaceHeader() + " header or the namespace query parameter, as this caller may use several");
            }
            Expectation stored = requestMatchers.storedExpectation(expectation.getId());
            if (!binding.allows(namespace) || (stored != null && !binding.allows(stored.getNamespace()))) {
                writeNamespaceBoundRefusal(request, responseWriter, "an expectation in a namespace this caller may not use", OTHER_NAMESPACE_FIX);
                return false;
            }
            String serialized;
            try {
                serialized = getExpectationSerializer().serialize(expectation);
            } catch (RuntimeException unserializable) {
                // such as a JSON schema given as a file path; what cannot be inspected is refused
                writeNamespaceBoundRefusal(request, responseWriter, "an expectation that could not be inspected");
                return false;
            }
            String scenarioStateUse = SharedScenarioStateUse.of(expectation);
            if (scenarioStateUse != null) {
                writeNamespaceBoundRefusal(request, responseWriter, "an expectation using scenario state, which namespaces do not isolate (found "
                    + scenarioStateUse + "),");
                return false;
            }
            if (refusedServerResourceUse(request, responseWriter, serialized)) {
                return false;
            }
        }
        for (Expectation expectation : deserialized.expectations()) {
            if (expectation.getNamespace() == null) {
                expectation.withNamespace(defaultNamespace);
            }
        }
        return true;
    }

    /**
     * Answers an expectation id outside {@code boundNamespace} exactly as an id that does not exist, so a caller bound to
     * namespaces cannot learn which ids other namespaces hold or match against their request matchers.
     *
     * @throws IllegalArgumentException when no active expectation in {@code boundNamespace} has the id
     */
    private void requireInBoundNamespace(ExpectationId expectationId, String boundNamespace) {
        Expectation stored = isBlank(expectationId.getId()) ? null : requestMatchers.storedExpectation(expectationId.getId());
        if (stored == null || !boundNamespace.equals(stored.getNamespace())) {
            throw RequestErrors.unknownExpectationId(expectationId.getId());
        }
    }

    /**
     * The namespace a namespace-bound caller's request acts on: the one it names, else its only namespace.
     *
     * @throws IllegalArgumentException when it names none and may use several
     */
    private String boundNamespace(HttpRequest request, ControlPlaneNamespaceBinding binding) {
        String requested = resolveNamespaceFilter(request);
        String namespace = requested != null ? requested : binding.soleNamespace();
        if (namespace == null) {
            throw new IllegalArgumentException("name the namespace to use with the " + configuration.matchNamespaceHeader() + " header or the namespace query parameter, as this caller may use several");
        }
        return namespace;
    }

    /**
     * Coarse role-based authorization for a control-plane operation that arrives outside the
     * HTTP method/path classification used by {@link #controlPlaneAuthorized} — notably an MCP
     * tool call, which is dispatched as a single JSON-RPC POST so the per-tool read/mutate
     * split cannot be derived from the HTTP verb. The caller supplies the verified principal's
     * scopes (from {@link org.mockserver.authentication.AuthenticationResult#getScopes()}) and a
     * read/mutate classification it computed for the specific operation; this method reuses the
     * SAME {@link org.mockserver.authentication.authorization.ControlPlaneAuthorizer} and role
     * model as the HTTP control plane — it does NOT introduce a new role model.
     * <p>
     * Gated by {@code controlPlaneAuthorizationEnabled}: when authorization is disabled (the
     * default) this always returns true, so behaviour is unchanged. When enabled it is
     * fail-closed exactly like {@link #controlPlaneAuthorized}: a principal with no mapped role
     * is denied every mutation (and every read unless it has a READ-or-higher role).
     *
     * <p>
     * {@code settings} must be the snapshot the caller was authenticated under (see
     * {@link org.mockserver.authentication.ControlPlaneAuthentication}), so a {@code PUT} applied between
     * authentication and this call cannot pair the old authentication with new authorization settings.
     *
     * @param settings       the settings snapshot the caller was authenticated under
     * @param verifiedScopes the authenticated principal's verified scopes (may be null/empty)
     * @param isRead         true if the operation only reads control-plane state, false if it mutates
     * @param operation      a short label for the operation (e.g. the MCP tool name) used only in the
     *                       server-side denial log; may be null
     * @return true to allow the operation; false to deny it with a 403-equivalent
     */
    public boolean controlPlaneToolAuthorized(ControlPlaneAuthenticationSettings settings, java.util.Set<String> verifiedScopes, boolean isRead, String operation) {
        return controlPlaneToolAuthorized(settings,
            ControlPlaneNamespaceBinding.configured(settings) ? org.mockserver.authentication.AuthenticationResult.authenticated(null, "none", Map.of(), verifiedScopes != null ? verifiedScopes : java.util.Set.of()) : null,
            verifiedScopes, isRead, operation);
    }

    /**
     * As {@link #controlPlaneToolAuthorized(ControlPlaneAuthenticationSettings, java.util.Set, boolean, String)}, and a
     * caller that {@code controlPlaneNamespaceMapping} binds to namespaces is refused every tool, because a tool is not
     * scoped by namespace.
     *
     * @param authentication the caller's authentication and the settings snapshot it was authenticated under
     */
    public boolean controlPlaneToolAuthorized(org.mockserver.authentication.ControlPlaneAuthentication authentication, boolean isRead, String operation) {
        return controlPlaneToolAuthorized(authentication.settings(), authentication.result(), authentication.scopes(), isRead, operation);
    }

    /**
     * Whether an MCP read of server state (a resource such as the recorded requests) is refused, because
     * {@code controlPlaneNamespaceMapping} binds the caller to namespaces and the state is not scoped by namespace.
     *
     * @param authentication the caller's authentication and the settings snapshot it was authenticated under
     * @param what names the read in the server-side log, e.g. "resource mockserver://requests"
     */
    public boolean controlPlaneNamespaceBound(org.mockserver.authentication.ControlPlaneAuthentication authentication, String what) {
        return namespaceBoundCaller(authentication.settings(), authentication.result(), what);
    }

    private boolean namespaceBoundCaller(ControlPlaneAuthenticationSettings settings, org.mockserver.authentication.AuthenticationResult authenticationResult, String what) {
        if (!ControlPlaneNamespaceBinding.configured(settings)) {
            return false;
        }
        ControlPlaneNamespaceBinding namespaceBinding = controlPlaneNamespaceBinding(settings, authenticationResult);
        if (namespaceBinding != null && !namespaceBinding.isRestricted()) {
            return false;
        }
        if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.INFO)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.INFO)
                    .setMessageFormat("control plane MCP request forbidden, not available to a caller that controlPlaneNamespaceMapping binds to namespaces:{}")
                    .setArguments(what)
            );
        }
        return true;
    }

    private boolean controlPlaneToolAuthorized(ControlPlaneAuthenticationSettings settings, org.mockserver.authentication.AuthenticationResult authenticationResult, java.util.Set<String> verifiedScopes, boolean isRead, String operation) {
        if (namespaceBoundCaller(settings, authenticationResult, "tool " + operation)) {
            return false;
        }
        if (!Boolean.TRUE.equals(settings.controlPlaneAuthorizationEnabled())) {
            return true;
        }
        org.mockserver.authentication.authorization.ControlPlaneAuthorizer authorizer = controlPlaneAuthorizer(settings.controlPlaneScopeMapping());
        java.util.Set<String> scopes = verifiedScopes != null ? verifiedScopes : java.util.Set.of();
        boolean authorized = authorizer.isAuthorized(scopes, isRead);
        if (!authorized && mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.INFO)) {
            // Mirror controlPlaneAuthorized's server-side-only denial log: the granted-vs-required
            // role detail is logged but never disclosed to the client (authorization policy is not leaked).
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.INFO)
                    .setMessageFormat("control plane tool call forbidden:{}")
                    .setArguments("principal granted roles " + authorizer.grantedRoles(scopes) + " do not satisfy required role " + authorizer.requiredRole(isRead) + " for tool " + operation)
            );
        }
        return authorized;
    }

    private static final java.util.Set<String> CONTROL_PLANE_READ_PUTS = new java.util.HashSet<>(java.util.Arrays.asList(
        "retrieve", "verify", "verifySequence", "verifySLO", "diff", "explainUnmatched", "explain", "debugMismatch", "lint", "files/retrieve", "files/list",
        "llm/diffRuns", "llm/verifyAgentRun", "llm/verifyToolCall", "llm/verifyCostBudget", "llm/verifyStructuredOutput", "llm/explainAgentRun"
    ));

    /**
     * Coarse role-based authorization decision for an already-AUTHENTICATED control-plane
     * request, gated by {@code controlPlaneAuthorizationEnabled}. Maps the verified
     * principal's scopes/groups through {@code controlPlaneScopeMapping} into granted
     * roles, computes the operation's required role from the existing read/mutate split
     * ({@link #isControlPlaneRead}), and returns whether the granted roles satisfy it.
     * <p>
     * Fail-closed: a principal with no mapped role is denied every mutation (and every
     * read unless it has a READ-or-higher role). Authorization therefore requires a
     * verified principal whose scopes are mapped — i.e. control-plane OIDC authentication
     * should be enabled. The denial detail is logged at INFO server-side only.
     */
    private boolean controlPlaneAuthorized(HttpRequest request, org.mockserver.authentication.AuthenticationResult authenticationResult, java.util.Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> scopeMapping, java.util.function.BooleanSupplier readOverride) {
        org.mockserver.authentication.authorization.ControlPlaneAuthorizer authorizer = controlPlaneAuthorizer(scopeMapping);
        String method = request.getMethod() != null ? request.getMethod().getValue() : "";
        String operation = auditOperation(request.getPath() != null ? request.getPath().getValue() : "");
        boolean isRead = readOverride != null ? readOverride.getAsBoolean() : isControlPlaneRead(request, method, operation);
        java.util.Set<String> scopes = authenticationResult != null ? authenticationResult.getScopes() : java.util.Set.of();
        boolean authorized = authorizer.isAuthorized(scopes, isRead);
        if (!authorized && mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.INFO)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.INFO)
                    .setHttpRequest(org.mockserver.authentication.CredentialRedaction.withoutCredentials(request))
                    .setMessageFormat("control plane request forbidden:{}")
                    .setArguments("principal granted roles " + authorizer.grantedRoles(scopes) + " do not satisfy required role " + authorizer.requiredRole(isRead) + " for " + method + " " + operation)
            );
        }
        return authorized;
    }

    /**
     * Returns the {@link org.mockserver.authentication.authorization.ControlPlaneAuthorizer}
     * for the current scope mapping, parsing the mapping (and allocating the authorizer)
     * once and reusing it across requests. Re-derives only when the mapping the cached
     * authorizer was built from differs (by value) from the current mapping, so a
     * configuration reload that changes the mapping is honoured without re-parsing on
     * every control-plane request. Cheap reference-equality fast path for the common case
     * where {@code controlPlaneScopeMapping()} returns the same instance each call.
     */
    private org.mockserver.authentication.authorization.ControlPlaneAuthorizer controlPlaneAuthorizer(java.util.Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> mapping) {
        // Read the holder ONCE: its (authorizer, mapping) pair is always self-consistent.
        AuthorizerHolder holder = cachedAuthorizerHolder;
        if (holder != null && (holder.mapping == mapping || (holder.mapping != null && holder.mapping.equals(mapping)))) {
            return holder.authorizer;
        }
        // Mapping changed (or first use): rebuild the immutable holder and publish it
        // atomically through the single volatile field. The rebuild is idempotent and the
        // authorizer immutable, so a concurrent racing rebuild is harmless.
        org.mockserver.authentication.authorization.ControlPlaneAuthorizer authorizer =
            new org.mockserver.authentication.authorization.ControlPlaneAuthorizer(mapping);
        cachedAuthorizerHolder = new AuthorizerHolder(mapping, authorizer);
        return authorizer;
    }

    /**
     * Best-effort, fail-soft audit of a control-plane operation. Records redacted,
     * structural metadata only (never headers or bodies) into the bounded in-memory
     * {@link org.mockserver.mock.audit.AuditStore}. Off by default — when
     * {@code controlPlaneAuditEnabled} is false this is a no-op and the control-plane
     * operation behaves byte-for-byte identically. Never throws into the request path.
     * <p>
     * When the authentication handler produced a VERIFIED principal (e.g. an OIDC-verified
     * {@code sub} with source {@code verified-oidc}), records that principal/source instead
     * of the unverified best-effort extraction. When {@code authenticationResult} is null or
     * carries no principal (e.g. auth disabled, or a legacy boolean handler), falls back to
     * the unchanged {@link #bestEffortPrincipal} behaviour.
     * <p>
     * The {@code outcome} is "AUTHORIZED" for a permitted operation or "FORBIDDEN" when
     * control-plane authorization denied an authenticated principal.
     */
    private void recordAudit(HttpRequest request, org.mockserver.authentication.AuthenticationResult authenticationResult, String outcome, java.util.function.BooleanSupplier readOverride) {
        try {
            if (request == null || !configuration.controlPlaneAuditEnabled()) {
                return;
            }
            String method = request.getMethod() != null ? request.getMethod().getValue() : "";
            String rawPath = request.getPath() != null ? request.getPath().getValue() : "";
            String operation = auditOperation(rawPath);
            // Reads are skipped by default (controlPlaneAuditReads), but a FORBIDDEN
            // outcome is a security-relevant denial and is always recorded when auditing
            // is enabled, even for a read.
            if (!"FORBIDDEN".equals(outcome) && !configuration.controlPlaneAuditReads() && (readOverride != null ? readOverride.getAsBoolean() : isControlPlaneRead(request, method, operation))) {
                return;
            }
            String sourceAddress = request.getRemoteAddress();
            if (sourceAddress == null || sourceAddress.isEmpty()) {
                sourceAddress = "unknown";
            }
            String[] principalAndSource =
                authenticationResult != null && authenticationResult.getPrincipal() != null
                    ? new String[]{authenticationResult.getPrincipal(), authenticationResult.getPrincipalSource()}
                    : bestEffortPrincipal(request);
            org.mockserver.mock.audit.AuditEntry entry = new org.mockserver.mock.audit.AuditEntry(
                org.mockserver.time.EpochService.currentTimeMillis(),
                method,
                rawPath,
                operation,
                sourceAddress,
                principalAndSource[0],
                principalAndSource[1],
                outcome,
                auditSummary(method, operation)
            );
            org.mockserver.mock.audit.AuditStore.getInstance().add(entry);
            if ("reset".equals(operation) && "AUTHORIZED".equals(outcome)) {
                AUTHORIZED_RESET_AUDIT_ENTRY.set(entry);
            }
            // Optional durable NDJSON file sink — observes the same entry the in-memory
            // ring holds, appending one JSON line per record. No-op unless auditLogFile is
            // set; never crashes request handling (it self-disables on IO error).
            org.mockserver.mock.audit.AuditFileSink.getInstance().write(entry, configuration.auditLogFile());
            if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                        .setLogLevel(Level.INFO)
                        .setHttpRequest(request())
                        .setMessageFormat("control-plane audit{}")
                        .setArguments(" " + method + " " + operation + " from " + sourceAddress + " as " + principalAndSource[0] + " (" + principalAndSource[1] + ") -> " + outcome)
                );
            }
        } catch (Throwable throwable) {
            if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(Level.TRACE)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.TRACE)
                        .setLogLevel(Level.TRACE)
                        .setMessageFormat("exception recording control-plane audit entry - " + throwable.getMessage())
                );
            }
        }
    }

    /**
     * Derives the logical operation name from a control-plane path: strips
     * {@link #PATH_PREFIX} and any query string, then returns the path remainder
     * with leading slash removed (e.g. {@code /mockserver/clear?type=all} ->
     * {@code clear}). Returns "" if the path is not under the control-plane prefix.
     */
    private static String auditOperation(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        int query = rawPath.indexOf('?');
        String path = query >= 0 ? rawPath.substring(0, query) : rawPath;
        if (path.startsWith(PATH_PREFIX + "/")) {
            return path.substring(PATH_PREFIX.length() + 1);
        }
        if (path.startsWith("/")) {
            return path.substring(1);
        }
        return path;
    }

    // The audit entry recordAudit made for the PUT /reset being handled on this thread, re-added after the reset.
    private static final ThreadLocal<org.mockserver.mock.audit.AuditEntry> AUTHORIZED_RESET_AUDIT_ENTRY = new ThreadLocal<>();

    private static final java.util.Map<String, String> AUDIT_SUMMARIES = java.util.Map.ofEntries(
        java.util.Map.entry("expectation", "Created or updated expectations"),
        java.util.Map.entry("clear", "Cleared expectations or recorded requests"),
        java.util.Map.entry("reset", "Reset all expectations, recorded requests and state"),
        java.util.Map.entry("configuration", "Changed the configuration"),
        java.util.Map.entry("openapi", "Imported expectations from an OpenAPI spec"),
        java.util.Map.entry("wsdl", "Imported expectations from a WSDL"),
        java.util.Map.entry("import", "Imported expectations"),
        java.util.Map.entry("pact/import", "Imported expectations from a Pact contract"),
        java.util.Map.entry("recordings/promote", "Promoted recorded traffic to expectations"),
        java.util.Map.entry("retrieve", "Retrieved recorded requests, expectations or logs"),
        java.util.Map.entry("verify", "Verified received requests"),
        java.util.Map.entry("verifySequence", "Verified a sequence of received requests"),
        java.util.Map.entry("llm/diffRuns", "Compared two recorded agent runs"),
        java.util.Map.entry("llm/verifyAgentRun", "Verified an agent run"),
        java.util.Map.entry("llm/verifyToolCall", "Verified an agent's tool calls"),
        java.util.Map.entry("llm/verifyCostBudget", "Verified an agent run's cost"),
        java.util.Map.entry("llm/verifyStructuredOutput", "Verified recorded structured output"),
        java.util.Map.entry("llm/explainAgentRun", "Explained an agent run"),
        java.util.Map.entry("mode", "Changed the server mode"),
        java.util.Map.entry("stop", "Stopped MockServer")
    );

    /**
     * A fixed description of the operation, built only from the method and path: never from a header, query value or
     * body, so the audit trail cannot leak what the request carried.
     */
    static String auditSummary(String method, String operation) {
        String summary = AUDIT_SUMMARIES.get(operation);
        if (summary != null) {
            return summary;
        }
        String verb = "GET".equalsIgnoreCase(method) ? "Read" : "DELETE".equalsIgnoreCase(method) ? "Deleted" : "Changed";
        return verb + " " + (operation == null || operation.isEmpty() ? "control plane" : operation);
    }

    /**
     * As {@link #isControlPlaneRead(String, String)}, except that a retrieve that changes server state needs the role
     * that may change state: one asking for recorded bodies to be written to files ({@code extractBodiesLargerThan})
     * writes to the server's filesystem, and one with {@code forwardUnmatchedTo} repoints where unmatched requests are
     * forwarded.
     */
    private static boolean isControlPlaneRead(HttpRequest request, String method, String operation) {
        if ("retrieve".equals(operation)
            && (isNotBlank(request.getFirstQueryStringParameter(EXTRACT_BODIES_PARAMETER))
            || isNotBlank(request.getFirstQueryStringParameter(FORWARD_UNMATCHED_TO_PARAMETER)))) {
            return false;
        }
        return isControlPlaneRead(method, operation);
    }

    private static boolean isControlPlaneRead(String method, String operation) {
        if ("GET".equalsIgnoreCase(method)) {
            return true;
        }
        return "PUT".equalsIgnoreCase(method) && CONTROL_PLANE_READ_PUTS.contains(operation);
    }

    /**
     * Best-effort, UNVERIFIED principal extraction. From an {@code Authorization:
     * Bearer <jwt>} header it base64-decodes the JWT payload segment and reads
     * {@code sub} (NO signature verification); else from an mTLS client certificate
     * chain it reads the subject CN; else returns {@code anonymous/none}. The raw
     * token is never stored. Any failure yields {@code anonymous/none}.
     *
     * @return a 2-element array: [principal, principalSource]
     */
    private static String[] bestEffortPrincipal(HttpRequest request) {
        try {
            String authorization = request.getFirstHeader("Authorization");
            if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String token = authorization.substring(7).trim();
                String[] segments = token.split("\\.");
                if (segments.length >= 2) {
                    byte[] payload = java.util.Base64.getUrlDecoder().decode(padBase64(segments[1]));
                    com.fasterxml.jackson.databind.JsonNode node = ObjectMapperFactory.createObjectMapper().readTree(payload);
                    com.fasterxml.jackson.databind.JsonNode sub = node.get("sub");
                    if (sub != null && sub.isTextual() && !sub.asText().isEmpty()) {
                        return new String[]{sub.asText(), "jwt"};
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through to mTLS / anonymous
        }
        try {
            java.util.List<org.mockserver.model.X509Certificate> chain = request.getClientCertificateChain();
            if (chain != null && !chain.isEmpty()) {
                String dn = chain.get(0).getSubjectDistinguishedName();
                String cn = extractCommonName(dn);
                if (cn != null && !cn.isEmpty()) {
                    return new String[]{cn, "mtls"};
                }
            }
        } catch (Throwable ignored) {
            // fall through to anonymous
        }
        return new String[]{"anonymous", "none"};
    }

    private static String padBase64(String segment) {
        int pad = segment.length() % 4;
        if (pad == 0) {
            return segment;
        }
        StringBuilder builder = new StringBuilder(segment);
        for (int i = pad; i < 4; i++) {
            builder.append('=');
        }
        return builder.toString();
    }

    private static String extractCommonName(String distinguishedName) {
        if (distinguishedName == null) {
            return null;
        }
        for (String part : distinguishedName.split(",")) {
            String trimmed = part.trim();
            if (trimmed.regionMatches(true, 0, "CN=", 0, 3)) {
                return trimmed.substring(3);
            }
        }
        return null;
    }

    /**
     * Handles GET /mockserver/logEntryBody?id=&lt;log entry id&gt;&amp;part=request|response: the log entry's request or
     * response in full, as the dashboard would show it untruncated (secrets redacted when redactSecretsInLog is on).
     * The dashboard caps bodies in its update frames and fetches a full one with this when asked.
     */
    private HttpResponse handleLogEntryBodyGet(HttpRequest request) {
        try (MockServerEventLog.LogRead ignored = mockServerLog.openRead()) {
            return logEntryBodyReadingLog(request);
        }
    }

    private HttpResponse logEntryBodyReadingLog(HttpRequest request) {
        String id = request.getFirstQueryStringParameter("id");
        String part = request.getFirstQueryStringParameter("part");
        if (isBlank(id) || !("request".equals(part) || "response".equals(part))) {
            return isBlank(id)
                ? jsonError(request, RequestErrors.required("the log entry body cannot be returned", "?id", "give the log entry's id"))
                : jsonError(request, RequestErrors.invalid("the log entry body cannot be returned", "?part", isBlank(part) ? "is required" : "is not request or response", "give part=request or part=response"));
        }
        CompletableFuture<LogEntry> found = new CompletableFuture<>();
        mockServerLog.retrieveLogEntryById(id, found::complete);
        try {
            LogEntry logEntry = found.get(configuration.maxFutureTimeoutInMillis(), MILLISECONDS);
            Object message = null;
            if (logEntry != null && "request".equals(part)) {
                RequestDefinition[] requests = logEntry.getHttpUpdatedRequests(configuration);
                message = requests.length > 0 ? requests[0] : null;
            } else if (logEntry != null) {
                message = logEntry.getHttpUpdatedResponse(configuration);
            }
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            if (message == null) {
                return jsonError(request, RequestErrors.notFound("no " + part + " is recorded for this log entry", "?id", null, "it may have been cleared or evicted from the event log; raise maxLogEntries to keep more"));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("request".equals(part) ? "httpRequest" : "httpResponse", message);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writeValueAsString(body), MediaType.JSON_UTF_8);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return jsonError(request, MockServerError.error(ErrorKind.INTERNAL_ERROR, "MockServer was interrupted while retrieving the log entry").build());
        } catch (java.util.concurrent.TimeoutException timeout) {
            return explainFailure(request, timeout);
        } catch (Exception | OutOfMemoryError e) {
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("failed to return a log entry's full body to the dashboard")
                        .setThrowable(org.mockserver.exception.ExceptionHandling.boundedFault(e))
                );
            }
            return jsonError(request, MockServerError.error(ErrorKind.INTERNAL_ERROR, "the log entry body could not be returned").build());
        }
    }

    /**
     * Handles GET /mockserver/audit — returns the most-recent control-plane audit
     * entries as a JSON array, newest first. Honours {@code ?limit=<n>} (default
     * 200, capped at 1000). Mirrors {@link #handleDriftGet(HttpRequest)}.
     */
    private HttpResponse handleAuditGet(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            int limit = 200;
            String limitParam = request.getFirstQueryStringParameter("limit");
            if (limitParam != null && !limitParam.isEmpty()) {
                try {
                    limit = Math.min(1000, Integer.parseInt(limitParam));
                } catch (NumberFormatException ignored) {
                    // use default
                }
            }
            List<org.mockserver.mock.audit.AuditEntry> entries = org.mockserver.mock.audit.AuditStore.getInstance().getRecent(limit);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(entries), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    @SuppressWarnings("rawtypes")
    private boolean validateSupportedFeatures(Expectation expectation, HttpRequest request, ResponseWriter responseWriter) {
        boolean valid = true;
        Action action = expectation.getAction();
        String NOT_SUPPORTED_MESSAGE = " is not supported by MockServer deployed as a WAR due to limitations in the JEE specification; use mockserver-netty to enable these features";
        if (action instanceof HttpResponse && ((HttpResponse) action).getConnectionOptions() != null) {
            valid = false;
            responseWriter.writeResponse(request, response("ConnectionOptions" + NOT_SUPPORTED_MESSAGE), true);
        } else if (action instanceof HttpObjectCallback) {
            valid = false;
            responseWriter.writeResponse(request, response("HttpObjectCallback" + NOT_SUPPORTED_MESSAGE), true);
        } else if (action instanceof HttpError) {
            valid = false;
            responseWriter.writeResponse(request, response("HttpError" + NOT_SUPPORTED_MESSAGE), true);
        }
        return valid;
    }

    public WebSocketClientRegistry getWebSocketClientRegistry() {
        return webSocketClientRegistry;
    }

    public RequestMatchers getRequestMatchers() {
        return requestMatchers;
    }

    /**
     * @return the recorded streams still open, kept only when {@code recordOpenStreamsOnStop} is on
     */
    public OpenRecordedStreams getOpenRecordedStreams() {
        return openRecordedStreams;
    }

    /**
     * @return the mocked LLM streams whose response entry is not yet logged
     */
    public org.mockserver.mock.action.http.OpenMockedStreams getOpenMockedStreams() {
        return openMockedStreams;
    }

    /**
     * End and record every recorded stream still open, waiting at most {@code timeoutMillis}; see {@code recordOpenStreamsOnStop}.
     */
    public void completeOpenRecordedStreams(long timeoutMillis) {
        // every stop path calls this first, so a mocked stream that the stop closes is logged as ended by it
        openMockedStreams.stopping();
        int notRecorded = openRecordedStreams.completeAllOnStop(timeoutMillis);
        if (notRecorded > 0 && mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("{} streamed response(s) still open at stop were not recorded in the {}ms a stop waits for them")
                    .setArguments(notRecorded, timeoutMillis)
            );
        }
    }

    public MockServerEventLog getMockServerLog() {
        return mockServerLog;
    }

    /**
     * Reconcile the running server's capacity-bounded subsystems with the {@link Configuration}
     * after it has been mutated (i.e. immediately after a {@code PUT /mockserver/configuration}).
     * <p>
     * Historically these properties were read exactly once, at construction: a PUT that changed
     * them was accepted, echoed back in the response and then silently ignored. This method closes
     * that gap in the two honest ways available:
     * <ul>
     *     <li><b>Resizable properties are resized in place</b> — {@code maxLogEntries} /
     *     {@code maxEventLogSizeInBytes} (event log deque), {@code maxExpectations} (expectation
     *     store) and {@code controlPlaneAuditMaxEntries} (audit ring). A shrink evicts immediately.
     *     {@code maxPendingDelayedResponses} and {@code maxQueuedTemplateActions} are re-read by the
     *     scheduler; a lower limit refuses new arrivals and never cancels admitted ones.</li>
     *     <li><b>Genuinely init-only properties are reported, not silently dropped</b> —
     *     {@code ringBufferSize} (the LMAX disruptor ring is a fixed power-of-two array sized at
     *     construction) and {@code maxWebSocketExpectations} (the local callback registries are
     *     built lazily exactly once). A WARN is logged when, and only when, the client EXPLICITLY
     *     supplied the property and its value DIFFERS from the value in force; the configuration
     *     field is then reset to the in-force value so a subsequent
     *     {@code GET /mockserver/configuration} reports the truth rather than a value the server is
     *     not using. The request still succeeds — a whole-blob PUT that echoes back unchanged
     *     values is unaffected and logs nothing.</li>
     * </ul>
     * <p>
     * The init-only check is driven by what the client actually sent ({@code suppliedConfiguration})
     * rather than by the resolved {@link Configuration} getters, because {@code ringBufferSize}
     * DERIVES from {@code maxLogEntries} when it is not set explicitly. Comparing resolved getters
     * would fire a confusing {@code ringBufferSize} warning at a client that only changed
     * {@code maxLogEntries}, and worse would pin {@code ringBufferSize} to a literal value, breaking
     * that derivation for good.
     *
     * @param suppliedConfiguration the properties the client actually sent, or {@code null} for a
     *                              programmatic update where no init-only reporting is wanted
     */
    public void applyConfigurationUpdate(ConfigurationDTO suppliedConfiguration) {
        mockServerLog.applyConfigurationCapacity();
        requestMatchers.applyConfigurationCapacity();
        org.mockserver.mock.audit.AuditStore.getInstance().setMaxSize(configuration.controlPlaneAuditMaxEntries());
        org.mockserver.llm.OpenAiResponsesStore.getInstance().setMaxSizeInBytes(configuration.maxOpenAiResponsesSizeInBytes());
        org.mockserver.cache.HeapShare.apply(configuration.openAPICacheHeapPercentage());
        if (scheduler != null) {
            scheduler.applyConfigurationCapacity();
        }

        if (suppliedConfiguration == null) {
            return;
        }
        reportInitOnlyProperties(suppliedConfiguration);
        if (extensionRegistry != null) {
            extensionRegistry.notifySettingsUpdated(configuration);
        }
    }

    private void reportInitOnlyProperties(ConfigurationDTO suppliedConfiguration) {
        Integer suppliedRingBufferSize = suppliedConfiguration.getRingBufferSize();
        int ringBufferSizeInForce = mockServerLog.getRingBufferSizeInForce();
        if (suppliedRingBufferSize != null && configuration.ringBufferSize() != ringBufferSizeInForce) {
            warnInitOnlyProperty("ringBufferSize", configuration.ringBufferSize(), ringBufferSizeInForce,
                "the log event ring buffer is a fixed-size array allocated when the server started");
            configuration.ringBufferSize(ringBufferSizeInForce);
        }
        String suppliedControlPlaneCorsAllowOrigin = suppliedConfiguration.getControlPlaneCorsAllowOrigin();
        if (suppliedControlPlaneCorsAllowOrigin != null && !suppliedControlPlaneCorsAllowOrigin.equals(configuration.controlPlaneCorsAllowOrigin())) {
            warnInitOnlyProperty("controlPlaneCorsAllowOrigin", "\"" + suppliedControlPlaneCorsAllowOrigin + "\"", "\"" + configuration.controlPlaneCorsAllowOrigin() + "\"",
                "it decides which web sites may use the control plane, so a request to the control plane cannot widen it");
        }
        String suppliedControlPlaneTrustedHostSuffixes = suppliedConfiguration.getControlPlaneTrustedHostSuffixes();
        if (suppliedControlPlaneTrustedHostSuffixes != null && !suppliedControlPlaneTrustedHostSuffixes.equals(configuration.controlPlaneTrustedHostSuffixes())) {
            warnInitOnlyProperty("controlPlaneTrustedHostSuffixes", "\"" + suppliedControlPlaneTrustedHostSuffixes + "\"", "\"" + configuration.controlPlaneTrustedHostSuffixes() + "\"",
                "it decides which web sites may use the control plane, so a request to the control plane cannot widen it");
        }
        ControlPlaneAuthenticationSettings basicInForce = controlPlaneAuthenticationSettings();
        Boolean suppliedBasicRequired = suppliedConfiguration.getControlPlaneBasicAuthenticationRequired();
        if (suppliedBasicRequired != null && !suppliedBasicRequired.equals(basicInForce.controlPlaneBasicAuthenticationRequired())) {
            warnInitOnlyProperty("controlPlaneBasicAuthenticationRequired", String.valueOf(suppliedBasicRequired), String.valueOf(basicInForce.controlPlaneBasicAuthenticationRequired()),
                "it decides who may use the control plane, so a request to the control plane cannot change it");
        }
        Boolean suppliedBasicAllowInsecure = suppliedConfiguration.getControlPlaneBasicAuthenticationAllowInsecure();
        if (suppliedBasicAllowInsecure != null && !suppliedBasicAllowInsecure.equals(basicInForce.controlPlaneBasicAuthenticationAllowInsecure())) {
            warnInitOnlyProperty("controlPlaneBasicAuthenticationAllowInsecure", String.valueOf(suppliedBasicAllowInsecure), String.valueOf(basicInForce.controlPlaneBasicAuthenticationAllowInsecure()),
                "it lets control plane passwords cross the network without TLS, so a request to the control plane cannot enable it");
        }
        String suppliedBasicUsersFile = suppliedConfiguration.getControlPlaneBasicAuthenticationUsersFile();
        if (suppliedBasicUsersFile != null && !suppliedBasicUsersFile.equals(basicInForce.controlPlaneBasicAuthenticationUsersFile())) {
            warnInitOnlyProperty("controlPlaneBasicAuthenticationUsersFile", "\"" + suppliedBasicUsersFile + "\"", "\"" + basicInForce.controlPlaneBasicAuthenticationUsersFile() + "\"",
                "it decides who may use the control plane, so a request to the control plane cannot change it");
        }
        warnIfInitOnlySecretSupplied("controlPlaneBasicAuthenticationCredentials", suppliedConfiguration.getControlPlaneBasicAuthenticationCredentials(),
            "it decides who may use the control plane, so a request to the control plane cannot change it");
        reportStartupOnlyControlPlaneTrust(suppliedConfiguration, basicInForce);
        warnIfInitOnlyValueSupplied("controlPlaneAuditEnabled", suppliedConfiguration.getControlPlaneAuditEnabled(), configuration.controlPlaneAuditEnabled(),
            "switching it off would hide the control plane changes that follow, so a request to the control plane cannot change it");
        warnIfInitOnlyPathSupplied("dashboardAnalyticsEndpoint", suppliedConfiguration.getDashboardAnalyticsEndpoint(), configuration.dashboardAnalyticsEndpoint(),
            "it decides where every dashboard viewer's browser sends usage events, so a request to the control plane cannot change it");
        if (suppliedConfiguration.llmApiKeyClearedForNewDestination() && mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                .setLogLevel(Level.WARN)
                .setMessageFormat("llmApiKey has been CLEARED because this update changed where the default LLM backend sends requests "
                    + "(llmBaseUrl, or llmProvider with no llmBaseUrl) without supplying llmApiKey, so the key held for the previous "
                    + "destination is never sent to the new one; supply llmApiKey again, in the same update as the destination, to use the backend"));
        }
        Boolean suppliedForwardProxyBlockPrivateNetworks = suppliedConfiguration.getForwardProxyBlockPrivateNetworks();
        if (suppliedForwardProxyBlockPrivateNetworks != null && !suppliedForwardProxyBlockPrivateNetworks.equals(configuration.forwardProxyBlockPrivateNetworks())) {
            warnInitOnlyProperty("forwardProxyBlockPrivateNetworks", String.valueOf(suppliedForwardProxyBlockPrivateNetworks), String.valueOf(configuration.forwardProxyBlockPrivateNetworks()),
                "it decides whether the server may send requests to private-network and cloud-metadata addresses, so a request to the control plane cannot widen it");
        }
        String suppliedForwardProxyAllowedHosts = suppliedConfiguration.getForwardProxyAllowedHosts();
        if (suppliedForwardProxyAllowedHosts != null && !suppliedForwardProxyAllowedHosts.equals(configuration.forwardProxyAllowedHosts())) {
            warnInitOnlyProperty("forwardProxyAllowedHosts", "\"" + suppliedForwardProxyAllowedHosts + "\"", "\"" + configuration.forwardProxyAllowedHosts() + "\"",
                "it decides where the server may send requests, so a request to the control plane cannot widen it");
        }
        String suppliedForwardProxyDeniedHosts = suppliedConfiguration.getForwardProxyDeniedHosts();
        if (suppliedForwardProxyDeniedHosts != null && !suppliedForwardProxyDeniedHosts.equals(configuration.forwardProxyDeniedHosts())) {
            warnInitOnlyProperty("forwardProxyDeniedHosts", "\"" + suppliedForwardProxyDeniedHosts + "\"", "\"" + configuration.forwardProxyDeniedHosts() + "\"",
                "it decides where the server may send requests, so a request to the control plane cannot widen it");
        }
        String suppliedProxyProtocolTrustedSources = suppliedConfiguration.getProxyProtocolTrustedSources();
        if (suppliedProxyProtocolTrustedSources != null && !suppliedProxyProtocolTrustedSources.equals(configuration.proxyProtocolTrustedSources())) {
            warnInitOnlyProperty("proxyProtocolTrustedSources", "\"" + suppliedProxyProtocolTrustedSources + "\"", "\"" + configuration.proxyProtocolTrustedSources() + "\"",
                "it decides which clients may name the destination and source of their connection in a PROXY protocol header, so a request to the control plane cannot widen it");
        }
        warnIfInitOnlyPathSupplied("noProxyHosts", suppliedConfiguration.getNoProxyHosts(), configuration.noProxyHosts(),
            "it decides which forwarded requests bypass the upstream proxy, so a request to the control plane cannot change it");
        Boolean suppliedTlsMutualAuthenticationAllowBundledCa = suppliedConfiguration.getTlsMutualAuthenticationAllowBundledCa();
        if (suppliedTlsMutualAuthenticationAllowBundledCa != null && !suppliedTlsMutualAuthenticationAllowBundledCa.equals(configuration.tlsMutualAuthenticationAllowBundledCa())) {
            warnInitOnlyProperty("tlsMutualAuthenticationAllowBundledCa", String.valueOf(suppliedTlsMutualAuthenticationAllowBundledCa), String.valueOf(configuration.tlsMutualAuthenticationAllowBundledCa()),
                "it lets mTLS trust client certificates anyone can create, so a request to the control plane cannot enable it");
        }
        String writesFiles = "it decides where the server writes files, so a request to the control plane cannot change it";
        warnIfInitOnlyPathSupplied("recordedBodyFilesDirectory", suppliedConfiguration.getRecordedBodyFilesDirectory(), configuration.recordedBodyFilesDirectory(), writesFiles);
        warnIfInitOnlyPathSupplied("auditLogFile", suppliedConfiguration.getAuditLogFile(), configuration.auditLogFile(), writesFiles);
        warnIfInitOnlyPathSupplied("persistedExpectationsPath", suppliedConfiguration.getPersistedExpectationsPath(), configuration.persistedExpectationsPath(), writesFiles);
        warnIfInitOnlyPathSupplied("persistedRecordedExpectationsPath", suppliedConfiguration.getPersistedRecordedExpectationsPath(), configuration.persistedRecordedExpectationsPath(), writesFiles);
        warnIfInitOnlyPathSupplied("persistedRecordedRequestsPath", suppliedConfiguration.getPersistedRecordedRequestsPath(), configuration.persistedRecordedRequestsPath(), writesFiles);
        warnIfInitOnlyPathSupplied("memoryUsageCsvDirectory", suppliedConfiguration.getMemoryUsageCsvDirectory(), configuration.memoryUsageCsvDirectory(), writesFiles);
        warnIfInitOnlyPathSupplied("directoryToSaveDynamicSSLCertificate", suppliedConfiguration.getDirectoryToSaveDynamicSSLCertificate(),
            org.mockserver.configuration.ServerTlsSettings.of(configuration).directoryToSaveDynamicSSLCertificate(),
            "it decides where the server writes certificate and private key files, so a request to the control plane cannot change it");
        warnIfInitOnlyPathSupplied("grpcProtocPath", suppliedConfiguration.getGrpcProtocPath(), configuration.grpcProtocPath(),
            "it names an executable the server runs, so a request to the control plane cannot change it");
        String suppliedStaticFilesDirectory = suppliedConfiguration.getStaticFilesDirectory();
        if (suppliedStaticFilesDirectory != null && !suppliedStaticFilesDirectory.equals(configuration.staticFilesDirectory())) {
            warnInitOnlyProperty("staticFilesDirectory", "\"" + suppliedStaticFilesDirectory + "\"", "\"" + configuration.staticFilesDirectory() + "\"",
                "it decides which server files a request can read, so a request to the control plane cannot change it");
        }
        String loadsJavaClasses = "it decides whether templates can load Java classes, so a request to the control plane cannot change it";
        warnIfInitOnlyPathSupplied("javascriptAllowedClasses", suppliedConfiguration.getJavascriptAllowedClasses(), configuration.javascriptAllowedClasses(), loadsJavaClasses);
        warnIfInitOnlyPathSupplied("javascriptDisallowedClasses", suppliedConfiguration.getJavascriptDisallowedClasses(), configuration.javascriptDisallowedClasses(), loadsJavaClasses);
        warnIfInitOnlyValueSupplied("velocityDisallowClassLoading", suppliedConfiguration.getVelocityDisallowClassLoading(), configuration.velocityDisallowClassLoading(), loadsJavaClasses);
        warnIfInitOnlyPathSupplied("customJsonUnitMatchersClass", suppliedConfiguration.getCustomJsonUnitMatchersClass(), configuration.customJsonUnitMatchersClass(),
            "it names a class the server loads and constructs, so a request to the control plane cannot change it");
        String readsExpectationFiles = "it names the files the server loads expectations from, and watches for changes, so a request to the control plane cannot change it";
        warnIfInitOnlyPathSupplied("initializationJsonPath", suppliedConfiguration.getInitializationJsonPath(), configuration.initializationJsonPath(), readsExpectationFiles);
        warnIfInitOnlyPathSupplied("initializationOpenAPIPath", suppliedConfiguration.getInitializationOpenAPIPath(), configuration.initializationOpenAPIPath(), readsExpectationFiles);
        String suppliedTemplateSystemValueAllowList = suppliedConfiguration.getTemplateSystemValueAllowList();
        if (suppliedTemplateSystemValueAllowList != null && !suppliedTemplateSystemValueAllowList.equals(configuration.templateSystemValueAllowList())) {
            warnInitOnlyProperty("templateSystemValueAllowList", "\"" + suppliedTemplateSystemValueAllowList + "\"", "\"" + configuration.templateSystemValueAllowList() + "\"",
                "it decides which environment variables and system properties templates can read, so a request to the control plane cannot widen it");
        }
        String suppliedExtensions = suppliedConfiguration.getExtensions();
        if (suppliedExtensions != null && !suppliedExtensions.equals(configuration.extensions())) {
            warnInitOnlyProperty("extensions", "\"" + suppliedExtensions + "\"", "\"" + configuration.extensions() + "\"",
                "extensions are trusted code loaded when the server starts, so a request to the control plane cannot add, remove or replace them");
        }
        Boolean suppliedExtensionScanning = suppliedConfiguration.getExtensionScanning();
        if (suppliedExtensionScanning != null && !suppliedExtensionScanning.equals(configuration.extensionScanning())) {
            warnInitOnlyProperty("extensionScanning", String.valueOf(suppliedExtensionScanning), String.valueOf(configuration.extensionScanning()),
                "extensions are trusted code loaded when the server starts, so a request to the control plane cannot load more");
        }
        Long suppliedExtensionStartTimeoutMillis = suppliedConfiguration.getExtensionStartTimeoutMillis();
        if (suppliedExtensionStartTimeoutMillis != null && !suppliedExtensionStartTimeoutMillis.equals(configuration.extensionStartTimeoutMillis())) {
            warnInitOnlyProperty("extensionStartTimeoutMillis", String.valueOf(suppliedExtensionStartTimeoutMillis), String.valueOf(configuration.extensionStartTimeoutMillis()),
                "extensions are started when the server starts");
        }
        Integer suppliedExtensionAdminMaxInFlight = suppliedConfiguration.getExtensionAdminMaxInFlight();
        if (suppliedExtensionAdminMaxInFlight != null && !suppliedExtensionAdminMaxInFlight.equals(configuration.extensionAdminMaxInFlight())) {
            warnInitOnlyProperty("extensionAdminMaxInFlight", String.valueOf(suppliedExtensionAdminMaxInFlight), String.valueOf(configuration.extensionAdminMaxInFlight()),
                "the extension admin route executor is built when the server starts");
        }
        Long suppliedExtensionAdminTimeoutMillis = suppliedConfiguration.getExtensionAdminTimeoutMillis();
        if (suppliedExtensionAdminTimeoutMillis != null && !suppliedExtensionAdminTimeoutMillis.equals(configuration.extensionAdminTimeoutMillis())) {
            warnInitOnlyProperty("extensionAdminTimeoutMillis", String.valueOf(suppliedExtensionAdminTimeoutMillis), String.valueOf(configuration.extensionAdminTimeoutMillis()),
                "the extension admin route executor is built when the server starts");
        }
        Integer suppliedExtensionListenerQueueSize = suppliedConfiguration.getExtensionListenerQueueSize();
        if (suppliedExtensionListenerQueueSize != null && !suppliedExtensionListenerQueueSize.equals(configuration.extensionListenerQueueSize())) {
            warnInitOnlyProperty("extensionListenerQueueSize", String.valueOf(suppliedExtensionListenerQueueSize), String.valueOf(configuration.extensionListenerQueueSize()),
                "the extension listener queues are created when the server starts");
        }
        Long suppliedExtensionListenerMaxBytes = suppliedConfiguration.getExtensionListenerMaxBytes();
        if (suppliedExtensionListenerMaxBytes != null && !suppliedExtensionListenerMaxBytes.equals(configuration.extensionListenerMaxBytes())) {
            warnInitOnlyProperty("extensionListenerMaxBytes", String.valueOf(suppliedExtensionListenerMaxBytes), String.valueOf(configuration.extensionListenerMaxBytes()),
                "the extension listener queues are created when the server starts");
        }
        Long suppliedExtensionHelperTimeoutMillis = suppliedConfiguration.getExtensionHelperTimeoutMillis();
        if (suppliedExtensionHelperTimeoutMillis != null && !suppliedExtensionHelperTimeoutMillis.equals(configuration.extensionHelperTimeoutMillis())) {
            warnInitOnlyProperty("extensionHelperTimeoutMillis", String.valueOf(suppliedExtensionHelperTimeoutMillis), String.valueOf(configuration.extensionHelperTimeoutMillis()),
                "extension template helpers are set up when the server starts");
        }
        Integer suppliedExtensionHelperMaxInFlight = suppliedConfiguration.getExtensionHelperMaxInFlight();
        if (suppliedExtensionHelperMaxInFlight != null && !suppliedExtensionHelperMaxInFlight.equals(configuration.extensionHelperMaxInFlight())) {
            warnInitOnlyProperty("extensionHelperMaxInFlight", String.valueOf(suppliedExtensionHelperMaxInFlight), String.valueOf(configuration.extensionHelperMaxInFlight()),
                "extension template helpers are set up when the server starts");
        }
        Integer suppliedExtensionDataPlaneMaxInFlight = suppliedConfiguration.getExtensionDataPlaneMaxInFlight();
        if (suppliedExtensionDataPlaneMaxInFlight != null && !suppliedExtensionDataPlaneMaxInFlight.equals(configuration.extensionDataPlaneMaxInFlight())) {
            warnInitOnlyProperty("extensionDataPlaneMaxInFlight", String.valueOf(suppliedExtensionDataPlaneMaxInFlight), String.valueOf(configuration.extensionDataPlaneMaxInFlight()),
                "the extension request filter and response transformer executor is built when the server starts");
        }
        Long suppliedExtensionDataPlaneTimeoutMillis = suppliedConfiguration.getExtensionDataPlaneTimeoutMillis();
        if (suppliedExtensionDataPlaneTimeoutMillis != null && !suppliedExtensionDataPlaneTimeoutMillis.equals(configuration.extensionDataPlaneTimeoutMillis())) {
            warnInitOnlyProperty("extensionDataPlaneTimeoutMillis", String.valueOf(suppliedExtensionDataPlaneTimeoutMillis), String.valueOf(configuration.extensionDataPlaneTimeoutMillis()),
                "the extension request filter and response transformer executor is built when the server starts");
        }
        Boolean suppliedLogRawNetworkTraffic = suppliedConfiguration.getLogRawNetworkTraffic();
        if (suppliedLogRawNetworkTraffic != null && !suppliedLogRawNetworkTraffic.equals(configuration.logRawNetworkTraffic())) {
            warnInitOnlyProperty("logRawNetworkTraffic", String.valueOf(suppliedLogRawNetworkTraffic), String.valueOf(configuration.logRawNetworkTraffic()),
                "it writes the traffic of every connection, credentials and bodies included, to the server's log, so a request to the control plane cannot change it");
        }
        String suppliedClusterVerifyFanInPeers = suppliedConfiguration.getClusterVerifyFanInPeers();
        if (suppliedClusterVerifyFanInPeers != null && !suppliedClusterVerifyFanInPeers.equals(configuration.clusterVerifyFanInPeers())) {
            warnInitOnlyProperty("clusterVerifyFanInPeers", "\"" + suppliedClusterVerifyFanInPeers + "\"", "\"" + configuration.clusterVerifyFanInPeers() + "\"",
                "the cluster peer authentication token is sent to every peer, so a request to the control plane cannot choose where it goes");
        }
        warnIfInitOnlySecretSupplied("clusterFanInPeerAuthToken", suppliedConfiguration.getClusterFanInPeerAuthToken(),
            "the cluster peer client reads the token once, when the server starts");
        warnIfInitOnlySecretSupplied("forwardCredentialHeadersByHost", suppliedConfiguration.getForwardCredentialHeadersByHost(),
            "it decides which upstream hosts are sent the credentials it names, and they are read once, when the server starts");
        warnIfInitOnlySecretSupplied("asyncKafkaSaslJaasConfig", suppliedConfiguration.getAsyncKafkaSaslJaasConfig(),
            "a JAAS configuration chooses which login module class the Kafka client loads, so a request to the control plane cannot set it");
        warnIfInitOnlyPathSupplied("asyncKafkaBootstrapServers", suppliedConfiguration.getAsyncKafkaBootstrapServers(), configuration.asyncKafkaBootstrapServers(),
            "every Kafka SASL credential is held by the server and is sent only to the Kafka brokers chosen at startup");
        String kafkaKeystoreReason = "a request to the control plane that could name a Kafka keystore or truststore could make the Kafka client read any keystore-format file the server can read";
        warnIfInitOnlyPathSupplied("asyncKafkaSslTruststoreLocation", suppliedConfiguration.getAsyncKafkaSslTruststoreLocation(), configuration.asyncKafkaSslTruststoreLocation(), kafkaKeystoreReason);
        warnIfInitOnlyPathSupplied("asyncKafkaSslKeystoreLocation", suppliedConfiguration.getAsyncKafkaSslKeystoreLocation(), configuration.asyncKafkaSslKeystoreLocation(), kafkaKeystoreReason);
        warnIfInitOnlySecretSupplied("asyncKafkaSslTruststorePassword", suppliedConfiguration.getAsyncKafkaSslTruststorePassword(), kafkaKeystoreReason);
        warnIfInitOnlySecretSupplied("asyncKafkaSslKeystorePassword", suppliedConfiguration.getAsyncKafkaSslKeystorePassword(), kafkaKeystoreReason);
        warnIfInitOnlySecretSupplied("asyncKafkaSslKeyPassword", suppliedConfiguration.getAsyncKafkaSslKeyPassword(), kafkaKeystoreReason);
        if (AsyncMqttSsl.isConfigured(configuration)) {
            warnIfInitOnlyPathSupplied("asyncMqttBrokerUrl", suppliedConfiguration.getAsyncMqttBrokerUrl(), configuration.asyncMqttBrokerUrl(),
                "while an MQTT SSL keystore or truststore setting (or the JVM's javax.net.ssl.keyStore) is set, the MQTT client certificate and truststore are only used with the MQTT broker chosen at startup");
        }
        String mqttKeystoreReason = "a request to the control plane that could name an MQTT keystore or truststore could make the MQTT client read any keystore-format file the server can read";
        warnIfInitOnlyPathSupplied("asyncMqttSslKeystoreLocation", suppliedConfiguration.getAsyncMqttSslKeystoreLocation(), configuration.asyncMqttSslKeystoreLocation(), mqttKeystoreReason);
        warnIfInitOnlyPathSupplied("asyncMqttSslKeystoreType", suppliedConfiguration.getAsyncMqttSslKeystoreType(), configuration.asyncMqttSslKeystoreType(), mqttKeystoreReason);
        warnIfInitOnlyPathSupplied("asyncMqttSslTruststoreLocation", suppliedConfiguration.getAsyncMqttSslTruststoreLocation(), configuration.asyncMqttSslTruststoreLocation(), mqttKeystoreReason);
        warnIfInitOnlyPathSupplied("asyncMqttSslTruststoreType", suppliedConfiguration.getAsyncMqttSslTruststoreType(), configuration.asyncMqttSslTruststoreType(), mqttKeystoreReason);
        warnIfInitOnlySecretSupplied("asyncMqttSslKeystorePassword", suppliedConfiguration.getAsyncMqttSslKeystorePassword(), mqttKeystoreReason);
        warnIfInitOnlySecretSupplied("asyncMqttSslTruststorePassword", suppliedConfiguration.getAsyncMqttSslTruststorePassword(), mqttKeystoreReason);
        Integer suppliedMaxWebSocketExpectations = suppliedConfiguration.getMaxWebSocketExpectations();
        if (suppliedMaxWebSocketExpectations != null && configuration.maxWebSocketExpectations() != maxWebSocketExpectationsInForce) {
            warnInitOnlyProperty("maxWebSocketExpectations", configuration.maxWebSocketExpectations(), maxWebSocketExpectationsInForce,
                "the local callback registries are sized once when first used");
            configuration.maxWebSocketExpectations(maxWebSocketExpectationsInForce);
        }
    }

    /**
     * Reconcile capacity-bounded subsystems with the {@link Configuration} after a programmatic
     * change, without init-only reporting. See {@link #applyConfigurationUpdate(ConfigurationDTO)}.
     */
    public void applyConfigurationUpdate() {
        applyConfigurationUpdate(null);
    }

    /**
     * Emit a single control-plane audit WARN when an incoming {@code PUT /mockserver/configuration}
     * would LOWER the server's TLS posture — the trust manager downgraded to trust-all ANY, mutual
     * (client-certificate) authentication turned off, outbound host-name verification turned off, or the
     * TLS key/certificate/CA material repointed. Control-plane authentication is off by default, so a
     * runtime downgrade would otherwise be silent; this makes it visible in the log/audit trail. It does
     * NOT block the change (that would be an init-only breaking change).
     * <p>
     * MUST be called BEFORE {@link ConfigurationDTO#applyTo(Configuration)} so {@code configuration} still
     * holds the pre-change ("old") values to compare the supplied ("new") values against.
     */
    public void warnIfLoweringTlsPosture(ConfigurationDTO supplied) {
        if (supplied == null) {
            return;
        }
        List<String> lowered = new ArrayList<>();
        // forward trust settings changed, which connections carrying forwardCredentialHeadersByHost credentials ignore
        List<String> credentialTrustUnchanged = new ArrayList<>();

        String suppliedTrust = supplied.getForwardProxyTLSX509CertificatesTrustManagerType();
        org.mockserver.socket.tls.ForwardProxyTLSX509CertificatesTrustManager currentTrust;
        try {
            currentTrust = configuration.forwardProxyTLSX509CertificatesTrustManagerType();
        } catch (RuntimeException ignore) {
            currentTrust = null;
        }
        if ("ANY".equalsIgnoreCase(suppliedTrust) && currentTrust != org.mockserver.socket.tls.ForwardProxyTLSX509CertificatesTrustManager.ANY) {
            lowered.add("forwardProxyTLSX509CertificatesTrustManagerType " + currentTrust + " -> ANY (upstream certificate validation disabled)");
        }
        if (suppliedTrust != null && !suppliedTrust.equalsIgnoreCase(String.valueOf(currentTrust))) {
            credentialTrustUnchanged.add("forwardProxyTLSX509CertificatesTrustManagerType");
        }
        String suppliedCustomTrust = supplied.getForwardProxyTLSCustomTrustX509Certificates();
        if (suppliedCustomTrust != null && !suppliedCustomTrust.equals(configuration.forwardProxyTLSCustomTrustX509Certificates())) {
            credentialTrustUnchanged.add("forwardProxyTLSCustomTrustX509Certificates");
        }
        if (Boolean.FALSE.equals(supplied.getTlsMutualAuthenticationRequired())
            && Boolean.TRUE.equals(configuration.tlsMutualAuthenticationRequired())) {
            lowered.add("tlsMutualAuthenticationRequired true -> false (client certificate no longer required)");
        }
        if (Boolean.FALSE.equals(supplied.getForwardProxyTLSHostnameVerificationEnabled())
            && Boolean.TRUE.equals(configuration.forwardProxyTLSHostnameVerificationEnabled())) {
            lowered.add("forwardProxyTLSHostnameVerificationEnabled true -> false (upstream host name no longer verified)");
        }
        if (supplied.getForwardProxyTLSHostnameVerificationEnabled() != null
            && !supplied.getForwardProxyTLSHostnameVerificationEnabled().equals(configuration.forwardProxyTLSHostnameVerificationEnabled())) {
            credentialTrustUnchanged.add("forwardProxyTLSHostnameVerificationEnabled");
        }
        if (!credentialTrustUnchanged.isEmpty() && org.mockserver.configuration.ForwardCredentialHeadersByHost.configuresTls(configuration.forwardCredentialHeadersByHost())
            && mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("control plane PUT /mockserver/configuration changed {}, which does not apply to the connections that carry forwardCredentialHeadersByHost credentials: they keep the forward TLS trust and host name verification in force when the server started")
                    .setArguments(String.join(" and ", credentialTrustUnchanged))
            );
        }
        addIfRepointed(lowered, "privateKeyPath", configuration.privateKeyPath(), supplied.getPrivateKeyPath());
        addIfRepointed(lowered, "x509CertificatePath", configuration.x509CertificatePath(), supplied.getX509CertificatePath());
        addIfRepointed(lowered, "certificateAuthorityCertificate", configuration.certificateAuthorityCertificate(), supplied.getCertificateAuthorityCertificate());
        addIfRepointed(lowered, "certificateAuthorityPrivateKey", configuration.certificateAuthorityPrivateKey(), supplied.getCertificateAuthorityPrivateKey());
        addIfRepointed(lowered, "tlsMutualAuthenticationCertificateChain", configuration.tlsMutualAuthenticationCertificateChain(), supplied.getTlsMutualAuthenticationCertificateChain());

        if (!lowered.isEmpty()) {
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("control plane PUT /mockserver/configuration changed TLS-sensitive configuration that lowers or alters security posture: {} — verify this was intended, especially as control plane authentication is disabled by default")
                        .setArguments(String.join("; ", lowered))
                );
            }
        }
    }

    /**
     * WARN at startup when the template class settings give templates any Java class, as one may read the environment
     * variables that hold the {@code forwardCredentialHeadersByHost} credentials.
     */
    private void warnIfTemplatesCanReadForwardCredentials() {
        if (!org.mockserver.configuration.ForwardCredentialHeadersByHost.isConfigured(configuration.forwardCredentialHeadersByHost())
            || !mockServerLogger.isEnabledForInstance(Level.WARN)) {
            return;
        }
        List<String> reasons = new ArrayList<>();
        if (isNotBlank(configuration.javascriptAllowedClasses())) {
            reasons.add("javascriptAllowedClasses is set");
        } else if (isNotBlank(configuration.javascriptDisallowedClasses())) {
            reasons.add("javascriptDisallowedClasses is a deny-list");
        }
        if (!Boolean.TRUE.equals(configuration.velocityDisallowClassLoading())) {
            reasons.add("velocityDisallowClassLoading is false");
        }
        if (!reasons.isEmpty()) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("forwardCredentialHeadersByHost credentials are in environment variables, and {}, so a template may reach a Java class that reads them; anyone who can create an expectation could then return them in a response, so leave javascriptAllowedClasses and javascriptDisallowedClasses unset and velocityDisallowClassLoading true, or check that no class allowed reaches the environment")
                    .setArguments(String.join(" and ", reasons))
            );
        }
    }

    private static void addIfRepointed(List<String> lowered, String name, String oldValue, String suppliedValue) {
        if (suppliedValue != null && !java.util.Objects.equals(suppliedValue, oldValue)) {
            lowered.add(name + " repointed (\"" + oldValue + "\" -> \"" + suppliedValue + "\")");
        }
    }

    /**
     * WARN that an init-only configuration property was supplied with a value that cannot take
     * effect on the running server, naming the value in force and how to actually apply the change.
     */
    private void warnInitOnlyProperty(String property, int suppliedValue, int valueInForce, String reason) {
        warnInitOnlyProperty(property, String.valueOf(suppliedValue), String.valueOf(valueInForce), reason);
    }

    /**
     * WARN for each control-plane JWT, OIDC, mTLS and authorization setting a PUT supplied with a value other than the
     * one in force: they decide who may use the control plane and what each user may do, so applyTo skips them.
     */
    private void reportStartupOnlyControlPlaneTrust(ConfigurationDTO supplied, ControlPlaneAuthenticationSettings inForce) {
        String whoMayUse = "it decides who may use the control plane, so a request to the control plane cannot change it";
        warnIfInitOnlyValueSupplied("controlPlaneTLSMutualAuthenticationRequired", supplied.getControlPlaneTLSMutualAuthenticationRequired(), inForce.controlPlaneTLSMutualAuthenticationRequired(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneTLSMutualAuthenticationCAChain", supplied.getControlPlaneTLSMutualAuthenticationCAChain(), inForce.controlPlaneTLSMutualAuthenticationCAChain(), whoMayUse);
        warnIfInitOnlyValueSupplied("controlPlaneJWTAuthenticationRequired", supplied.getControlPlaneJWTAuthenticationRequired(), inForce.controlPlaneJWTAuthenticationRequired(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneJWTAuthenticationJWKSource", supplied.getControlPlaneJWTAuthenticationJWKSource(), inForce.controlPlaneJWTAuthenticationJWKSource(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneJWTAuthenticationExpectedAudience", supplied.getControlPlaneJWTAuthenticationExpectedAudience(), inForce.controlPlaneJWTAuthenticationExpectedAudience(), whoMayUse);
        Object matchingClaimsInForce;
        try {
            matchingClaimsInForce = inForce.controlPlaneJWTAuthenticationMatchingClaims();
        } catch (RuntimeException unparseable) {
            matchingClaimsInForce = "(unparseable)";
        }
        warnIfInitOnlyValueSupplied("controlPlaneJWTAuthenticationMatchingClaims", supplied.getControlPlaneJWTAuthenticationMatchingClaims(), matchingClaimsInForce, whoMayUse);
        warnIfInitOnlyValueSupplied("controlPlaneJWTAuthenticationRequiredClaims", supplied.getControlPlaneJWTAuthenticationRequiredClaims(), inForce.controlPlaneJWTAuthenticationRequiredClaims(), whoMayUse);
        warnIfInitOnlyValueSupplied("controlPlaneOidcAuthenticationRequired", supplied.getControlPlaneOidcAuthenticationRequired(), inForce.controlPlaneOidcAuthenticationRequired(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneOidcIssuer", supplied.getControlPlaneOidcIssuer(), inForce.controlPlaneOidcIssuer(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneOidcJwksUri", supplied.getControlPlaneOidcJwksUri(), inForce.controlPlaneOidcJwksUri(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneOidcAudience", supplied.getControlPlaneOidcAudience(), inForce.controlPlaneOidcAudience(), whoMayUse);
        warnIfInitOnlyValueSupplied("controlPlaneOidcRequiredScopes", supplied.getControlPlaneOidcRequiredScopes(), inForce.controlPlaneOidcRequiredScopes(), whoMayUse);
        warnIfInitOnlyPathSupplied("controlPlaneOidcScopeClaim", supplied.getControlPlaneOidcScopeClaim(), inForce.controlPlaneOidcScopeClaim(), whoMayUse);
        String whatEachMayDo = "it decides what each control plane user may do, so a request to the control plane cannot change it";
        warnIfInitOnlyValueSupplied("controlPlaneAuthorizationEnabled", supplied.getControlPlaneAuthorizationEnabled(), inForce.controlPlaneAuthorizationEnabled(), whatEachMayDo);
        Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> scopeMappingInForce = inForce.controlPlaneScopeMapping();
        Map<String, org.mockserver.authentication.authorization.ControlPlaneRole> suppliedScopeMapping = supplied.getControlPlaneScopeMapping();
        if (suppliedScopeMapping != null && !suppliedScopeMapping.equals(scopeMappingInForce == null ? java.util.Collections.emptyMap() : scopeMappingInForce)) {
            warnInitOnlyProperty("controlPlaneScopeMapping", String.valueOf(suppliedScopeMapping), String.valueOf(scopeMappingInForce), whatEachMayDo);
        }
        Map<String, java.util.Set<String>> suppliedNamespaceMapping = supplied.getControlPlaneNamespaceMapping();
        if (suppliedNamespaceMapping != null) {
            Object namespaceMappingInForce;
            try {
                namespaceMappingInForce = inForce.controlPlaneNamespaceMapping();
            } catch (IllegalArgumentException malformed) {
                namespaceMappingInForce = "(malformed)";
            }
            if (!suppliedNamespaceMapping.equals(namespaceMappingInForce)) {
                warnInitOnlyProperty("controlPlaneNamespaceMapping", String.valueOf(suppliedNamespaceMapping), String.valueOf(namespaceMappingInForce), whatEachMayDo);
            }
        }
    }

    private void warnIfInitOnlyValueSupplied(String property, Object suppliedValue, Object valueInForce, String reason) {
        if (suppliedValue != null && !suppliedValue.equals(valueInForce)) {
            warnInitOnlyProperty(property, String.valueOf(suppliedValue), String.valueOf(valueInForce), reason);
        }
    }

    private void warnIfInitOnlyPathSupplied(String property, String suppliedValue, String valueInForce, String reason) {
        if (suppliedValue != null && !suppliedValue.equals(valueInForce)) {
            warnInitOnlyProperty(property, "\"" + suppliedValue + "\"", "\"" + valueInForce + "\"", reason);
        }
    }

    /**
     * Warns whenever a startup-only secret is supplied, whatever its value: warning only when it differed from the
     * value in force would let a caller confirm a guess at the secret.
     */
    private void warnIfInitOnlySecretSupplied(String property, String suppliedValue, String reason) {
        if (suppliedValue != null) {
            warnInitOnlyProperty(property, "(not shown)", "(not shown)", reason);
        }
    }

    private void warnInitOnlyProperty(String property, String suppliedValue, String valueInForce, String reason) {
        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
            mockServerLogger.logEvent(new LogEntry()
                .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                .setLogLevel(Level.WARN)
                .setMessageFormat(
                    property + " is fixed at startup and cannot be changed on a running server (" + reason + ") - "
                        + "the supplied value " + suppliedValue + " has been IGNORED and " + property + " remains "
                        + valueInForce + "; set it before the server starts (system property, environment variable "
                        + "or startup configuration) to change it"
                ));
        }
    }

    private void reportTrustedHostSuffixProblems() {
        String suffixes = configuration.controlPlaneTrustedHostSuffixes();
        logServerConfiguration(Level.ERROR, org.mockserver.cors.CORSOriginPolicy.trustedHostSuffixErrors(suffixes));
        logServerConfiguration(Level.WARN, org.mockserver.cors.CORSOriginPolicy.trustedHostSuffixWarnings(suffixes));
    }

    private void logServerConfiguration(Level level, List<String> messages) {
        if (mockServerLogger != null && mockServerLogger.isEnabledForInstance(level)) {
            for (String message : messages) {
                mockServerLogger.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(level)
                    .setMessageFormat("{}")
                    .setArguments(escapeControlCharactersForLog(message)));
            }
        }
    }

    /**
     * Set the high-level operating mode (SIMULATE/SPY/CAPTURE), the single behavioural
     * switch behind {@code PUT /mockserver/mode}. Records the mode so {@code GET /mockserver/mode}
     * round-trips it and toggles {@code attemptToProxyIfNoMatchingExpectation} to match. Shared
     * by the REST handler and the {@code set_operating_mode} MCP tool so there is one code path.
     *
     * @param mode the mode to apply (must not be null)
     * @return the applied mode
     */
    public MockMode setMode(MockMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("mode is required (one of SIMULATE, SPY, CAPTURE)");
        }
        this.mockMode = mode;
        configuration.attemptToProxyIfNoMatchingExpectation(mode.proxyUnmatchedRequests());
        return mode;
    }

    /**
     * Promote traffic already recorded by MockServer's forwarding/proxy mode into ACTIVE mock
     * expectations — the shared implementation behind {@code PUT /mockserver/recordings/promote}
     * and the {@code promote_recordings} MCP tool, so an agent can "record then mock" in one step.
     * Retrieves recorded {@code FORWARDED_REQUEST} exchanges matching the optional filter, redacts
     * secrets (per {@code redactionOptions}), optionally consolidates/parameterizes them into
     * reusable mocks (unlimited times), and ADDs them to the active expectation set.
     *
     * @param filter           optional request-matcher filter (null promotes all recorded traffic)
     * @param consolidate      when true, collapse duplicate exchanges into consolidated mocks;
     *                         when false, promote each recording verbatim (still unlimited times)
     * @param parameterize     when true (and consolidating), generalise volatile path/query/header/
     *                         body values so a single recorded id does not pin the mock
     * @param redactionOptions redaction options (null defaults to enabled with the default lists)
     * @return the activated expectations (with their assigned ids)
     */
    public List<Expectation> promoteRecordings(RequestDefinition filter, boolean consolidate, boolean parameterize, org.mockserver.imports.ImportRedaction.Options redactionOptions) {
        final RequestDefinition promoteFilter = filter != null ? filter : request();
        final String promoteCorrelationId = UUIDService.getNonSecureUUID();
        List<Expectation> recorded = awaitRetrieve(
            (Consumer<Consumer<List<Expectation>>>) consumer -> mockServerLog.retrieveRecordedExpectations(promoteFilter, consumer),
            promoteCorrelationId, promoteFilter instanceof HttpRequest ? (HttpRequest) promoteFilter : null
        );

        // Redact BEFORE consolidation so promoted mocks never carry captured credentials and so
        // responses that differed only in a secret can collapse together.
        org.mockserver.imports.ImportRedaction.Options promoteRedaction = redactionOptions != null ? redactionOptions : org.mockserver.imports.ImportRedaction.Options.enabled();
        if (!promoteRedaction.hasConfiguration()) {
            promoteRedaction.withConfiguration(configuration);
        }
        recorded = org.mockserver.imports.ImportRedaction.redact(recorded, promoteRedaction);
        // A promoted mock serves applications that call MockServer directly, with their own Host, so it must
        // not pin the upstream's Host (recordings and cassettes keep it to tell upstreams apart).
        recorded = recorded.stream()
            .map(recordedExpectation -> TransportHeaderFilter.withoutTransportHeaders(recordedExpectation, true))
            .collect(Collectors.toList());

        List<Expectation> produced;
        if (consolidate) {
            produced = RecordedExpectationPostProcessor.consolidate(recorded, parameterize);
        } else {
            produced = new ArrayList<>(recorded.size());
            for (Expectation recordedExpectation : recorded) {
                produced.add(new Expectation(
                    recordedExpectation.getHttpRequest(),
                    org.mockserver.matchers.Times.unlimited(),
                    org.mockserver.matchers.TimeToLive.unlimited(),
                    0
                ).thenRespond(recordedExpectation.getHttpResponse()));
            }
        }

        return add(produced.toArray(new Expectation[0]));
    }

    public Scheduler getScheduler() {
        return scheduler;
    }

    public String getUniqueLoopPreventionHeaderName() {
        return "x-forwarded-by";
    }

    public String getUniqueLoopPreventionHeaderValue() {
        return uniqueLoopPreventionHeaderValue;
    }

    /**
     * @param loopPreventionHeaderValues the values of a request's {@link #getUniqueLoopPreventionHeaderName()} header
     * @return whether a MockServer forwarded the request as a proxy, so no MockServer's control plane may serve it
     */
    public static boolean isForwardedByAMockServer(List<String> loopPreventionHeaderValues) {
        for (String value : loopPreventionHeaderValues) {
            if (value != null && value.startsWith(LOOP_PREVENTION_HEADER_VALUE_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    public void stop() {
        stop(true);
    }

    /**
     * @param resetAsyncApi whether to stop the process-wide AsyncAPI broker connections, which a constructor that
     *                      failed never started; every other step skips what was never created
     */
    private void stop(boolean resetAsyncApi) {
        try {
            // while the event loops still run and before the recorded-expectations file's last write
            completeOpenRecordedStreams(OpenRecordedStreams.STOP_WAIT_MILLIS);
            // after the drain, before the event log stops: a mocked stream still open would otherwise have no entry
            openMockedStreams.cutAllOnStop();
            // then, while the scheduler and event loops can still carry each pending call's 503
            stopDataPlaneHooks();
            if (extensionAdminRoutes != null) {
                extensionAdminRoutes.stop();
            }
            if (expectationFileSystemPersistence != null) {
                expectationFileSystemPersistence.stop();
            }
            if (recordedExpectationFileSystemPersistence != null) {
                recordedExpectationFileSystemPersistence.stop();
            }
            if (expectationFileWatcher != null) {
                expectationFileWatcher.stop();
            }
            if (memoryMonitoring != null) {
                memoryMonitoring.stop();
            }
            // Stop any active AsyncAPI broker connections (Kafka consumers, MQTT clients)
            // so they are not leaked on shutdown; no-op when the async module is absent
            // or nothing is loaded.
            if (resetAsyncApi) {
                org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance().reset();
            }
            if (clusterFanIn != null) {
                clusterFanIn.close();
            }
            Metrics.unregisterLiveStateReaders(registeredLiveStateReaders);
            if (requestMatchers != null) {
                CrossProtocolEventBus.getInstance().unregisterScenarioManager(requestMatchers.getScenarioManager());
            }
            synchronized (requestSenderLock) {
                requestSenderReleased = true;
                org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance().unregisterSender(installedRequestSender);
                org.mockserver.mock.drift.DriftAlertNotifier.getInstance().unregisterSender(installedRequestSender);
            }
            org.mockserver.mock.action.http.ServiceChaosRegistry.getInstance().unsetStateBackendStore(serviceChaosStore);
            org.mockserver.mock.action.http.TcpChaosRegistry.getInstance().unsetStateBackendStore(tcpChaosStore);
            org.mockserver.mock.action.http.GrpcChaosRegistry.getInstance().unsetStateBackendStore(grpcChaosStore);
            CrossProtocolEventBus.getInstance().unsetStateBackendStore(crossProtocolBusStore);
        } finally {
            try {
                mockServerLog.stop();
            } finally {
                try {
                    // after the event log drains, so exchanges still queued in its ring reach the archive before it closes
                    if (recordedRequestsFileSystemPersistence != null) {
                        recordedRequestsFileSystemPersistence.stop();
                    }
                } finally {
                    // G10 phase 2a: close the state backend (no-op for in-memory)
                    if (stateBackend != null) {
                        stateBackend.close();
                    }
                }
            }
        }
    }

    /**
     * Returns the pluggable state backend (G10 phase 2a). The default
     * implementation is in-memory with zero behaviour change.
     */
    public StateBackend getStateBackend() {
        return stateBackend;
    }

    // ---- Replay control-plane ----

    /**
     * Maximum body size (in bytes) allowed for a replayed request to prevent OOM.
     * Requests whose body exceeds this cap are rejected with 413 Payload Too Large.
     */
    private static final int REPLAY_MAX_BODY_SIZE = 10 * 1024 * 1024; // 10 MB

    /**
     * Run OpenAPI contract tests against a live service. The control-plane request body is a JSON
     * document containing:
     * <ul>
     *   <li>{@code spec} (or {@code specUrlOrPayload}) — required; a URL, file path, or inline JSON/YAML OpenAPI spec</li>
     *   <li>{@code baseUrl} — required; the base URL of the service under test e.g. {@code http://localhost:8080}</li>
     *   <li>{@code operationId} — optional; restricts the run to a single operation</li>
     * </ul>
     * <p>For each operation in the spec a representative example request is built, sent to the target
     * service (reusing the wired HTTP client via {@link #replayHandler}), and the response is validated
     * against the spec. A structured pass/fail-per-operation report is returned as JSON.</p>
     * <p>The same SSRF policy applied to the forward/replay path is enforced against the resolved target
     * host before any request is sent.</p>
     */
    private void handleContractTest(HttpRequest controlPlaneRequest, ResponseWriter responseWriter, CompletableFuture<Boolean> canHandle, boolean warDeployment) {
        try {
            if (replayHandler == null) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(NOT_IMPLEMENTED.code())
                    .withBody("{\"error\":\"contract testing is not available — no HTTP client has been wired\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            String body = controlPlaneRequest.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"request body is required — must be a JSON document with a \\\"spec\\\" (URL or inline spec) and a \\\"baseUrl\\\"\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            com.fasterxml.jackson.databind.JsonNode rootNode = ObjectMapperFactory.createObjectMapper().readTree(body);
            String spec = textOrNull(rootNode, "spec");
            if (isBlank(spec)) {
                spec = textOrNull(rootNode, "specUrlOrPayload");
            }
            String baseUrl = textOrNull(rootNode, "baseUrl");
            String operationIdFilter = textOrNull(rootNode, "operationId");

            if (isBlank(spec)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"request body must contain a \\\"spec\\\" — a URL, file path, or inline OpenAPI spec\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }
            if (isBlank(baseUrl)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"request body must contain a \\\"baseUrl\\\" — the base URL of the service under test\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            final java.net.URI target;
            try {
                target = new java.net.URI(baseUrl.trim());
            } catch (java.net.URISyntaxException e) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":" + jsonEncodeString("invalid baseUrl: " + e.getMessage()) + "}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }
            final String targetHost = target.getHost();
            if (isBlank(targetHost)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"baseUrl must include a host e.g. http://localhost:8080\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            // SSRF protection: validate the target host against the same policy enforced by the
            // normal forward and replay paths.
            try {
                InetAddressValidator.validateForwardTarget(configuration, targetHost);
            } catch (IllegalArgumentException blocked) {
                if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.WARN)
                            .setMessageFormat("contract test blocked by SSRF policy:{}")
                            .setArguments(blocked.getMessage())
                    );
                }
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(FORBIDDEN.code())
                    .withBody("{\"error\":" + jsonEncodeString("contract test blocked by SSRF policy: " + blocked.getMessage()) + "}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            final boolean https = "https".equalsIgnoreCase(target.getScheme());
            final int targetPort = target.getPort() != -1 ? target.getPort() : (https ? 443 : 80);
            final String contextPath = target.getRawPath() != null && !"/".equals(target.getRawPath())
                ? org.apache.commons.lang3.StringUtils.removeEnd(target.getRawPath(), "/") : "";
            final long timeoutMillis = configuration.maxSocketTimeoutInMillis();

            final String specRef = spec;

            // The contract-test run drives a per-operation loop, each iteration of which BLOCKS on the
            // wired async HTTP client (.get(timeoutMillis)). This must NOT run on the Netty event-loop
            // (worker) thread: because the outbound NettyHttpClient shares the same workerGroup, the
            // outbound I/O can be assigned to the very thread parked in .get() — self-deadlocking the
            // event loop — and even without that it holds the worker thread for the full
            // maxSocketTimeout × operationCount, starving every connection pinned to that thread.
            // Offload the entire run onto the scheduler's (non-I/O) executor and complete canHandle /
            // write the response from that worker, mirroring the async pattern of handleReplay.
            runOffTheEventLoop(() -> {
                try {
                    // HTTP sender: targets each example request at the service-under-test and blocks on
                    // the wired async HTTP client. Runs on the off-loop worker thread; no breakpoints apply.
                    java.util.function.Function<HttpRequest, HttpResponse> httpSender = exampleRequest -> {
                        HttpRequest outbound = exampleRequest
                            .withSocketAddress(targetHost, targetPort, https ? SocketAddress.Scheme.HTTPS : SocketAddress.Scheme.HTTP)
                            .withSecure(https)
                            .withHeader(HOST.toString(), targetPort == (https ? 443 : 80) ? targetHost : (targetHost + ":" + targetPort));
                        if (!contextPath.isEmpty()) {
                            String path = outbound.getPath() != null ? outbound.getPath().getValue() : "/";
                            outbound.withPath(contextPath + path);
                        }
                        try {
                            HttpResponse upstream = replayHandler.apply(outbound)
                                .get(timeoutMillis, MILLISECONDS);
                            return upstream != null ? upstream : response().withStatusCode(0);
                        } catch (Exception e) {
                            throw new RuntimeException("failed to send contract-test request to " + baseUrl + ": " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e);
                        }
                    };

                    List<org.mockserver.openapi.OpenApiContractTest.ContractTestResult> results =
                        new org.mockserver.openapi.OpenApiContractTest(mockServerLogger, configuration)
                            .runContractTests(specRef, baseUrl, operationIdFilter, httpSender);

                    int passed = 0;
                    for (org.mockserver.openapi.OpenApiContractTest.ContractTestResult result : results) {
                        if (result.isPassed()) {
                            passed++;
                        }
                    }
                    com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                    com.fasterxml.jackson.databind.node.ObjectNode reportNode = objectMapper.createObjectNode();
                    reportNode.put("baseUrl", baseUrl);
                    reportNode.put("totalOperations", results.size());
                    reportNode.put("passed", passed);
                    reportNode.put("failed", results.size() - passed);
                    // A run that exercised NO operation has verified nothing, so it must not report
                    // success - "passed == results.size()" is vacuously true for an empty result set,
                    // which silently passed a contract test whose operationId filter was typo'd or had
                    // gone stale against a renamed operation.
                    reportNode.put("allPassed", !results.isEmpty() && passed == results.size());
                    if (results.isEmpty()) {
                        reportNode.put("error", isNotBlank(operationIdFilter)
                            ? "no operation matched operationId \"" + operationIdFilter + "\" - nothing was verified"
                            : "the specification declares no operations to test - nothing was verified");
                    }
                    com.fasterxml.jackson.databind.node.ArrayNode resultsNode = reportNode.putArray("results");
                    for (org.mockserver.openapi.OpenApiContractTest.ContractTestResult result : results) {
                        com.fasterxml.jackson.databind.node.ObjectNode resultNode = resultsNode.addObject();
                        resultNode.put("operationId", result.getOperationId());
                        resultNode.put("method", result.getMethod());
                        resultNode.put("path", result.getPath());
                        resultNode.put("statusCodeReceived", result.getStatusCodeReceived());
                        resultNode.put("passed", result.isPassed());
                        com.fasterxml.jackson.databind.node.ArrayNode errorsNode = resultNode.putArray("validationErrors");
                        if (result.getValidationErrors() != null) {
                            for (String error : result.getValidationErrors()) {
                                errorsNode.add(error);
                            }
                        }
                    }

                    responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                        .withStatusCode(OK.code())
                        .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(reportNode), MediaType.JSON_UTF_8)), true);
                } catch (Exception e) {
                    if (!isClientError(e)) {
                        responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, unexpectedFailure(controlPlaneRequest, e)), true);
                    } else {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.ERROR)
                                .setHttpRequest(controlPlaneRequest)
                                .setMessageFormat("exception handling contract test request:{}error:{}")
                                .setArguments(controlPlaneRequest, e.getMessage())
                                .setThrowable(e)
                        );
                        responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                            .withStatusCode(BAD_REQUEST.code())
                            .withBody("{\"error\":" + jsonEncodeString(e.getMessage() != null ? e.getMessage() : "unknown error") + "}", MediaType.JSON_UTF_8)), true);
                    }
                } finally {
                    canHandle.complete(true);
                }
            });
            releaseCallerWhenOffloaded(canHandle, warDeployment);
        } catch (RejectedExecutionException stopping) {
            responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                .withStatusCode(SERVICE_UNAVAILABLE.code())
                .withBody("{\"error\":" + jsonEncodeString("unable to schedule contract test: " + stopping.getMessage()) + "}", MediaType.JSON_UTF_8)), true);
            canHandle.complete(true);
        } catch (Exception e) {
            if (!isClientError(e)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, unexpectedFailure(controlPlaneRequest, e)), true);
            } else {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setHttpRequest(controlPlaneRequest)
                        .setMessageFormat("exception handling contract test request:{}error:{}")
                        .setArguments(controlPlaneRequest, e.getMessage())
                        .setThrowable(e)
                );
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":" + jsonEncodeString(e.getMessage() != null ? e.getMessage() : "unknown error") + "}", MediaType.JSON_UTF_8)), true);
            }
            canHandle.complete(true);
        }
    }

    /**
     * Runs blocking control-plane work on the scheduler's executor, or inline on the calling thread when the scheduler
     * is synchronous and so has no executor (a caller that blocks for its response anyway).
     *
     * @throws RejectedExecutionException when the scheduler is shut down, so the work will never
     *                                                         run and the caller must answer the request itself
     */
    private void runOffTheEventLoop(Runnable work) {
        java.util.concurrent.ScheduledExecutorService executor = scheduler.getExecutorService();
        if (executor == null) {
            work.run();
        } else {
            Integer port = getPort();
            if (Scheduler.scheduleUnlessShutDown(executor, () -> {
                setPort(port);
                work.run();
            }, 0, java.util.concurrent.TimeUnit.MILLISECONDS) == null) {
                throw new RejectedExecutionException("MockServer is stopping");
            }
        }
    }

    /**
     * When runOffTheEventLoop hands work to the scheduler, that work writes the response, so the calling (event-loop)
     * thread is released at once instead of waiting for it, which would hold the loop for the whole run. A servlet
     * must keep waiting: it commits its response as soon as handle() returns.
     */
    private void releaseCallerWhenOffloaded(CompletableFuture<Boolean> canHandle, boolean warDeployment) {
        if (!warDeployment && scheduler.getExecutorService() != null) {
            canHandle.complete(true);
        }
    }

    private static final String EXTRACT_BODIES_PARAMETER = "extractBodiesLargerThan";
    private static final String FORWARD_UNMATCHED_TO_PARAMETER = "forwardUnmatchedTo";

    /**
     * Whether this request is a retrieve that writes recorded response bodies to files.
     */
    private static boolean writesRecordedBodyFiles(HttpRequest request) {
        return isNotBlank(request.getFirstQueryStringParameter(EXTRACT_BODIES_PARAMETER))
            && request.matches("PUT", PATH_PREFIX + "/retrieve", "/retrieve");
    }

    /**
     * Whether this request names an OpenAPI spec that handling it may load: a spec import or load-scenario
     * generation, or a request definition (an expectation, a verification, a retrieve, clear or promote filter, a
     * breakpoint matcher) given as an OpenAPI definition, which always carries a {@code specUrlOrPayload} field.
     */
    private static boolean mayLoadOpenAPISpec(HttpRequest request) {
        for (String route : OPENAPI_SPEC_PUT_ROUTES) {
            if (request.matches("PUT", PATH_PREFIX + route, route)) {
                return true;
            }
        }
        for (String route : REQUEST_DEFINITION_PUT_ROUTES) {
            if (request.matches("PUT", PATH_PREFIX + route, route)) {
                String body;
                try {
                    body = request.getBodyAsJsonOrXmlString();
                } catch (RuntimeException unreadable) {
                    // left to the route's own handling, which answers it
                    return false;
                }
                return body != null && body.contains("specUrlOrPayload");
            }
        }
        return false;
    }

    /**
     * Whether this request loads an AsyncAPI spec, which can wait for its brokers: up to about 6 seconds while a Kafka
     * broker is asked which topics it has, and for broker connections an earlier load left closing.
     */
    private static boolean loadsAsyncApiSpec(HttpRequest request) {
        return request.matches("PUT", PATH_PREFIX + "/asyncapi", "/asyncapi");
    }

    // reading and decoding a run's log entries blocks, so it runs on the scheduler, never on an event loop
    private CompletableFuture<HttpResponse> checkAgentRun(HttpRequest request, boolean warDeployment) {
        if (warDeployment) {
            try {
                return CompletableFuture.completedFuture(agentRunChecks.handle(request));
            } catch (Throwable throwable) {
                return CompletableFuture.failedFuture(throwable);
            }
        }
        CompletableFuture<HttpResponse> response = new CompletableFuture<>();
        try {
            // an Error is answered too, so the caller is never left waiting
            runOffTheEventLoop(() -> {
                try {
                    response.complete(agentRunChecks.handle(request));
                } catch (Throwable throwable) {
                    response.completeExceptionally(throwable);
                }
            });
        } catch (RejectedExecutionException stopping) {
            response.complete(MockServerError.error(ErrorKind.UNAVAILABLE, "the agent run check was not started, as MockServer is stopping")
                .fix("start MockServer again, then send the check again")
                .build()
                .toResponse(request, ErrorForm.JSON));
        }
        return response;
    }

    private void dispatchOffTheEventLoop(HttpRequest request, ResponseWriter responseWriter) {
        try {
            runOffTheEventLoop(() -> {
                try {
                    if (!dispatch(request, responseWriter, false)) {
                        responseWriter.writeResponse(request, NOT_FOUND);
                    }
                } catch (Throwable throwable) {
                    org.mockserver.responsewriter.ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
                }
            });
        } catch (Exception submitFailure) {
            if (!(submitFailure instanceof RejectedExecutionException)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setHttpRequest(request)
                        .setMessageFormat("exception offloading request:{}error:{}")
                        .setArguments(request, submitFailure.getMessage())
                        .setThrowable(submitFailure)
                );
            }
            writeError(request, responseWriter, MockServerError.error(ErrorKind.UNAVAILABLE, "MockServer is too busy or is stopping, so the request was not run").build());
        }
    }

    /**
     * What the 201 body of {@code PUT /mockserver/openapi} holds, chosen by its {@code responseBody} query parameter.
     */
    private enum OpenAPIImportResponseBody {
        EXPECTATIONS,
        IDS,
        COUNT;

        String parameterValue() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /**
         * Strict, as the parameter is new: when present it must have exactly one value, written exactly as one of
         * {@link #parameterValue()}; otherwise the message for a 400 is thrown.
         */
        static OpenAPIImportResponseBody fromQueryParameters(Parameters queryStringParameters) {
            if (queryStringParameters == null || !queryStringParameters.containsEntry("responseBody")) {
                return EXPECTATIONS;
            }
            List<String> values = queryStringParameters.getValues("responseBody");
            List<String> supported = Arrays.stream(values()).map(OpenAPIImportResponseBody::parameterValue).collect(Collectors.toList());
            if (values.size() != 1) {
                throw new IllegalArgumentException("\"responseBody\" parameter must be given once, got " + values.size() + " values " + values + ", only the following values are supported " + supported);
            }
            for (OpenAPIImportResponseBody responseBody : values()) {
                if (responseBody.parameterValue().equals(values.get(0))) {
                    return responseBody;
                }
            }
            throw new IllegalArgumentException("\"" + values.get(0) + "\" is not a valid value for \"responseBody\" parameter, only the following values are supported " + supported);
        }
    }

    /**
     * The {@code specKey} query parameter of {@code PUT /mockserver/openapi}, or {@code null} when absent; when present
     * it must have exactly one valid value, otherwise the message for a 400 is thrown.
     */
    private static String specKeyFromQueryParameters(Parameters queryStringParameters) {
        if (queryStringParameters == null || !queryStringParameters.containsEntry("specKey")) {
            return null;
        }
        List<String> values = queryStringParameters.getValues("specKey");
        if (values.size() != 1) {
            throw new IllegalArgumentException("\"specKey\" parameter must be given once, got " + values.size() + " values");
        }
        return OpenApiSyncPlanner.validateCallerSpecKey(values.get(0));
    }

    /**
     * Applies the {@code specKey} query parameter to the one spec of the request, and rejects a request in which two
     * specs share a key, as the second would prune the first; throws the message for a 400.
     */
    private static void applySpecKeys(OpenAPIExpectation[] openAPIExpectations, String querySpecKey) {
        if (querySpecKey != null) {
            if (openAPIExpectations.length != 1) {
                throw new IllegalArgumentException("\"specKey\" parameter names the namespace of one spec, but the request has " + openAPIExpectations.length + " specs, give each spec its own \"specKey\" field instead");
            }
            String bodySpecKey = openAPIExpectations[0].getSpecKey();
            if (bodySpecKey != null && !bodySpecKey.equals(querySpecKey)) {
                throw new IllegalArgumentException("\"specKey\" parameter \"" + querySpecKey + "\" does not match the \"specKey\" field \"" + bodySpecKey + "\" of the spec");
            }
            openAPIExpectations[0].withSpecKey(querySpecKey);
        }
        Set<String> specKeys = new java.util.HashSet<>();
        for (OpenAPIExpectation openAPIExpectation : openAPIExpectations) {
            String specKey = OpenApiSyncPlanner.validateCallerSpecKey(openAPIExpectation.getSpecKey());
            if (specKey != null && !specKeys.add(specKey)) {
                throw new IllegalArgumentException(OpenApiSyncPlanner.duplicateCallerSpecKeyMessage(specKey));
            }
        }
    }

    private void importOpenAPI(HttpRequest request, ResponseWriter responseWriter) {
        OpenAPIImportResponseBody responseBodyType;
        String querySpecKey;
        try {
            responseBodyType = OpenAPIImportResponseBody.fromQueryParameters(request.getQueryStringParameters());
            querySpecKey = specKeyFromQueryParameters(request.getQueryStringParameters());
        } catch (IllegalArgumentException iae) {
            // checked before any spec is parsed, so a bad value imports nothing
            writeOpenAPIImportBadRequest(request, responseWriter, iae);
            return;
        }
        try {
            List<Expectation> upsertedExpectations = new ArrayList<>();
            String requestBody = request.getBodyAsJsonOrXmlString();
            String contentType = request.getFirstHeader(CONTENT_TYPE.toString());
            if (contentType != null) {
                String baseType = contentType.split(";")[0].trim().toLowerCase();
                if ("application/yaml".equals(baseType) || "application/x-yaml".equals(baseType) || "text/yaml".equals(baseType)) {
                    requestBody = YamlToJsonConverter.convertYamlToJson(requestBody);
                }
            }
            com.fasterxml.jackson.databind.node.ArrayNode loadProblems = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            OpenAPIExpectation[] openAPIExpectations = getOpenAPIExpectationSerializer().deserializeArray(requestBody, false);
            try {
                applySpecKeys(openAPIExpectations, querySpecKey);
            } catch (IllegalArgumentException iae) {
                // checked before any spec is parsed, so a bad key imports nothing
                writeOpenAPIImportBadRequest(request, responseWriter, iae);
                return;
            }
            // one generated-example total for every spec in this request, not one each; every spec is built
            // before any is added, so a request that fails (for example on that total) adds nothing
            org.mockserver.openapi.examples.GenerationBudget importTotal = org.mockserver.openapi.examples.GenerationBudget.newImportTotal(configuration);
            // a refused request keeps none of the parses it cached
            WeightedLRUCache.discardingWhatIsAddedIfItFails(() -> {
                List<PreparedOpenAPIImport> preparedImports = new ArrayList<>();
                for (OpenAPIExpectation openAPIExpectation : openAPIExpectations) {
                    preparedImports.add(prepareOpenAPI(openAPIExpectation, importTotal));
                }
                for (int specIndex = 0; specIndex < openAPIExpectations.length; specIndex++) {
                    OpenAPIImport openAPIImport = applyOpenAPI(preparedImports.get(specIndex));
                    upsertedExpectations.addAll(openAPIImport.expectations());
                    for (OpenAPILoadProblems.Problem problem : openAPIImport.loadProblems()) {
                        problem.writeTo(loadProblems.addObject().put("specIndex", specIndex));
                    }
                }
                return null;
            });
            HttpResponse created = response().withStatusCode(CREATED.code());
            if (!loadProblems.isEmpty()) {
                created.withHeader(OPENAPI_LOAD_PROBLEMS_HEADER, String.valueOf(loadProblems.size()));
            }
            // the default body stays a bare array of expectations, which every client parses
            boolean includeLoadProblems = "true".equalsIgnoreCase(request.getFirstQueryStringParameter("includeLoadProblems"));
            if (includeLoadProblems || responseBodyType != OpenAPIImportResponseBody.EXPECTATIONS) {
                com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                com.fasterxml.jackson.databind.node.ObjectNode body = objectMapper.createObjectNode();
                switch (responseBodyType) {
                    case IDS:
                        com.fasterxml.jackson.databind.node.ArrayNode ids = body.putArray("ids");
                        upsertedExpectations.forEach(expectation -> ids.add(expectation.getId()));
                        break;
                    case COUNT:
                        body.put("count", upsertedExpectations.size());
                        break;
                    default:
                        body.set("expectations", objectMapper.readTree(getExpectationSerializer().serialize(upsertedExpectations)));
                        break;
                }
                if (includeLoadProblems) {
                    body.set("loadProblems", loadProblems);
                }
                created.withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(body), MediaType.JSON_UTF_8);
            } else {
                created.withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8);
            }
            responseWriter.writeResponse(request, created, true);
        } catch (IllegalArgumentException iae) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception handling request for open api expectation:{}error:{}")
                    .setArguments(request, iae.getMessage())
                    .setThrowable(iae)
            );
            String message = iae.getMessage() != null ? iae.getMessage() : "";
            responseWriter.writeResponse(
                request,
                BAD_REQUEST,
                (!message.startsWith(OPEN_API_LOAD_ERROR) ? OPEN_API_LOAD_ERROR + (isNotBlank(message) ? ", " : "") : "") + message,
                MediaType.create("text", "plain").toString()
            );
        } catch (Throwable throwable) {
            org.mockserver.responsewriter.ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }
    }

    private void writeOpenAPIImportBadRequest(HttpRequest request, ResponseWriter responseWriter, IllegalArgumentException iae) {
        mockServerLogger.logEvent(
            new LogEntry()
                .setLogLevel(Level.ERROR)
                .setMessageFormat("exception handling request for open api expectation:{}error:{}")
                .setArguments(request, iae.getMessage())
                .setThrowable(iae)
        );
        responseWriter.writeResponse(request, BAD_REQUEST, iae.getMessage(), MediaType.create("text", "plain").toString());
    }

    /**
     * Package-private test hook: invokes {@link #handleContractTest} directly so tests can observe
     * that the handler offloads its blocking per-operation work off the calling (event-loop) thread
     * rather than running it inline.
     */
    void handleContractTestForTest(HttpRequest controlPlaneRequest, ResponseWriter responseWriter, CompletableFuture<Boolean> canHandle) {
        handleContractTest(controlPlaneRequest, responseWriter, canHandle, false);
    }

    /**
     * Validate the recorded request/response traffic against a provided OpenAPI specification.
     *
     * <p>The control-plane request body is a JSON document with a {@code "spec"} field — a URL, file
     * path, or inline OpenAPI document. Each recorded request/response pair held in the event log is
     * located against the spec ({@link OpenApiTrafficValidator}), its request validated by the OpenAPI
     * request validator and its response by the OpenAPI response validator, and a structured report is
     * returned mirroring the {@code /contractTest} report shape (per-pair results, pass/fail counts,
     * {@code allPassed}).
     *
     * <p>When {@code spec} is a URL its host is checked against the same SSRF policy enforced by the
     * forward/replay/contract-test paths before the parser is allowed to fetch it.
     */
    private void handleTrafficValidate(HttpRequest controlPlaneRequest, ResponseWriter responseWriter, CompletableFuture<Boolean> canHandle, boolean warDeployment) {
        try {
            String body = controlPlaneRequest.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"request body is required — must be a JSON document with a \\\"spec\\\" (URL, file path, or inline OpenAPI spec)\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            com.fasterxml.jackson.databind.JsonNode rootNode = ObjectMapperFactory.createObjectMapper().readTree(body);
            String spec = textOrNull(rootNode, "spec");
            if (isBlank(spec)) {
                spec = textOrNull(rootNode, "specUrlOrPayload");
            }
            if (isBlank(spec)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":\"request body must contain a \\\"spec\\\" — a URL, file path, or inline OpenAPI spec\"}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
                return;
            }

            // SSRF protection: when the spec is fetched from an http(s) URL, validate its host against
            // the same policy enforced by the forward/replay/contract-test paths before the OpenAPI
            // parser is allowed to dereference it.
            if (org.mockserver.openapi.OpenAPIParser.isSpecUrl(spec)) {
                String specHost = null;
                try {
                    java.net.URI specUri = new java.net.URI(spec.trim());
                    String scheme = specUri.getScheme();
                    if (scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                        specHost = specUri.getHost();
                    }
                } catch (java.net.URISyntaxException ignore) {
                    // not a parseable URI — treat as a file path / inline payload, no host to validate
                }
                if (isNotBlank(specHost)) {
                    try {
                        InetAddressValidator.validateForwardTarget(configuration, specHost);
                    } catch (IllegalArgumentException blocked) {
                        if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setLogLevel(Level.WARN)
                                    .setMessageFormat("traffic validation spec fetch blocked by SSRF policy:{}")
                                    .setArguments(blocked.getMessage())
                            );
                        }
                        responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                            .withStatusCode(FORBIDDEN.code())
                            .withBody("{\"error\":" + jsonEncodeString("traffic validation spec fetch blocked by SSRF policy: " + blocked.getMessage()) + "}", MediaType.JSON_UTF_8)), true);
                        canHandle.complete(true);
                        return;
                    }
                }
            }

            final String specRef = spec;
            // Retrieve the recorded request/response pairs (async, via the event log) and then run the
            // OpenAPI traffic validation off the calling (event-loop) thread: buildOpenAPI may fetch a
            // remote spec URL (blocking I/O) and must not run on the worker event loop.
            mockServerLog.retrieveRequestResponses(null, pairs -> {
              try {
                runOffTheEventLoop(() -> {
                try {
                    List<org.apache.commons.lang3.tuple.Pair<HttpRequest, HttpResponse>> requestResponsePairs = new java.util.ArrayList<>();
                    for (LogEventRequestAndResponse pair : pairs) {
                        if (pair.getHttpRequest() != null && pair.getHttpResponse() != null) {
                            requestResponsePairs.add(org.apache.commons.lang3.tuple.Pair.of(pair.getHttpRequest(), pair.getHttpResponse()));
                        }
                    }

                    List<org.mockserver.openapi.OpenApiTrafficValidator.TrafficValidationResult> results =
                        new org.mockserver.openapi.OpenApiTrafficValidator(mockServerLogger, configuration)
                            .validate(specRef, requestResponsePairs);

                    int passed = 0;
                    for (org.mockserver.openapi.OpenApiTrafficValidator.TrafficValidationResult result : results) {
                        if (result.isPassed()) {
                            passed++;
                        }
                    }
                    com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
                    com.fasterxml.jackson.databind.node.ObjectNode reportNode = objectMapper.createObjectNode();
                    reportNode.put("totalRequests", results.size());
                    reportNode.put("passed", passed);
                    reportNode.put("failed", results.size() - passed);
                    reportNode.put("allPassed", passed == results.size());
                    com.fasterxml.jackson.databind.node.ArrayNode resultsNode = reportNode.putArray("results");
                    for (org.mockserver.openapi.OpenApiTrafficValidator.TrafficValidationResult result : results) {
                        com.fasterxml.jackson.databind.node.ObjectNode resultNode = resultsNode.addObject();
                        resultNode.put("method", result.getRequestMethod());
                        resultNode.put("path", result.getRequestPath());
                        resultNode.put("matchedOperation", result.getMatchedOperation());
                        resultNode.put("passed", result.isPassed());
                        com.fasterxml.jackson.databind.node.ArrayNode requestErrorsNode = resultNode.putArray("requestErrors");
                        if (result.getRequestErrors() != null) {
                            for (String error : result.getRequestErrors()) {
                                requestErrorsNode.add(error);
                            }
                        }
                        com.fasterxml.jackson.databind.node.ArrayNode responseErrorsNode = resultNode.putArray("responseErrors");
                        if (result.getResponseErrors() != null) {
                            for (String error : result.getResponseErrors()) {
                                responseErrorsNode.add(error);
                            }
                        }
                    }

                    responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                        .withStatusCode(OK.code())
                        .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(reportNode), MediaType.JSON_UTF_8)), true);
                } catch (Exception e) {
                    if (!isClientError(e)) {
                        responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, unexpectedFailure(controlPlaneRequest, e)), true);
                    } else {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.ERROR)
                                .setHttpRequest(controlPlaneRequest)
                                .setMessageFormat("exception handling traffic validation request:{}error:{}")
                                .setArguments(controlPlaneRequest, e.getMessage())
                                .setThrowable(e)
                        );
                        responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                            .withStatusCode(BAD_REQUEST.code())
                            .withBody("{\"error\":" + jsonEncodeString(e.getMessage() != null ? e.getMessage() : "unknown error") + "}", MediaType.JSON_UTF_8)), true);
                    }
                } finally {
                    canHandle.complete(true);
                }
                });
              } catch (Exception submitFailure) {
                // The offload itself failed. This runs on the disruptor consumer thread, outside the outer
                // try/catch, so complete canHandle here to avoid leaving the control-plane request hanging.
                // A RejectedExecutionException means MockServer is stopping: answered 503, not an error, and
                // its message (which names the executor and its pool sizes) is not returned.
                boolean stopping = submitFailure instanceof RejectedExecutionException;
                if (!stopping) {
                    mockServerLogger.logEvent(
                        new LogEntry()
                            .setLogLevel(Level.ERROR)
                            .setHttpRequest(controlPlaneRequest)
                            .setMessageFormat("exception offloading traffic validation request:{}error:{}")
                            .setArguments(controlPlaneRequest, submitFailure.getMessage())
                            .setThrowable(submitFailure)
                    );
                }
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(SERVICE_UNAVAILABLE.code())
                    .withBody("{\"error\":" + jsonEncodeString(stopping
                        ? "unable to schedule traffic validation: MockServer is stopping"
                        : "unable to schedule traffic validation: " + (submitFailure.getMessage() != null ? submitFailure.getMessage() : submitFailure.getClass().getSimpleName())) + "}", MediaType.JSON_UTF_8)), true);
                canHandle.complete(true);
              }
            });
            releaseCallerWhenOffloaded(canHandle, warDeployment);
        } catch (Exception e) {
            if (!isClientError(e)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, unexpectedFailure(controlPlaneRequest, e)), true);
            } else {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setHttpRequest(controlPlaneRequest)
                        .setMessageFormat("exception handling traffic validation request:{}error:{}")
                        .setArguments(controlPlaneRequest, e.getMessage())
                        .setThrowable(e)
                );
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                    .withStatusCode(BAD_REQUEST.code())
                    .withBody("{\"error\":" + jsonEncodeString(e.getMessage() != null ? e.getMessage() : "unknown error") + "}", MediaType.JSON_UTF_8)), true);
            }
            canHandle.complete(true);
        }
    }

    /**
     * Returns the text value of a JSON field, or {@code null} if the field is absent, null, or not textual.
     */
    private static String textOrNull(com.fasterxml.jackson.databind.JsonNode rootNode, String fieldName) {
        com.fasterxml.jackson.databind.JsonNode node = rootNode.get(fieldName);
        return node != null && !node.isNull() ? node.asText() : null;
    }

    /**
     * Re-issue a previously recorded/proxied request to its target and return
     * the upstream response. The payload is a standard {@code HttpRequest} JSON;
     * the target host/port is resolved from the {@code Host} header or the
     * explicit {@code socketAddress} field in the JSON (same rules as the
     * regular forward/proxy path).
     */
    private void handleReplay(HttpRequest controlPlaneRequest, ResponseWriter responseWriter, CompletableFuture<Boolean> canHandle) {
        try {
            if (replayHandler == null) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, MockServerError.error(ErrorKind.NOT_SUPPORTED, "replay is not available in this deployment").fix("replay requests from a MockServer started as a server or container, which can make outbound requests").build())), true);
                canHandle.complete(true);
                return;
            }

            String body = controlPlaneRequest.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, RequestErrors.invalid("invalid replay request", null, "the body is empty", "send the request to replay as JSON, with fields such as method, path and headers"))), true);
                canHandle.complete(true);
                return;
            }

            HttpRequest requestToReplay = getHttpRequestSerializer().deserialize(body);

            // Safety: enforce body-size cap on outbound request
            byte[] requestBody = requestToReplay.getBodyAsRawBytes();
            if (requestBody != null && requestBody.length > REPLAY_MAX_BODY_SIZE) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, MockServerError.error(ErrorKind.TOO_LARGE, "the request to replay is too large").fix("replay a request whose body is at most " + REPLAY_MAX_BODY_SIZE + " bytes").build())), true);
                canHandle.complete(true);
                return;
            }

            // SSRF protection: validate the target host against the same policy
            // enforced by the normal forward path (HttpForwardActionHandler).
            // Resolves the host from socketAddress (if set) or the Host header,
            // mirroring HttpRequest.socketAddressFromHostHeader().
            String replayTargetHost = resolveReplayTargetHost(requestToReplay);
            if (isNotBlank(replayTargetHost)) {
                try {
                    InetAddressValidator.validateForwardTarget(configuration, replayTargetHost);
                } catch (IllegalArgumentException blocked) {
                    if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                        mockServerLogger.logEvent(
                            new LogEntry()
                                .setLogLevel(Level.WARN)
                                .setHttpRequest(requestToReplay)
                                .setMessageFormat("replay blocked by SSRF policy:{}")
                                .setArguments(blocked.getMessage())
                        );
                    }
                    responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, forwardTargetRefused("the request was not replayed", blocked))), true);
                    canHandle.complete(true);
                    return;
                }
            }

            replayHandler.apply(requestToReplay)
                .orTimeout(configuration.maxSocketTimeoutInMillis(), MILLISECONDS)
                .whenComplete((upstreamResponse, throwable) -> {
                    try {
                        if (throwable != null) {
                            String errorMessage = throwable.getMessage() != null ? throwable.getMessage() : throwable.getClass().getSimpleName();
                            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                                mockServerLogger.logEvent(
                                    new LogEntry()
                                        .setLogLevel(Level.WARN)
                                        .setHttpRequest(requestToReplay)
                                        .setMessageFormat("exception replaying request:{}error:{}")
                                        .setArguments(requestToReplay, errorMessage)
                                        .setThrowable(throwable)
                                );
                            }
                            MockServerError failed = throwable instanceof java.util.concurrent.TimeoutException
                                ? MockServerError.error(ErrorKind.UPSTREAM_FAILED, "the replayed request got no response in time")
                                    .fix("check the upstream is running and reachable, or raise maxSocketTimeoutInMillis, now " + configuration.maxSocketTimeoutInMillis() + "ms").build()
                                : RequestErrors.upstreamFailed("the replayed request got no response", throwable, "check the upstream is running and reachable from MockServer");
                            responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, failed)), true);
                        } else {
                            // Return the upstream response wrapped in a JSON envelope
                            // so the dashboard can display it alongside the original request.
                            HttpResponse replayResponse = upstreamResponse != null ? upstreamResponse : response().withStatusCode(OK.code());

                            // Safety: enforce body-size cap on upstream response to prevent
                            // OOM from materializing + JSON-serializing an unbounded body.
                            byte[] responseBody = replayResponse.getBodyAsRawBytes();
                            if (responseBody != null && responseBody.length > REPLAY_MAX_BODY_SIZE) {
                                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, MockServerError.error(ErrorKind.UPSTREAM_FAILED, "the replayed request's response is too large to return").fix("replay a request whose response body is at most " + REPLAY_MAX_BODY_SIZE + " bytes").build())), true);
                                return;
                            }

                            String serializedResponse = getHttpResponseSerializer().serialize(replayResponse);
                            responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, response()
                                .withStatusCode(OK.code())
                                .withBody(serializedResponse, MediaType.JSON_UTF_8)), true);
                        }
                    } finally {
                        canHandle.complete(true);
                    }
                });
        } catch (Exception e) {
            if (!isClientError(e)) {
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, unexpectedFailure(controlPlaneRequest, e)), true);
            } else {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.ERROR)
                        .setHttpRequest(controlPlaneRequest)
                        .setMessageFormat("exception handling replay request:{}error:{}")
                        .setArguments(controlPlaneRequest, e.getMessage())
                        .setThrowable(e)
                );
                responseWriter.writeResponse(controlPlaneRequest, withDashboardCORS(controlPlaneRequest, jsonError(controlPlaneRequest, RequestErrors.fromException(ErrorKind.INVALID_REQUEST, "invalid replay request", e))), true);
            }
            canHandle.complete(true);
        }
    }

    /**
     * Resolve the target host from a replay request, using the same precedence
     * as {@link HttpRequest#socketAddressFromHostHeader()}: explicit
     * {@code socketAddress.host} first, then the {@code Host} header.
     */
    private static String resolveReplayTargetHost(HttpRequest request) {
        if (request.getSocketAddress() != null && request.getSocketAddress().getHost() != null) {
            return request.getSocketAddress().getHost();
        }
        String hostHeader = request.getFirstHeader(HOST.toString());
        if (isNotBlank(hostHeader)) {
            return HttpRequest.splitHostPort(hostHeader)[0];
        }
        return null;
    }

    /**
     * Arms record-and-forward of unmatched requests to {@code upstream} for the session — the
     * server-side half of the one-command record round-trip exposed via
     * {@code GET /mockserver/retrieve?type=RECORDED_EXPECTATIONS&forwardUnmatchedTo=<upstream>}.
     * <p>
     * {@code upstream} may be a bare {@code host}, {@code host:port}, or a full URL
     * ({@code http://host:port} / {@code https://host:port}). The host is SSRF-validated against the
     * same policy enforced by the normal forward and replay paths <em>before</em> any state is mutated.
     * On success the proxy-remote host/port and {@code attemptToProxyIfNoMatchingExpectation} flag are
     * set so that subsequent unmatched traffic is forwarded to the upstream and recorded.
     *
     * @return {@code null} on success, or a populated error {@link HttpResponse} (BAD_REQUEST / FORBIDDEN)
     * to return directly when the upstream is malformed or blocked by SSRF policy.
     */
    private HttpResponse enableRecordAndForward(String upstream, String logCorrelationId) {
        final String host;
        final int port;
        final boolean https;
        try {
            final String trimmed = upstream.trim();
            if (trimmed.contains("://")) {
                final java.net.URI uri = new java.net.URI(trimmed);
                host = uri.getHost();
                https = "https".equalsIgnoreCase(uri.getScheme());
                port = uri.getPort() != -1 ? uri.getPort() : (https ? 443 : 80);
            } else {
                final String[] hostPort = HttpRequest.splitHostPort(trimmed);
                host = hostPort[0];
                https = false;
                port = hostPort.length > 1 && isNotBlank(hostPort[1]) ? Integer.parseInt(hostPort[1]) : 80;
            }
        } catch (Exception parseError) {
            return RequestErrors.invalid("invalid forwardUnmatchedTo", "?forwardUnmatchedTo", "is not a host, host:port or URL", "give a value such as localhost:8080 or http://localhost:8080")
                .toResponse(null, ErrorForm.JSON);
        }
        if (isBlank(host)) {
            return RequestErrors.invalid("invalid forwardUnmatchedTo", "?forwardUnmatchedTo", "has no host", "give a value such as localhost:8080 or http://localhost:8080")
                .toResponse(null, ErrorForm.JSON);
        }

        // SSRF protection: validate the upstream host against the same policy enforced by the
        // normal forward and replay paths before mutating any configuration / connecting.
        try {
            InetAddressValidator.validateForwardTarget(configuration, host);
        } catch (IllegalArgumentException blocked) {
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setCorrelationId(logCorrelationId)
                        .setMessageFormat("record-and-forward blocked by SSRF policy:{}")
                        .setArguments(blocked.getMessage())
                );
            }
            return forwardTargetRefused("record-and-forward was not started", blocked).toResponse(null, ErrorForm.JSON);
        }

        configuration.proxyRemoteHost(host);
        configuration.proxyRemotePort(port);
        configuration.attemptToProxyIfNoMatchingExpectation(true);
        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setType(LogEntry.LogMessageType.INFO)
                    .setLogLevel(Level.INFO)
                    .setCorrelationId(logCorrelationId)
                    .setMessageFormat("enabled record-and-forward of unmatched requests to upstream " + host + ":" + port + (https ? " (https)" : ""))
            );
        }
        return null;
    }

    /**
     * JSON-encode a string value (with surrounding quotes) using Jackson so that
     * special characters (quotes, backslashes, newlines, control chars) are
     * properly escaped — replacing the naive {@code .replace("\"","'")} pattern.
     */
    private static String jsonEncodeString(String value) {
        try {
            return ObjectMapperFactory.createObjectMapper().writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // Fallback: manual minimal escaping (should never happen for a plain string)
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
        }
    }

    // ---- Lazy serializer getters ----

    private ExpectationIdSerializer getExpectationIdSerializer() {
        if (this.expectationIdSerializer == null) {
            this.expectationIdSerializer = new ExpectationIdSerializer(mockServerLogger);
        }
        return expectationIdSerializer;
    }

    private RequestDefinitionSerializer getRequestDefinitionSerializer() {
        if (this.requestDefinitionSerializer == null) {
            this.requestDefinitionSerializer = new RequestDefinitionSerializer(mockServerLogger);
        }
        return requestDefinitionSerializer;
    }

    private LogEventRequestAndResponseSerializer getHttpRequestResponseSerializer() {
        if (this.httpRequestResponseSerializer == null) {
            this.httpRequestResponseSerializer = new LogEventRequestAndResponseSerializer(mockServerLogger);
        }
        return httpRequestResponseSerializer;
    }

    private ExpectationSerializer getExpectationSerializer() {
        if (this.expectationSerializer == null) {
            this.expectationSerializer = new ExpectationSerializer(mockServerLogger, configuration);
        }
        return expectationSerializer;
    }

    private ExpectationSerializer getExpectationSerializerThatSerializesBodyDefault() {
        if (this.expectationSerializerThatSerializesBodyDefault == null) {
            this.expectationSerializerThatSerializesBodyDefault = new ExpectationSerializer(mockServerLogger, true, configuration);
        }
        return expectationSerializerThatSerializesBodyDefault;
    }

    private OpenAPIExpectationSerializer getOpenAPIExpectationSerializer() {
        if (this.openAPIExpectationSerializer == null) {
            this.openAPIExpectationSerializer = new OpenAPIExpectationSerializer(mockServerLogger, configuration);
        }
        return openAPIExpectationSerializer;
    }

    private ExpectationToJavaSerializer getExpectationToJavaSerializer() {
        if (this.expectationToJavaSerializer == null) {
            this.expectationToJavaSerializer = new ExpectationToJavaSerializer();
        }
        return expectationToJavaSerializer;
    }

    private ExpectationToJavaSerializer getRecordedExpectationToJavaSerializer() {
        if (this.recordedExpectationToJavaSerializer == null) {
            this.recordedExpectationToJavaSerializer = new ExpectationToJavaSerializer(false);
        }
        return recordedExpectationToJavaSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToJavaScriptSerializer getExpectationToJavaScriptSerializer() {
        if (this.expectationToJavaScriptSerializer == null) {
            this.expectationToJavaScriptSerializer = new org.mockserver.serialization.code.ExpectationToJavaScriptSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToJavaScriptSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToPythonSerializer getExpectationToPythonSerializer() {
        if (this.expectationToPythonSerializer == null) {
            this.expectationToPythonSerializer = new org.mockserver.serialization.code.ExpectationToPythonSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToPythonSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToGoSerializer getExpectationToGoSerializer() {
        if (this.expectationToGoSerializer == null) {
            this.expectationToGoSerializer = new org.mockserver.serialization.code.ExpectationToGoSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToGoSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToCSharpSerializer getExpectationToCSharpSerializer() {
        if (this.expectationToCSharpSerializer == null) {
            this.expectationToCSharpSerializer = new org.mockserver.serialization.code.ExpectationToCSharpSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToCSharpSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToRubySerializer getExpectationToRubySerializer() {
        if (this.expectationToRubySerializer == null) {
            this.expectationToRubySerializer = new org.mockserver.serialization.code.ExpectationToRubySerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToRubySerializer;
    }

    private org.mockserver.serialization.code.ExpectationToRustSerializer getExpectationToRustSerializer() {
        if (this.expectationToRustSerializer == null) {
            this.expectationToRustSerializer = new org.mockserver.serialization.code.ExpectationToRustSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToRustSerializer;
    }

    private org.mockserver.serialization.code.ExpectationToPhpSerializer getExpectationToPhpSerializer() {
        if (this.expectationToPhpSerializer == null) {
            this.expectationToPhpSerializer = new org.mockserver.serialization.code.ExpectationToPhpSerializer(getExpectationSerializerThatSerializesBodyDefault());
        }
        return expectationToPhpSerializer;
    }

    private org.mockserver.serialization.ExpectationExportSerializer getExpectationExportSerializer() {
        if (this.expectationExportSerializer == null) {
            this.expectationExportSerializer = new org.mockserver.serialization.ExpectationExportSerializer(mockServerLogger);
        }
        return expectationExportSerializer;
    }

    /**
     * Apply the opt-in recorded-expectation steps to a retrieved list of recorded expectations, in order:
     * {@code ?captureHeaders}, {@code ?repeatsAsScenarios}, consolidation ({@code ?consolidate} /
     * {@code ?parameterize}) or the {@code deduplicateRecordedExpectations} flag, secret redaction, then
     * {@code ?extractBodiesLargerThan}. With no option and every flag off the input list is returned unchanged.
     *
     * @param expectations the recorded expectations as retrieved from the event log
     * @return the post-processed list when the flag is on, otherwise the input list
     */
    private List<Expectation> postProcessRecordedExpectations(List<Expectation> expectations, HttpRequest request) {
        RecordedBodyFileExtractor bodyFileExtractor = recordedBodyFileExtractor(request);
        List<Expectation> processed = expectations;
        List<String> capturedHeaders = capturedHeaderNames(request);
        if (capturedHeaders != null) {
            processed = RecordedExpectationPostProcessor.captureHeaders(processed, capturedHeaders);
        }
        if ("true".equalsIgnoreCase(request.getFirstQueryStringParameter("repeatsAsScenarios"))) {
            processed = RecordedExpectationPostProcessor.sequenceRepeats(processed);
        }
        // Per-request opt-in overrides via query parameters take precedence over the
        // config-flag path: ?consolidate=true collapses recorded exchanges by request
        // shape into unlimited-times mocks (sequencing differing responses), and
        // ?parameterize=true additionally generalises volatile path/query/header/body
        // values. Default (neither param, flag off) keeps the historical verbatim output.
        boolean consolidateParam = "true".equalsIgnoreCase(request.getFirstQueryStringParameter("consolidate"));
        boolean parameterizeParam = "true".equalsIgnoreCase(request.getFirstQueryStringParameter("parameterize"));
        if (consolidateParam || parameterizeParam) {
            int inputCount = processed == null ? 0 : processed.size();
            processed = RecordedExpectationPostProcessor.consolidate(processed, parameterizeParam);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.INFO)
                        .setLogLevel(Level.INFO)
                        .setMessageFormat("consolidated recorded expectations from " + inputCount + " to " + processed.size())
                );
            }
        } else if (Boolean.TRUE.equals(configuration.deduplicateRecordedExpectations())) {
            int inputCount = processed == null ? 0 : processed.size();
            boolean templatizeValues = Boolean.TRUE.equals(configuration.templatizeRecordedValues());
            processed = RecordedExpectationPostProcessor.deduplicateAndTemplatize(processed, templatizeValues);
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.INFO)
                        .setLogLevel(Level.INFO)
                        .setMessageFormat("deduplicated and templatized recorded expectations from " + inputCount + " to " + processed.size())
                );
            }
        }
        if (Boolean.TRUE.equals(configuration.redactSecretsInRecordedExpectations()) && processed != null && !processed.isEmpty()) {
            Expectation[] redacted = new org.mockserver.fixture.FixtureRedactor(org.mockserver.fixture.FixtureRedactor.defaultSensitiveHeaders(), recordedExpectationBodyRedactFields())
                .redact(processed.toArray(new Expectation[0]), true);
            processed = new java.util.ArrayList<>(java.util.Arrays.asList(redacted));
            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setType(LogEntry.LogMessageType.INFO)
                        .setLogLevel(Level.INFO)
                        .setMessageFormat("redacted secrets in " + processed.size() + " recorded expectations")
                );
            }
        }
        // paged before extraction, which changes bodies but never membership, so only the returned page writes files
        processed = ExpectationFilter.fromControlPlaneRequest(request).page(processed);
        if (bodyFileExtractor != null) {
            processed = bodyFileExtractor.extract(processed);
        }
        return processed;
    }

    /**
     * The body field names {@code fixtureBodyRedactFields} names for this instance, trimmed, with empty entries dropped.
     */
    private List<String> recordedExpectationBodyRedactFields() {
        return org.mockserver.fixture.FixtureRedactor.parseBodyRedactFields(configuration.fixtureBodyRedactFields());
    }

    /**
     * The request header names given by {@code ?captureHeaders=a,b}, or {@code null} when the parameter is absent.
     * A present but empty parameter captures no headers.
     */
    private static List<String> capturedHeaderNames(HttpRequest request) {
        if (request.getQueryStringParameters() == null || !request.getQueryStringParameters().containsEntry("captureHeaders")) {
            return null;
        }
        List<String> names = new java.util.ArrayList<>();
        for (String value : request.getQueryStringParameters().getValues("captureHeaders")) {
            for (String name : value.split(",")) {
                if (isNotBlank(name)) {
                    names.add(name.trim());
                }
            }
        }
        return names;
    }

    /**
     * The extractor for {@code ?extractBodiesLargerThan=<bytes>}, or {@code null} when the parameter is absent.
     * Files are only ever written to the configured {@code recordedBodyFilesDirectory}.
     */
    private RecordedBodyFileExtractor recordedBodyFileExtractor(HttpRequest request) {
        String threshold = request.getFirstQueryStringParameter(EXTRACT_BODIES_PARAMETER);
        if (isBlank(threshold)) {
            return null;
        }
        long thresholdBytes;
        try {
            thresholdBytes = Long.parseLong(threshold.trim());
        } catch (NumberFormatException notANumber) {
            thresholdBytes = -1;
        }
        if (thresholdBytes < 0) {
            throw new IllegalArgumentException("\"" + threshold + "\" is not a valid value for \"extractBodiesLargerThan\" parameter, it must be a number of bytes greater than or equal to zero");
        }
        String directory = configuration.recordedBodyFilesDirectory();
        if (isBlank(directory)) {
            throw new IllegalArgumentException("\"extractBodiesLargerThan\" requires the recordedBodyFilesDirectory configuration property to name the directory recorded bodies are written to");
        }
        return new RecordedBodyFileExtractor(mockServerLogger, directory, thresholdBytes, configuration.maxFutureTimeoutInMillis());
    }

    /**
     * Build a HAR-shaped request/response list from a list of expectations.
     * Used by the OpenAPI/Postman/Bruno/HAR export branches on the
     * ACTIVE_EXPECTATIONS and RECORDED_EXPECTATIONS paths so all formats
     * share one conversion path. Expectations without an httpResponse
     * (forward / template / callback / error / LLM) are still included so
     * that the request side is exported.
     */
    private java.util.List<org.mockserver.model.LogEventRequestAndResponse> expectationsToLogEvents(java.util.List<Expectation> expectations) {
        java.util.List<org.mockserver.model.LogEventRequestAndResponse> result = new java.util.ArrayList<>(expectations.size());
        for (Expectation expectation : expectations) {
            org.mockserver.model.RequestDefinition req = expectation.getHttpRequest();
            if (!(req instanceof org.mockserver.model.HttpRequest)) {
                continue;
            }
            org.mockserver.model.LogEventRequestAndResponse pair = new org.mockserver.model.LogEventRequestAndResponse()
                .withHttpRequest((org.mockserver.model.HttpRequest) req);
            if (expectation.getHttpResponse() != null) {
                pair.withHttpResponse(expectation.getHttpResponse());
            }
            result.add(pair);
        }
        return result;
    }

    private VerificationSerializer getVerificationSerializer() {
        if (this.verificationSerializer == null) {
            this.verificationSerializer = new VerificationSerializer(mockServerLogger);
        }
        return verificationSerializer;
    }

    private VerificationSequenceSerializer getVerificationSequenceSerializer() {
        if (this.verificationSequenceSerializer == null) {
            this.verificationSequenceSerializer = new VerificationSequenceSerializer(mockServerLogger);
        }
        return verificationSequenceSerializer;
    }

    private SloCriteriaSerializer getSloCriteriaSerializer() {
        if (this.sloCriteriaSerializer == null) {
            this.sloCriteriaSerializer = new SloCriteriaSerializer(mockServerLogger);
        }
        return sloCriteriaSerializer;
    }

    private org.mockserver.serialization.LoadScenarioSerializer getLoadScenarioSerializer() {
        if (this.loadScenarioSerializer == null) {
            this.loadScenarioSerializer = new org.mockserver.serialization.LoadScenarioSerializer(mockServerLogger);
        }
        return loadScenarioSerializer;
    }

    private LogEntrySerializer getLogEntrySerializer() {
        if (this.logEntrySerializer == null) {
            this.logEntrySerializer = new LogEntrySerializer(mockServerLogger, configuration);
        }
        return logEntrySerializer;
    }

    private OpenAPIConverter getOpenAPIConverter() {
        if (this.openAPIConverter == null) {
            // pass the effective Configuration so generateRealisticExampleValues set on the
            // instance (including via PUT /mockserver/configuration) reaches ExampleBuilder
            this.openAPIConverter = new OpenAPIConverter(mockServerLogger, configuration);
        }
        return openAPIConverter;
    }

    private org.mockserver.serialization.har.HarConverter getHarConverter() {
        if (this.harConverter == null) {
            this.harConverter = new org.mockserver.serialization.har.HarConverter();
        }
        return harConverter;
    }

    private HttpRequestSerializer getHttpRequestSerializer() {
        if (this.httpRequestSerializer == null) {
            this.httpRequestSerializer = new HttpRequestSerializer(mockServerLogger);
        }
        return httpRequestSerializer;
    }

    private HttpResponseSerializer getHttpResponseSerializer() {
        if (this.httpResponseSerializer == null) {
            this.httpResponseSerializer = new HttpResponseSerializer(mockServerLogger);
        }
        return httpResponseSerializer;
    }

    private org.mockserver.serialization.curl.HttpRequestToCurlSerializer getHttpRequestToCurlSerializer() {
        if (this.httpRequestToCurlSerializer == null) {
            this.httpRequestToCurlSerializer = new org.mockserver.serialization.curl.HttpRequestToCurlSerializer(mockServerLogger);
        }
        return httpRequestToCurlSerializer;
    }

    /**
     * Render a list of recorded requests as cURL commands, one per request,
     * separated by a blank line.
     */
    private void writeCurlCommands(List<HttpRequest> requests, Writer writer) throws IOException {
        boolean written = false;
        for (HttpRequest request : requests) {
            String curl = getHttpRequestToCurlSerializer().toCurl(request);
            // a separator only follows text: a first command that renders empty is followed by none
            if (written) {
                writer.append(NEW_LINE).append(NEW_LINE);
            }
            writer.append(curl);
            written = written || !curl.isEmpty();
        }
        writer.append(NEW_LINE);
    }

    // ---- AsyncAPI control-plane ----

    private HttpResponse handleAsyncApiPut(HttpRequest request) {
        try {
            org.mockserver.async.AsyncApiControlPlaneRegistry registry = org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance();
            if (!registry.isAvailable()) {
                return jsonError(request, asyncApiUnavailable());
            }
            String body = request.getBodyAsText();
            if (body == null || body.isBlank()) {
                return jsonError(request, RequestErrors.invalid("invalid AsyncAPI load request", null, "the body is empty", "send an AsyncAPI document as JSON or YAML, or {\"spec\": ..., \"brokerConfig\": ...}"));
            }
            com.fasterxml.jackson.databind.JsonNode result = registry.load(body);
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            return response().withStatusCode(CREATED.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return jsonError(request, asyncApiRefusal("the AsyncAPI document could not be loaded", e, request.getBodyAsText()));
        }
    }

    // the control plane wraps what it refused once: its own refusal keeps its form, and a document it could not parse
    // says where, why and, as the caller sent it inline, which line
    private MockServerError asyncApiRefusal(String summary, Exception e, String body) {
        Throwable refusal = e instanceof IllegalArgumentException && e.getCause() != null ? e.getCause() : e;
        if (refusal instanceof MockServerErrorException) {
            return ((MockServerErrorException) refusal).getError();
        }
        if (refusal instanceof com.fasterxml.jackson.core.JsonProcessingException) {
            return RequestErrors.unparseableDocument(summary, (com.fasterxml.jackson.core.JsonProcessingException) refusal, asyncApiSpecText(body), configuration);
        }
        return RequestErrors.fromException(ErrorKind.INVALID_REQUEST, summary, refusal instanceof IllegalArgumentException ? refusal : e);
    }

    /**
     * The AsyncAPI document in {@code body} as the control plane parses it (trimmed, so parse positions match): the
     * body itself, or the text of its {@code spec} field when it is a JSON wrapper; null for a wrapper whose
     * {@code spec} is a JSON object, which the control plane re-serialises, so its positions are not the caller's.
     */
    static String asyncApiSpecText(String body) {
        if (body == null) {
            return null;
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) {
            try {
                com.fasterxml.jackson.databind.JsonNode wrapper = ObjectMapperFactory.createObjectMapper().readTree(trimmed);
                if (wrapper != null && wrapper.has("spec")) {
                    com.fasterxml.jackson.databind.JsonNode spec = wrapper.get("spec");
                    return spec.isTextual() ? spec.asText().trim() : null;
                }
            } catch (Exception notAWrapper) {
                // the control plane reads the whole body as the document
            }
        }
        return trimmed;
    }

    private HttpResponse handleAsyncApiHttpImport(HttpRequest request) {
        try {
            org.mockserver.async.AsyncApiControlPlaneRegistry registry = org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance();
            if (!registry.isAvailable()) {
                return jsonError(request, asyncApiUnavailable());
            }
            String body = request.getBodyAsText();
            if (body == null || body.isBlank()) {
                return jsonError(request, RequestErrors.invalid("invalid AsyncAPI import request", null, "the body is empty", "send an AsyncAPI document as JSON or YAML, or {\"spec\": ..., \"channelPathPrefix\": ...}"));
            }
            String expectationsJson = registry.generateHttpExpectations(body);
            List<Expectation> upsertedExpectations = add(getExpectationSerializer().deserializeArray(expectationsJson, false));
            return response().withStatusCode(CREATED.code())
                .withBody(getExpectationSerializer().serialize(upsertedExpectations), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            if (!isClientError(e)) {
                return unexpectedFailure(request, e);
            }
            return jsonError(request, asyncApiRefusal("the AsyncAPI document could not be imported as HTTP expectations", e, request.getBodyAsText()));
        }
    }

    /**
     * Answers an exception a text endpoint caught. A client error keeps the endpoint's {@code 400} with its prefixed
     * message (and its log entry, when it logged one: {@code clientErrorLog} carries that entry's format); anything
     * else is a fault in MockServer, answered {@code 500} with a generic message naming a correlation id and logged
     * with the stack trace.
     */
    private void writeEndpointFailure(HttpRequest request, ResponseWriter responseWriter, Exception exception, boolean clientError, LogEntry clientErrorLog, String summary) {
        if (!clientError) {
            writeError(request, responseWriter, fault(request, exception));
            return;
        }
        if (clientErrorLog != null) {
            mockServerLogger.logEvent(
                clientErrorLog
                    .setLogLevel(Level.ERROR)
                    .setArguments(request, exception.getMessage())
                    .setThrowable(exception)
            );
        }
        writeError(request, responseWriter, RequestErrors.fromException(ErrorKind.INVALID_REQUEST, summary, exception));
    }

    private void writeEndpointFailureAsText(HttpRequest request, ResponseWriter responseWriter, Exception exception, boolean clientError, LogEntry clientErrorLog, String clientErrorPrefix) {
        if (!clientError) {
            ControlPlaneFailureResponse.writeUnexpectedFailure(mockServerLogger, responseWriter, request, exception);
            return;
        }
        if (clientErrorLog != null) {
            mockServerLogger.logEvent(
                clientErrorLog
                    .setLogLevel(Level.ERROR)
                    .setArguments(request, exception.getMessage())
                    .setThrowable(exception)
            );
        }
        responseWriter.writeResponse(request, BAD_REQUEST, clientErrorPrefix + exception.getMessage(), MediaType.create("text", "plain").toString());
    }

    /**
     * A fault in MockServer caught by a JSON endpoint: {@code 500} with a generic message and a correlation id, logged
     * with the stack trace, so the exception's text never reaches the caller.
     */
    private HttpResponse unexpectedFailure(HttpRequest request, Throwable throwable) {
        return jsonError(request, fault(request, throwable));
    }

    // a count range no number of requests can be in would fail every verification, so it is the caller's mistake
    private static Verification withPossibleTimes(Verification verification) {
        VerificationTimes times = verification.getTimes();
        if (times.getAtLeast() != -1 && times.getAtMost() != -1 && times.getAtLeast() > times.getAtMost()) {
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_VERIFICATION, "incorrect verification json format")
                .problem(SchemaProblem.problem(SchemaProblem.Kind.RANGE, "atLeast is " + times.getAtLeast() + " but atMost is " + times.getAtMost())
                    .location("$.times").pointer("/times").hint("make atLeast no greater than atMost").build())
                .build());
        }
        return verification;
    }

    // logs a fault once with its stack trace; the error names only the correlation id it is logged under
    private MockServerError fault(HttpRequest request, Throwable throwable) {
        String logged = ControlPlaneFailureResponse.logUnexpectedFailure(mockServerLogger, request, throwable);
        return MockServerError.error(ErrorKind.INTERNAL_ERROR, "unexpected error processing request")
            .correlationId(logged.substring(ControlPlaneFailureResponse.UNEXPECTED_FAILURE_MESSAGE.length()))
            .build();
    }

    private static HttpResponse jsonError(HttpRequest request, MockServerError error) {
        return error.toResponse(request, ErrorForm.JSON);
    }

    // a JSON endpoint's client mistake in MockServer's own words, such as "'host' field is required"
    private static HttpResponse invalidJson(HttpRequest request, String summary, String message) {
        return jsonError(request, RequestErrors.described(summary, message));
    }

    // a JSON endpoint's failure: a client mistake is described, anything else is a fault
    private HttpResponse failedJson(HttpRequest request, String summary, Throwable throwable) {
        return isClientError(throwable) ? jsonError(request, RequestErrors.fromException(ErrorKind.INVALID_REQUEST, summary, throwable)) : unexpectedFailure(request, throwable);
    }

    private static void writeError(HttpRequest request, ResponseWriter responseWriter, MockServerError error) {
        responseWriter.writeResponse(request, error.toResponse(request, ErrorForm.TEXT), true);
    }

    /**
     * A descriptor set the caller sent that is not a valid {@code FileDescriptorSet}, does not resolve, or fails the
     * store's load-time validation; the store wraps the first two in a {@code GrpcException}.
     */
    private static final String GRPC_DESCRIPTOR_HINT = "send the binary FileDescriptorSet protoc writes with --descriptor_set_out and --include_imports";

    // MockServer's own descriptor check says which message or field is wrong; protobuf's parser text is not shown
    private static String descriptorProblem(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof org.mockserver.grpc.GrpcDescriptorValidationException && cause.getMessage() != null) {
                return cause.getMessage();
            }
        }
        return "the body is not a valid descriptor set, or a file it imports is not in it";
    }

    private static boolean isInvalidDescriptorSet(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof com.google.protobuf.InvalidProtocolBufferException
                || cause instanceof com.google.protobuf.Descriptors.DescriptorValidationException
                || cause instanceof org.mockserver.grpc.GrpcDescriptorValidationException) {
                return true;
            }
        }
        return false;
    }

    private HttpResponse handleAsyncApiGet(HttpRequest request) {
        try {
            org.mockserver.async.AsyncApiControlPlaneRegistry registry = org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance();
            if (!registry.isAvailable()) {
                return jsonError(request, asyncApiUnavailable());
            }
            com.fasterxml.jackson.databind.JsonNode result = registry.status();
            com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /**
     * Build {@link org.mockserver.imports.ImportRedaction.Options} from the
     * {@code PUT /mockserver/import} query parameters:
     * <ul>
     *     <li>{@code redactSensitiveData} — boolean, defaults to {@code true}; when
     *     {@code false} the import is kept verbatim (redaction disabled).</li>
     *     <li>{@code additionalRedactedHeaders} — comma-separated extra header names
     *     to redact on top of the defaults.</li>
     *     <li>{@code additionalRedactedBodyFields} — comma-separated extra JSON body
     *     field names to redact on top of the defaults.</li>
     * </ul>
     */
    private org.mockserver.imports.ImportRedaction.Options buildImportRedactionOptions(HttpRequest request) {
        String redactSensitiveData = request.getFirstQueryStringParameter("redactSensitiveData");
        boolean enabled = !"false".equalsIgnoreCase(redactSensitiveData);
        org.mockserver.imports.ImportRedaction.Options options = enabled
            ? org.mockserver.imports.ImportRedaction.Options.enabled()
            : org.mockserver.imports.ImportRedaction.Options.disabled();
        options.withAdditionalSensitiveHeaders(splitCommaSeparated(request.getFirstQueryStringParameter("additionalRedactedHeaders")));
        options.withAdditionalSensitiveBodyFields(splitCommaSeparated(request.getFirstQueryStringParameter("additionalRedactedBodyFields")));
        return options.withConfiguration(configuration);
    }

    private static List<String> splitCommaSeparated(String value) {
        if (value == null || value.trim().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>();
        for (String part : value.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private HttpResponse handlePactVerify(HttpRequest request) {
        try {
            String body = request.getBodyAsText();
            if (body == null || body.isBlank()) {
                return jsonError(request, RequestErrors.invalid("invalid Pact verification request", null, "the body is empty", "send the Pact contract, as JSON, to verify"));
            }
            org.mockserver.mock.pact.PactVerifier verifier = new org.mockserver.mock.pact.PactVerifier();
            org.mockserver.mock.pact.PactVerifier.PactVerificationResult result = verifier.verify(body, requestMatchers);
            if (result.isVerified()) {
                return response().withStatusCode(ACCEPTED.code())
                    .withBody(result.toJson(), MediaType.JSON_UTF_8);
            } else {
                return response().withStatusCode(NOT_ACCEPTABLE.code())
                    .withBody(result.toJson(), MediaType.JSON_UTF_8);
            }
        } catch (Exception e) {
            return failedJson(request, "the Pact contract could not be verified", e);
        }
    }

    private HttpResponse handleAsyncApiVerify(HttpRequest request) {
        try {
            org.mockserver.async.AsyncApiControlPlaneRegistry registry = org.mockserver.async.AsyncApiControlPlaneRegistry.getInstance();
            if (!registry.isAvailable()) {
                return jsonError(request, asyncApiUnavailable());
            }
            String body = request.getBodyAsText();
            if (body == null || body.isBlank()) {
                return jsonError(request, RequestErrors.invalid("invalid AsyncAPI verification request", null, "the body is empty", "send the messages to verify, as the REST API specification describes"));
            }
            String result = registry.verify(body);
            if (isEmpty(result)) {
                return response().withStatusCode(ACCEPTED.code());
            } else {
                return response().withStatusCode(NOT_ACCEPTABLE.code())
                    .withBody(result, MediaType.create("text", "plain"));
            }
        } catch (Exception e) {
            return failedJson(request, "the async messages could not be verified", e);
        }
    }

    // --- breakpoint matcher control endpoints ---

    private HttpResponse handleBreakpointMatcherRegister(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return invalidJson(request, "invalid breakpoint matcher", "request body is required with 'httpRequest' and 'phases' fields");
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);

            // validate httpRequest
            com.fasterxml.jackson.databind.JsonNode httpRequestNode = node.get("httpRequest");
            if (httpRequestNode == null || httpRequestNode.isNull() || httpRequestNode.isMissingNode()
                || (httpRequestNode.isObject() && httpRequestNode.isEmpty())) {
                return invalidJson(request, "invalid breakpoint matcher", "'httpRequest' field is required and must not be empty");
            }

            // validate phases
            com.fasterxml.jackson.databind.JsonNode phasesNode = node.get("phases");
            if (phasesNode == null || phasesNode.isNull() || phasesNode.isMissingNode() || !phasesNode.isArray() || phasesNode.isEmpty()) {
                return invalidJson(request, "invalid breakpoint matcher", "'phases' field is required and must be a non-empty array");
            }

            java.util.Set<org.mockserver.mock.breakpoint.BreakpointPhase> phases = java.util.EnumSet.noneOf(org.mockserver.mock.breakpoint.BreakpointPhase.class);
            for (com.fasterxml.jackson.databind.JsonNode phaseElement : phasesNode) {
                String phaseName = phaseElement.asText(null);
                if (isBlank(phaseName)) {
                    return invalidJson(request, "invalid breakpoint matcher", "each element in 'phases' must be a non-empty string");
                }
                try {
                    phases.add(org.mockserver.mock.breakpoint.BreakpointPhase.valueOf(phaseName));
                } catch (IllegalArgumentException e) {
                    return jsonError(request, RequestErrors.invalid("invalid breakpoint matcher", "$.phases", "names a phase that does not exist, \"" + phaseName + "\"",
                        "give phases from " + java.util.Arrays.toString(org.mockserver.mock.breakpoint.BreakpointPhase.values())));
                }
            }

            // deserialize the request matcher
            RequestDefinition requestMatcher = getRequestDefinitionSerializer().deserialize(objectMapper.writeValueAsString(httpRequestNode));

            // clientId is REQUIRED — breakpoints are always dispatched over the callback WS
            com.fasterxml.jackson.databind.JsonNode clientIdNode = node.get("clientId");
            String clientId = (clientIdNode != null && !clientIdNode.isNull() && clientIdNode.isTextual())
                ? clientIdNode.asText(null) : null;
            if (clientId == null || clientId.isBlank()) {
                return invalidJson(request, "invalid breakpoint matcher", "'clientId' field is required (must be the callback WebSocket client id)");
            }

            // optional skipCount — conditional (Nth-hit) breakpoint: do not pause
            // on the first skipCount matching hits; absent/null => pause every time.
            com.fasterxml.jackson.databind.JsonNode skipCountNode = node.get("skipCount");
            Integer skipCount = null;
            if (skipCountNode != null && !skipCountNode.isNull() && !skipCountNode.isMissingNode()) {
                if (!skipCountNode.isIntegralNumber() || !skipCountNode.canConvertToInt() || skipCountNode.asInt() < 0) {
                    return invalidJson(request, "invalid breakpoint matcher", "'skipCount' must be a non-negative integer");
                }
                int sc = skipCountNode.asInt();
                skipCount = sc > 0 ? sc : null;
            }

            // optional maxHits — one-shot / bounded breakpoint: after the breakpoint has
            // paused maxHits times it auto-deregisters and stops intercepting. maxHits=1 is
            // a one-shot breakpoint; absent/null => never auto-deregister (legacy behaviour).
            com.fasterxml.jackson.databind.JsonNode maxHitsNode = node.get("maxHits");
            Integer maxHits = null;
            if (maxHitsNode != null && !maxHitsNode.isNull() && !maxHitsNode.isMissingNode()) {
                if (!maxHitsNode.isIntegralNumber() || !maxHitsNode.canConvertToInt() || maxHitsNode.asInt() < 1) {
                    return invalidJson(request, "invalid breakpoint matcher", "'maxHits' must be a positive integer");
                }
                maxHits = maxHitsNode.asInt();
            }

            // optional response-content conditions — RESPONSE-phase only: pause only when
            // the response status code falls within [responseStatusCodeMin, responseStatusCodeMax]
            // (inclusive) and/or the response body matches the responseBodyContains regex.
            // Absent => pause regardless of response content (legacy behaviour).
            Integer responseStatusCodeMin = null;
            com.fasterxml.jackson.databind.JsonNode minNode = node.get("responseStatusCodeMin");
            if (minNode != null && !minNode.isNull() && !minNode.isMissingNode()) {
                if (!minNode.isIntegralNumber() || !minNode.canConvertToInt()) {
                    return invalidJson(request, "invalid breakpoint matcher", "'responseStatusCodeMin' must be an integer");
                }
                responseStatusCodeMin = minNode.asInt();
            }
            Integer responseStatusCodeMax = null;
            com.fasterxml.jackson.databind.JsonNode maxNode = node.get("responseStatusCodeMax");
            if (maxNode != null && !maxNode.isNull() && !maxNode.isMissingNode()) {
                if (!maxNode.isIntegralNumber() || !maxNode.canConvertToInt()) {
                    return invalidJson(request, "invalid breakpoint matcher", "'responseStatusCodeMax' must be an integer");
                }
                responseStatusCodeMax = maxNode.asInt();
            }
            if (responseStatusCodeMin != null && responseStatusCodeMax != null && responseStatusCodeMin > responseStatusCodeMax) {
                return invalidJson(request, "invalid breakpoint matcher", "'responseStatusCodeMin' must not be greater than 'responseStatusCodeMax'");
            }
            String responseBodyContains = null;
            com.fasterxml.jackson.databind.JsonNode bodyContainsNode = node.get("responseBodyContains");
            if (bodyContainsNode != null && !bodyContainsNode.isNull() && !bodyContainsNode.isMissingNode()) {
                if (!bodyContainsNode.isTextual()) {
                    return invalidJson(request, "invalid breakpoint matcher", "'responseBodyContains' must be a string");
                }
                String bc = bodyContainsNode.asText();
                if (!bc.isEmpty()) {
                    try {
                        java.util.regex.Pattern.compile(bc);
                    } catch (java.util.regex.PatternSyntaxException e) {
                        return invalidJson(request, "invalid breakpoint matcher", "'responseBodyContains' is not a valid regular expression");
                    }
                    responseBodyContains = bc;
                }
            }

            // register
            String id = org.mockserver.mock.breakpoint.BreakpointMatcherRegistry.getInstance()
                .register(requestMatcher, phases, clientId, skipCount,
                    responseStatusCodeMin, responseStatusCodeMax, responseBodyContains, maxHits, configuration, mockServerLogger);

            // build response
            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("id", id);
            com.fasterxml.jackson.databind.node.ArrayNode phasesArray = objectMapper.createArrayNode();
            for (org.mockserver.mock.breakpoint.BreakpointPhase phase : phases) {
                phasesArray.add(phase.name());
            }
            result.set("phases", phasesArray);
            result.put("clientId", clientId);
            if (skipCount != null) {
                result.put("skipCount", skipCount);
            }
            if (maxHits != null) {
                result.put("maxHits", maxHits);
            }
            if (responseStatusCodeMin != null) {
                result.put("responseStatusCodeMin", responseStatusCodeMin);
            }
            if (responseStatusCodeMax != null) {
                result.put("responseStatusCodeMax", responseStatusCodeMax);
            }
            if (responseBodyContains != null) {
                result.put("responseBodyContains", responseBodyContains);
            }

            return response().withStatusCode(CREATED.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return breakpointErrorResponse(request, objectMapper, e);
        }
    }

    private HttpResponse handleBreakpointMatcherList(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.breakpoint.BreakpointMatcherRegistry registry = org.mockserver.mock.breakpoint.BreakpointMatcherRegistry.getInstance();
            com.fasterxml.jackson.databind.node.ArrayNode matchersArray = objectMapper.createArrayNode();
            for (org.mockserver.mock.breakpoint.BreakpointMatcher matcher : registry.entries()) {
                com.fasterxml.jackson.databind.node.ObjectNode matcherNode = objectMapper.createObjectNode();
                matcherNode.put("id", matcher.getId());

                // serialize the request matcher
                String requestJson = getRequestDefinitionSerializer().serialize(true, matcher.getRequestMatcher());
                matcherNode.set("httpRequest", objectMapper.readTree(requestJson));

                com.fasterxml.jackson.databind.node.ArrayNode phasesArray = objectMapper.createArrayNode();
                for (org.mockserver.mock.breakpoint.BreakpointPhase phase : matcher.getPhases()) {
                    phasesArray.add(phase.name());
                }
                matcherNode.set("phases", phasesArray);
                if (matcher.getClientId() != null) {
                    matcherNode.put("clientId", matcher.getClientId());
                }
                if (matcher.getSkipCount() != null) {
                    matcherNode.put("skipCount", matcher.getSkipCount());
                }
                if (matcher.getMaxHits() != null) {
                    matcherNode.put("maxHits", matcher.getMaxHits());
                }
                if (matcher.getResponseStatusCodeMin() != null) {
                    matcherNode.put("responseStatusCodeMin", matcher.getResponseStatusCodeMin());
                }
                if (matcher.getResponseStatusCodeMax() != null) {
                    matcherNode.put("responseStatusCodeMax", matcher.getResponseStatusCodeMax());
                }
                if (matcher.getResponseBodyContains() != null) {
                    matcherNode.put("responseBodyContains", matcher.getResponseBodyContains());
                }
                matchersArray.add(matcherNode);
            }

            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.set("matchers", matchersArray);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    private HttpResponse handleBreakpointMatcherRemove(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            String body = request.getBodyAsJsonOrXmlString();
            if (isBlank(body)) {
                return invalidJson(request, "invalid breakpoint matcher removal", "request body is required with an 'id' field");
            }
            com.fasterxml.jackson.databind.JsonNode node = RequestErrors.readJson(body);
            String id = node.path("id").asText(null);
            if (isBlank(id)) {
                return invalidJson(request, "invalid breakpoint matcher removal", "'id' field is required");
            }

            boolean removed = org.mockserver.mock.breakpoint.BreakpointMatcherRegistry.getInstance().remove(id);
            if (!removed) {
                // 9.4.1 named the id it could not find in an id field
                return jsonError(request, RequestErrors.notFound("no breakpoint matcher is registered with this id", "$.id", id, "list the registered matchers with GET /mockserver/breakpoint/matchers").withField("id", id));
            }

            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "removed");
            result.put("id", id);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return breakpointErrorResponse(request, objectMapper, e);
        }
    }

    private HttpResponse handleBreakpointMatcherClear(HttpRequest request) {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = ObjectMapperFactory.createObjectMapper();
        try {
            org.mockserver.mock.breakpoint.BreakpointMatcherRegistry registry = org.mockserver.mock.breakpoint.BreakpointMatcherRegistry.getInstance();
            int count = registry.size();
            registry.clear();

            com.fasterxml.jackson.databind.node.ObjectNode result = objectMapper.createObjectNode();
            result.put("status", "cleared");
            result.put("count", count);
            return response().withStatusCode(OK.code())
                .withBody(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result), MediaType.JSON_UTF_8);
        } catch (Exception e) {
            return unexpectedFailure(request, e);
        }
    }

    /**
     * Builds a safe JSON error response for breakpoint endpoints using Jackson,
     * avoiding string-concatenation JSON injection.
     */
    private HttpResponse breakpointErrorResponse(HttpRequest request, com.fasterxml.jackson.databind.ObjectMapper objectMapper, Exception e) {
        return failedJson(request, "invalid breakpoint matcher", e);
    }
}
