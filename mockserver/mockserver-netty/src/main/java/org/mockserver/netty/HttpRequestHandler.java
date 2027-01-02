package org.mockserver.netty;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.AttributeKey;
import org.apache.commons.text.StringEscapeUtils;
import org.mockserver.authentication.DataPlaneAuthenticationGate;
import org.mockserver.codec.Http1PipeliningGate;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ServerTlsSettings;
import org.mockserver.dashboard.DashboardHandler;
import org.mockserver.lifecycle.LifeCycle;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.metrics.Metrics;
import org.mockserver.metrics.MetricsHandler;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.action.http.HttpActionHandler;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.PortBinding;
import org.mockserver.netty.connection.ServerClosedChannels;
import org.mockserver.netty.proxy.ProxiedDestination;
import org.mockserver.netty.proxy.connect.HttpConnectHandler;
import org.mockserver.netty.responsewriter.DataPlaneWriters;
import org.mockserver.netty.responsewriter.NettyResponseWriter;
import org.mockserver.error.Credentials;
import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.error.MockServerErrorException;
import org.mockserver.error.RequestErrors;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.responsewriter.TransformingWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.authentication.ControlPlaneAuthenticationHandlerFactory;
import org.mockserver.authentication.ProxyAuthenticationValidator;
import org.mockserver.serialization.Base64Converter;
import org.mockserver.serialization.ConfigurationSerializer;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.serialization.PortBindingSerializer;
import org.mockserver.serialization.model.ConfigurationDTO;
import org.mockserver.socket.BindFailure;
import org.mockserver.socket.tls.DataPlaneMutualTlsTrust;
import org.mockserver.socket.tls.HostSubjectAlternativeNames;
import org.mockserver.validator.SchemaProblem;
import org.slf4j.event.Level;

import java.net.BindException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.netty.handler.codec.http.HttpHeaderNames.*;
import static io.netty.handler.codec.http.HttpResponseStatus.*;
import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.exception.ExceptionHandling.boundedFault;
import static org.mockserver.exception.ExceptionHandling.closeOnFlush;
import static org.mockserver.exception.ExceptionHandling.DIRECT_MEMORY_LIMIT_REACHED;
import static org.mockserver.exception.ExceptionHandling.directMemoryLimitReached;
import static org.mockserver.exception.ExceptionHandling.connectionClosedException;
import static org.mockserver.exception.ExceptionHandling.isSslOrDecoderFault;
import static org.mockserver.exception.ExceptionHandling.sniDescription;
import static org.mockserver.log.model.LogEntry.LogMessageType.AUTHENTICATION_FAILED;
import static org.mockserver.metrics.Metrics.Name.REQUESTS_RECEIVED_COUNT;
import static org.mockserver.mock.HttpState.PATH_PREFIX;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.PortBinding.portBinding;
import static org.mockserver.netty.unification.PortUnificationHandler.deferTlsDetection;
import static org.mockserver.netty.unification.PortUnificationHandler.isSslEnabledUpstream;

/**
 * @author jamesdbloom
 */
@ChannelHandler.Sharable
@SuppressWarnings("FieldMayBeFinal")
public class HttpRequestHandler extends SimpleChannelInboundHandler<HttpRequest> {

    public static final AttributeKey<Boolean> PROXYING = AttributeKey.valueOf("PROXYING");
    public static final AttributeKey<Set<String>> LOCAL_HOST_HEADERS = AttributeKey.valueOf("LOCAL_HOST_HEADERS");
    private static final Base64Converter BASE_64_CONVERTER = new Base64Converter();
    private final Configuration configuration;
    private LifeCycle server;
    private HttpState httpState;
    private Metrics metrics;
    private MockServerLogger mockServerLogger;
    private PortBindingSerializer portBindingSerializer;
    private HttpActionHandler httpActionHandler;
    private DashboardHandler dashboardHandler;
    private MetricsHandler metricsHandler;
    private OpenAPISpecHandler openAPISpecHandler;
    private ConfigurationSerializer configurationSerializer;

    public HttpRequestHandler(Configuration configuration, LifeCycle server, HttpState httpState, HttpActionHandler httpActionHandler) {
        super(false);
        this.configuration = configuration;
        this.server = server;
        this.httpState = httpState;
        this.metrics = new Metrics(configuration);
        this.mockServerLogger = httpState.getMockServerLogger();
        this.portBindingSerializer = new PortBindingSerializer(mockServerLogger);
        this.httpActionHandler = httpActionHandler;
        this.dashboardHandler = new DashboardHandler();
        this.metricsHandler = new MetricsHandler(configuration);
        this.openAPISpecHandler = new OpenAPISpecHandler();
        this.configurationSerializer = new ConfigurationSerializer(mockServerLogger);
        // Wire the existing NettyHttpClient (forward/proxy client) as the sender of PUT /mockserver/replay,
        // load scenarios and drift-alert webhooks, without core depending on it directly.
        if (httpActionHandler != null) {
            httpState.installRequestSender(httpActionHandler.getRequestSender());
        }
        org.mockserver.mock.action.http.LoadScenarioOrchestrator.getInstance()
            .setConfiguration(configuration);
        // Wire the preemption simulator's in-flight count to the live LifeCycle gauge so
        // GET /mockserver/preemption reports the real number of draining requests (not 0).
        org.mockserver.mock.action.http.PreemptionSimulator.getInstance().setInFlightSupplier(server.getRequestsInFlightSupplier());
    }

    private static boolean isProxyingRequest(ChannelHandlerContext ctx) {
        if (ctx != null && ctx.channel() != null) {
            Boolean proxying = ctx.channel().attr(PROXYING).get();
            return proxying != null && proxying;
        }
        return false;
    }

    private static boolean isConnect(HttpRequest request) {
        return request.getMethod() != null && "CONNECT".equals(request.getMethod().getValue());
    }

    public static void setProxyingRequest(ChannelHandlerContext ctx, Boolean value) {
        if (ctx != null && ctx.channel() != null) {
            ctx.channel().attr(PROXYING).set(value);
        }
    }

    private static Set<String> getLocalAddresses(ChannelHandlerContext ctx) {
        if (ctx != null) {
            Set<String> localAddresses = ctx.channel().attr(LOCAL_HOST_HEADERS).get();
            if (localAddresses != null) {
                return localAddresses;
            }
        }
        return new HashSet<>();
    }

    /**
     * A request a proxy client sent to another host is the data plane's, however its path reads. Only a request whose
     * path the control plane may serve is classified by its {@code Host}, so other proxied traffic pays nothing for it.
     */
    private boolean proxiedToAnotherHost(ChannelHandlerContext ctx, HttpRequest request) {
        if (ProxiedDestination.tunnelledToAnotherHost(ctx.channel())) {
            return true;
        }
        return request.isAbsoluteFormRequestTarget() && mayBeServedByAControlPlane(request)
            && ProxiedDestination.absoluteFormToAnotherHost(server, request);
    }

    private boolean mayBeServedByAControlPlane(HttpRequest request) {
        String path = request.getPath() == null ? null : request.getPath().getValue();
        return path != null
            && (HttpState.isControlPlanePathCandidate(path) || HttpState.isControlPlaneRoute(null, path) || path.equals(configuration.livenessHttpGetPath()));
    }

    // by method too, so an ordinary request on a bare alias's path (POST /graphql) never carries the marker
    private boolean isServedByAControlPlane(HttpRequest request) {
        String path = request.getPath() == null ? null : request.getPath().getValue();
        String method = request.getMethod() == null ? null : request.getMethod().getValue();
        return path != null
            && (HttpState.isControlPlaneRoute(method, path) || "GET".equalsIgnoreCase(method) && path.equals(configuration.livenessHttpGetPath()));
    }

    // null, so left out of the status JSON, unless DNS mocking is on
    private Integer dnsPort() {
        int dnsPort = server instanceof MockServer ? ((MockServer) server).getDnsPort() : -1;
        return dnsPort > 0 ? dnsPort : null;
    }

    /**
     * Complete the WS7.2 in-flight token for control-plane branches that write their response
     * directly via {@code ctx.writeAndFlush(...)} / a handler render method rather than through
     * {@link NettyResponseWriter}, which is where the token is normally completed. Without this the
     * token only decrements when the channel closes, so on a keep-alive connection the graceful
     * shutdown drain would wait the full {@code stopDrainMillis}. Null-safe and idempotent with the
     * channel {@code closeFuture} safety net (the token's {@link InFlightRequest#complete()} guard).
     */
    private static void completeInFlight(InFlightRequest inFlightRequest) {
        if (inFlightRequest != null) {
            inFlightRequest.complete();
        }
    }

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final HttpRequest request) {

        if (configuration.metricsEnabled()) {
            metrics.increment(REQUESTS_RECEIVED_COUNT);
        }

        if (proxiedToAnotherHost(ctx, request)) {
            request.markAddressedToAnotherHost();
            if (isServedByAControlPlane(request)) {
                // however it is forwarded, no MockServer it reaches serves it with this server's forward identity
                request.withHeader(httpState.getUniqueLoopPreventionHeaderName(), HttpState.PROXIED_CONTROL_PLANE_PATH_MARKER);
            }
        }

        // Mark this exchange as in-flight for WS7.2 graceful-shutdown drain. The matching
        // decrement is driven by the InFlightRequest token: NettyResponseWriter.sendResponse(...)
        // completes it on the normal/forward/proxy/error/breakpoint response paths, and a
        // channel-close listener completes it for requests that never produce a response
        // (connection drop or pipeline-killing exception). The token's guard makes the
        // decrement fire exactly once across all of those, so the counter can never leak.
        //
        // trackConnectionClose(...) registers that close-future safety-net listener AND remembers
        // it so complete() removes it on the normal response path. On an HTTP/1.1 keep-alive
        // connection the handler sits on the connection channel, whose closeFuture completes only
        // when the connection closes; a listener added per request that is never removed would pin
        // the token (and its capturing lambda) for the whole connection - an unbounded per-request
        // heap leak. Removing it on completion frees it immediately, leaving only genuine
        // no-response closes relying on it firing. See InFlightRequest for the HTTP/1.1-vs-HTTP/2
        // reasoning.
        final InFlightRequest inFlightRequest = InFlightRequest.started(server);
        if (inFlightRequest != null) {
            inFlightRequest.trackConnectionClose(ctx.channel());
        }

        // L6: connection-lifecycle preemption cordon. When a preemption/SIGTERM simulation is active
        // the server is "cordoned": new data-plane exchanges are turned away while in-flight requests
        // drain. HTTP/1.1 exchanges that the active mode rejects get 503 + Retry-After +
        // Connection: close so a load-balancer routes elsewhere. HTTP/2 clients additionally (or, in
        // goaway-only mode, instead) get a connection-level GOAWAY — the canonical "this connection is
        // going away" drain signal — emitted lazily on this request. The control plane (/mockserver/...)
        // is exempt so the operator can still observe and uncordon. The isCordoned() probe is a single
        // volatile read when no simulation is active, so this adds nothing measurable to the hot path.
        if (configuration.connectionLifecycleChaosEnabled()) {
            String requestPath = request.getPath() != null ? request.getPath().getValue() : null;
            boolean controlPlane = requestPath != null && requestPath.startsWith(PATH_PREFIX) && !request.isAddressedToAnotherHost();
            org.mockserver.mock.action.http.PreemptionSimulator simulator = org.mockserver.mock.action.http.PreemptionSimulator.getInstance();
            if (!controlPlane && simulator.isCordoned()) {
                // Lazily emit an HTTP/2 GOAWAY when the mode includes goaway and this is an HTTP/2
                // connection. emit(...) returns false on HTTP/1.1 (no Http2ConnectionHandler on the
                // pipeline), so this is also our h2 detection. GOAWAY is a graceful drain signal, NOT a
                // destructive RST, so it is deliberately NOT counted toward the chaos auto-halt breaker.
                boolean emittedGoAway = false;
                if (simulator.emitsGoAway()) {
                    emittedGoAway = org.mockserver.netty.unification.Http2GoAwayEmitter.emit(
                        ctx, simulator.goAwayLastStreamId(), 0L);
                }
                if (simulator.rejectsNewExchanges()) {
                    // HTTP/1.1 (and "both" mode on HTTP/2): turn the new exchange away with a 503.
                    // Like GOAWAY this is a graceful "retry elsewhere" signal, NOT counted toward
                    // auto-halt — only the mid-response RST records a "drop".
                    completeInFlight(inFlightRequest);
                    long retryAfterSeconds = Math.max(1L, (simulator.drainRemainingMillis() + 999L) / 1000L);
                    // Direct channel write, so the request's HTTP/2 stream id must be carried
                    // across explicitly or the 503 is routed onto the wrong stream and the client
                    // waits instead of learning to retry. No-op on HTTP/1.1.
                    ctx.writeAndFlush(response()
                        .withStatusCode(SERVICE_UNAVAILABLE.code())
                        .withHeader(CONNECTION.toString(), "close")
                        .withHeader("Retry-After", String.valueOf(retryAfterSeconds))
                        .withBody("{\"error\":\"server is draining (simulated preemption); retry elsewhere\"}", MediaType.JSON_UTF_8)
                        .withStreamId(request.getStreamId())
                    ).addListener(io.netty.channel.ChannelFutureListener.CLOSE);
                    return;
                }
                if (emittedGoAway) {
                    // goaway-only mode on an HTTP/2 connection: the GOAWAY is the drain signal; the
                    // in-flight stream's own response still completes normally, so fall through to
                    // serve this request rather than rejecting it.
                    if (mockServerLogger.isEnabledForInstance(Level.DEBUG)) {
                        mockServerLogger.logEvent(new LogEntry()
                            .setLogLevel(Level.DEBUG)
                            .setMessageFormat("emitted HTTP/2 GOAWAY on cordoned connection (preemption goaway mode)"));
                    }
                }
                // goaway-only on HTTP/1.1 (no GOAWAY possible, reject503 not requested): fall through
                // and serve the request — the simulation cannot signal drain on HTTP/1.1.
            }
        }

        // Ensure the per-server WebSocketClientRegistry is available as a channel attribute
        // so that NettyResponseWriter (and other Netty handlers) can obtain it without
        // holding a process-global singleton reference (COR-06).
        io.netty.util.Attribute<org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry> webSocketClientRegistry =
            ctx.channel().attr(org.mockserver.closurecallback.websocketregistry.WebSocketClientRegistry.WS_REGISTRY_KEY);
        if (webSocketClientRegistry.get() == null) {
            webSocketClientRegistry.set(httpState.getWebSocketClientRegistry());
        }
        ResponseWriter responseWriter = httpState.dataPlaneHooks() == null
            ? new NettyResponseWriter(configuration, mockServerLogger, ctx, httpState.getScheduler(), inFlightRequest)
            : DataPlaneWriters.netty(configuration, mockServerLogger, ctx, httpState, inFlightRequest);
        try {
            String hostHeader = request.getFirstHeader(HOST.toString());
            // a CONNECT's Host names its target, which the CONNECT branch below provides a certificate for
            if (!isConnect(request) || configuration.perHostCertificateName(hostHeader) == null) {
                HostSubjectAlternativeNames.record(configuration, ctx.channel(), hostHeader);
            }

            if (!httpState.handle(request, responseWriter, false)) {

                // Cheapest-first gate for the control-plane routes serviced here (all path-based
                // except CONNECT, which is method-based and tested last). A path that is neither a
                // control-plane candidate nor the configured liveness probe short-circuits every
                // branch below straight to the data-plane else. A null path keeps the original chain.
                final String controlPlanePath = request.getPath() == null ? null : request.getPath().getValue();
                final boolean controlPlaneCandidate = !request.isAddressedToAnotherHost() && (controlPlanePath == null
                    || HttpState.isControlPlanePathCandidate(controlPlanePath)
                    || (isNotBlank(configuration.livenessHttpGetPath()) && request.matches("GET", configuration.livenessHttpGetPath())
                    && !HttpState.isForwardedByAMockServer(request.getHeader(httpState.getUniqueLoopPreventionHeaderName()))));

                if (controlPlaneCandidate && request.matches("GET", PATH_PREFIX + "/ready", "/ready")) {

                    // Readiness probe — distinct from liveness/status, which answer 200 the instant
                    // the port binds. Stays 503 until the synchronous expectation initializers and
                    // OpenAPI seeding have completed (HttpState.isInitializationComplete()), so an
                    // orchestrator does not route traffic before the seeded expectations exist. A stop
                    // makes it 503 again, so a keep-alive probe connection sees the drain.
                    if (httpState.isInitializationComplete() && (server == null || !server.isStopping())) {
                        responseWriter.writeResponse(request, OK, "{\"status\":\"READY\"}", "application/json");
                    } else {
                        responseWriter.writeResponse(request, SERVICE_UNAVAILABLE, "{\"status\":\"NOT_READY\"}", "application/json");
                    }

                } else if (controlPlaneCandidate && (request.matches("PUT", PATH_PREFIX + "/status", "/status") ||
                    isNotBlank(configuration.livenessHttpGetPath()) && request.matches("GET", configuration.livenessHttpGetPath()))) {

                    responseWriter.writeResponse(request, OK, portBindingSerializer.serialize(portBinding(server.getLocalPorts()).setDnsPort(dnsPort())), "application/json");

                } else if (controlPlaneCandidate && request.matches("PUT", PATH_PREFIX + "/bind", "/bind")) {

                    // /bind mutates the server's listening ports, so it must take the SAME
                    // control-plane authn + authorization + audit decision as the operations
                    // dispatched through HttpState.handle and the /configuration route. Route
                    // through the shared core gate (which writes the 401/403 and audits on
                    // failure) BEFORE any side effect, and return on false so an unauthenticated
                    // caller cannot rebind ports. Default (no control-plane auth configured) is a
                    // no-op: the gate returns true and binding proceeds with no credentials.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    PortBinding requestedPortBindings = portBindingSerializer.deserialize(request.getBodyAsText());
                    MockServerError notPortNumbers = requestedPortBindings == null ? null : notPortNumbers(requestedPortBindings.getPorts());
                    if (notPortNumbers != null) {
                        writeError(request, responseWriter, notPortNumbers);
                    } else if (requestedPortBindings != null) {
                        try {
                            List<Integer> actualPortBindings = server.bindServerPorts(requestedPortBindings.getPorts());
                            responseWriter.writeResponse(request, OK, portBindingSerializer.serialize(portBinding(actualPortBindings)), "application/json");
                        } catch (RuntimeException e) {
                            // a port that cannot be bound is the caller's to correct, whatever wraps the cause
                            Throwable bindFailure = bindExceptionIn(e);
                            Integer port = portNamedIn(e);
                            int index = port == null ? -1 : requestedPortBindings.getPorts().indexOf(port);
                            String location = index < 0 ? "$.ports" : "$.ports[" + index + "]";
                            String reason = bindFailureReason(bindFailure);
                            writeError(request, responseWriter, MockServerError.error(ErrorKind.INVALID_REQUEST, "the ports could not be bound")
                                .problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER,
                                        index < 0 || reason.contains("port " + port) ? reason : reason + ", found " + port)
                                    .location(location).pointer(RequestErrors.pointer(location))
                                    .found(index < 0 ? null : String.valueOf(port))
                                    .hint("choose free ports, or 0 for any free port")
                                    .build())
                                .build());
                        }
                    } else {
                        writeError(request, responseWriter, RequestErrors.required("invalid port binding", "$.ports", "send the ports to bind, as {\"ports\": [1081, 1082]}"));
                    }

                } else if (controlPlaneCandidate && request.matches("PUT", PATH_PREFIX + "/stop", "/stop")) {

                    // /stop shuts the whole server down, so it must take the SAME control-plane
                    // authn + authorization + audit decision as the operations dispatched through
                    // HttpState.handle and the /configuration route. Run the shared core gate
                    // (which writes the 401/403 and audits on failure) FIRST — BEFORE the OK write
                    // and BEFORE the shutdown thread is spawned — and return on false so an
                    // unauthenticated caller cannot stop the server. Default (no control-plane auth
                    // configured) is a no-op: the gate returns true and /stop proceeds with no
                    // credentials, preserving the existing behaviour.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    // Control-plane direct-writes bypass NettyResponseWriter.sendResponse, so the
                    // in-flight token is not completed by the response funnel here. Complete it
                    // explicitly (idempotent with the closeFuture safety net via the AtomicBoolean
                    // guard) so the drain triggered by this very /stop does not wait the full
                    // stopDrainMillis on a keep-alive connection whose token would otherwise linger.
                    completeInFlight(inFlightRequest);
                    ctx.writeAndFlush(response().withStatusCode(OK.code()).withStreamId(request.getStreamId()));
                    new Scheduler.SchedulerThreadFactory("MockServer Stop").newThread(() -> server.stop()).start();

                } else if (controlPlaneCandidate && (request.matches("GET", PATH_PREFIX + "/configuration", "/configuration")
                    || request.matches("PUT", PATH_PREFIX + "/configuration", "/configuration"))) {

                    // /configuration is serviced here, outside HttpState.handle, but PUT mutates
                    // live configuration — so it must take the SAME authn + authorization + audit
                    // decision as the operations dispatched through HttpState.handle. Route through
                    // the shared core gate (which writes the 401/403 and audits on failure) rather
                    // than the legacy boolean authentication SPI, so an enabled Wave-2 authorization
                    // policy applies here too (e.g. a read-only principal cannot PUT configuration).
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    if (request.getMethod().getValue().equals("GET")) {
                        responseWriter.writeResponse(request, OK, configurationSerializer.serialize(configuration), "application/json");
                    } else {
                        try {
                            ConfigurationDTO configurationDTO = RequestErrors.read(ObjectMapperFactory.createObjectMapper(), request.getBodyAsText(), ConfigurationDTO.class,
                                ErrorKind.INVALID_SETTING, ErrorKind.UNKNOWN_SETTING, "invalid configuration", RequestErrors::configurationFieldHint);
                            synchronized (configuration) {
                                // refused whole, before any of it is applied
                                ControlPlaneAuthenticationHandlerFactory.requireUsableControlPlaneMutualTls(configurationDTO, configuration);
                                DataPlaneMutualTlsTrust.requireUsableDataPlaneMutualTls(configurationDTO, configuration, mockServerLogger);
                                // audit (but do not block) a runtime TLS-posture downgrade BEFORE applying,
                                // while the configuration still holds the pre-change values to compare against
                                httpState.warnIfLoweringTlsPosture(configurationDTO);
                                configurationDTO.applyTo(configuration);
                                // Capacity-bounded subsystems (event log, expectation store, audit
                                // ring) were sized from the configuration at construction, so a PUT
                                // that only mutates the Configuration would be accepted and then
                                // ignored. Resize them here — and WARN for the properties that
                                // genuinely cannot be resized, resetting them to the value in force
                                // so the response below echoes the truth. Inside the lock so the
                                // serialized response reflects the post-reconciliation state.
                                httpState.applyConfigurationUpdate(configurationDTO);
                            }
                            if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                                mockServerLogger.logEvent(
                                    new LogEntry()
                                        .setLogLevel(Level.INFO)
                                        .setCorrelationId(request.getLogCorrelationId())
                                        .setHttpRequest(request)
                                        .setMessageFormat("configuration updated via API")
                                );
                            }
                            responseWriter.writeResponse(request, OK, configurationSerializer.serialize(configuration), "application/json");
                        } catch (Exception e) {
                            if (ControlPlaneFailureResponse.isClientError(e)) {
                                writeError(request, responseWriter, RequestErrors.fromException(ErrorKind.INVALID_SETTING, "invalid configuration", e));
                            } else {
                                ControlPlaneFailureResponse.writeUnexpectedFailure(mockServerLogger, responseWriter, request, e);
                            }
                        }
                    }

                } else if (controlPlaneCandidate && request.matches("GET", PATH_PREFIX + "/llm/optimisationReport", "/llm/optimisationReport")) {

                    // This GET is serviced here, outside HttpState.handle. Route it through the
                    // shared core gate (which writes the 401/403 and audits on failure) rather than
                    // the legacy authenticate-only SPI, so an enabled Wave-2 authorization policy
                    // applies here too: it is a READ, so a verified principal whose scopes map to NO
                    // role is 403'd while read-only/mutate/admin proceed (default-off unchanged).
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    handleOptimisationReport(request, responseWriter);

                } else if (controlPlaneCandidate && request.matches("PUT", PATH_PREFIX + "/llm/diffRuns", "/llm/diffRuns")) {

                    // Prompt-level diff of two recorded agent runs. It only READS captured traffic
                    // (never mutates state), but it streams that traffic's decoded prompts, so it
                    // takes the SAME control-plane authn + authorization + audit decision as
                    // /llm/optimisationReport and /dashboard: route through the shared core gate
                    // (which writes the 401/403 and audits on failure) and return on false. Default
                    // (no control-plane auth configured) is unchanged: the gate returns true.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    handleDiffRuns(request, responseWriter);

                } else if (controlPlaneCandidate && request.matches("GET", PATH_PREFIX + "/http3status", "/http3status")) {

                    // Reports the live HTTP/3 listener port and active connection count, so it takes the
                    // SAME control-plane authn + authorization + audit decision as every neighbouring
                    // control-plane GET (/llm/optimisationReport, /llm/diffRuns, /dashboard,
                    // /openapi.yaml). It previously had no gate at all — an omission rather than a
                    // deliberate posture, since it stood alone among its siblings. It is a READ, so a
                    // read-only control-plane role may view it. Default (no control-plane auth
                    // configured) is unchanged: the gate returns true.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    int http3Port = server instanceof MockServer ? ((MockServer) server).getHttp3Port() : -1;
                    int activeConnections = server instanceof MockServer ? ((MockServer) server).getHttp3ActiveConnectionCount() : 0;
                    boolean enabled = http3Port > 0;
                    String json = "{\"enabled\":" + enabled + ",\"port\":" + http3Port + ",\"activeConnections\":" + activeConnections + "}";
                    responseWriter.writeResponse(request, OK, json, "application/json");

                } else if (controlPlaneCandidate && request.getMethod().getValue().equals("GET") && request.getPath().getValue().startsWith(PATH_PREFIX + "/dashboard")) {

                    // The dashboard streams all captured traffic (request/response bodies included),
                    // so it must take the SAME control-plane authn + authorization + audit decision as
                    // /configuration and the operations dispatched through HttpState.handle — otherwise
                    // anyone with network reach reads the live traffic even when control-plane auth is
                    // enabled. Route through the shared core gate FIRST and return on false (the gate
                    // writes the 401/403 via the ResponseWriter, which completes the in-flight token).
                    // It is a GET (a READ), so a read-only control-plane role may view it. Default (no
                    // control-plane auth configured) is unchanged: the gate returns true and the
                    // dashboard stays open with no credentials.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    // Direct ctx write inside the handler bypasses NettyResponseWriter, so complete
                    // the in-flight token explicitly to keep the graceful-shutdown drain unblocked.
                    completeInFlight(inFlightRequest);
                    dashboardHandler.renderDashboard(ctx, request);

                } else if (controlPlaneCandidate && request.getMethod().getValue().equals("GET") && request.getPath().getValue().equals(PATH_PREFIX + "/openapi.yaml")) {

                    // This GET is serviced here, outside HttpState.handle. Route it through the
                    // shared core gate (which writes the 401/403 and audits on failure) rather than
                    // the legacy authenticate-only SPI, so an enabled Wave-2 authorization policy
                    // applies here too: it is a READ, so a verified principal whose scopes map to NO
                    // role is 403'd while read-only/mutate/admin proceed (default-off unchanged).
                    // Call the gate FIRST and return on false (the gate writes the 401/403); only
                    // do the direct ctx write — which bypasses NettyResponseWriter, so the in-flight
                    // token must be completed explicitly — once the gate has granted access.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    completeInFlight(inFlightRequest);
                    openAPISpecHandler.renderOpenAPISpec(ctx, request);

                } else if (controlPlaneCandidate && request.getMethod().getValue().equals("GET") && request.getPath().getValue().matches(PATH_PREFIX + "/metrics")) {

                    // Always reserve this control-plane path (like /dashboard and /openapi.yaml
                    // above). MetricsHandler serves the metrics when enabled and a CORS-decorated
                    // 404 when disabled, so a cross-origin dashboard reads the disabled state
                    // cleanly instead of the request falling through to mock matching.
                    //
                    // Gated like every neighbouring control-plane GET. This endpoint previously had no
                    // authentication gate at all, which leaked more than it appears to: metric
                    // cardinality scales with the number of configured expectations, so an
                    // unauthenticated caller can infer the expectation surface of a running instance —
                    // a real disclosure on a shared CI or sidecar deployment.
                    //
                    // NOTE for operators scraping with Prometheus: control-plane authentication is
                    // opt-in and OFF by default, so an unauthenticated scrape keeps working unchanged
                    // on a default instance. It is only refused where the operator has explicitly
                    // required control-plane authentication — in which case leaving this one endpoint
                    // open would contradict that expressly-stated intent, and every other control-plane
                    // endpoint is already refused to the same scraper. Deliberately NOT given a
                    // separate opt-out property: a scraper that must reach a locked control plane
                    // should present control-plane credentials like any other client.
                    //
                    // Note this path deliberately has NO bare "/metrics" alias (unlike /http3status and
                    // its other siblings, which accept both forms): "/metrics" is a plausible path for a
                    // user's own mocked API, and reserving it would shadow their expectation.
                    if (!httpState.controlPlaneRequestAuthenticated(request, responseWriter)) {
                        return;
                    }
                    // Direct ctx write bypasses NettyResponseWriter — complete the in-flight token.
                    completeInFlight(inFlightRequest);
                    metricsHandler.renderMetrics(ctx, request);

                } else if (isConnect(request)) {

                    // ProxyAuthenticationValidator compares in constant time and removes the
                    // Proxy-Authorization header, so the 407's log entry never holds the credential
                    if (!ProxyAuthenticationValidator.authenticateAndRemoveCredentials(request, configuration.proxyAuthenticationUsername(), configuration.proxyAuthenticationPassword())) {
                        HttpResponse response = response()
                            .withStatusCode(PROXY_AUTHENTICATION_REQUIRED.code())
                            .withHeader(PROXY_AUTHENTICATE.toString(), "Basic realm=\"" + StringEscapeUtils.escapeJava(configuration.proxyAuthenticationRealm()) + "\", charset=\"UTF-8\"")
                            .withStreamId(request.getStreamId());
                        // direct write, bypassing NettyResponseWriter, on a connection that stays open
                        completeInFlight(inFlightRequest);
                        ctx.writeAndFlush(response);
                        if (mockServerLogger.isEnabledForInstance(Level.INFO)) {
                            mockServerLogger.logEvent(
                                new LogEntry()
                                    .setType(AUTHENTICATION_FAILED)
                                    .setLogLevel(Level.INFO)
                                    .setCorrelationId(request.getLogCorrelationId())
                                    .setHttpRequest(request)
                                    .setHttpResponse(response)
                                    .setExpectation(request, response)
                                    .setMessageFormat("proxy authentication failed so returning response:{}for forwarded request:{}")
                                    .setArguments(response, request)
                            );
                        }
                    } else {
                        // nothing pipelined behind the CONNECT may reach the HTTP handlers: it is the tunnel's
                        Http1PipeliningGate.switching(ctx.pipeline());
                        setProxyingRequest(ctx, Boolean.TRUE);
                        // The tunnelled protocol is unknown here: the client sends its ClientHello (TLS),
                        // its h2c prior-knowledge preface, or a plaintext HTTP/1.1 request only AFTER it
                        // receives the CONNECT 200 reply. Previously MockServer assumed TLS for every CONNECT
                        // and installed an SslHandler up front, which fed a cleartext tunnel's first bytes to a
                        // TLS terminator: the handshake failed, so cleartext h2c prior-knowledge was downgraded
                        // to HTTP/1.1 (its preface then unparseable) and plaintext HTTP/1.1 failed outright.
                        // Instead defer the TLS decision and let the relay classify the first tunnelled bytes -
                        // the same byte-driven detection the SOCKS path uses (issue #2685) - so TLS+ALPN
                        // (h2/http1.1), cleartext h2c, and cleartext HTTP/1.1 are each provisioned from what the
                        // client actually speaks rather than from a guess.
                        deferTlsDetection(ctx.channel());
                        String[] hostParts = HttpRequest.splitHostPort(request.getPath().getValue());
                        String connectHost = hostParts[0];
                        // CONNECT is historically an HTTPS tunnel, so a port-less CONNECT target keeps the
                        // long-standing 443 default; byte-driven detection still decides the actual protocol.
                        int port = hostParts.length > 1 ? Integer.parseInt(hostParts[1]) : 443;
                        // a named target gets its own certificate when the tunnel's TLS starts, so only other
                        // targets, such as an IP address, are added to the shared certificate
                        if (isNotBlank(connectHost) && configuration.perHostCertificateName(connectHost) == null) {
                            server.getScheduler().submit(() -> configuration.addSubjectAlternativeName(connectHost));
                        }
                        // the tunnel outlives this exchange, and each request through it is counted on its own
                        completeInFlight(inFlightRequest);
                        ctx.pipeline().addLast(new HttpConnectHandler(configuration, server, mockServerLogger, connectHost, port));
                        ctx.pipeline().remove(this);
                        ctx.fireChannelRead(request);
                    }

                } else {

                    // Data-plane authentication gate (opt-in, default off). Every control-plane route,
                    // probe and CONNECT is served by an earlier branch, so whatever its path (an unrouted
                    // /mockserver/x included) this request goes to expectation matching and is gated. The
                    // same gate runs on HTTP/3, so every transport enforces it identically.
                    if (!DataPlaneAuthenticationGate.isAuthenticated(configuration, mockServerLogger, httpState, request, responseWriter)) {
                        return;
                    }

                    if (Boolean.TRUE.equals(ServerTlsSettings.of(configuration).tlsMutualAuthenticationRequired()) && !isSslEnabledUpstream(ctx.channel())) {
                        DataPlaneAuthenticationGate.writeTlsRequiredResponse(configuration, mockServerLogger, request, responseWriter);
                    } else if (httpState.dataPlaneHooks() == null) {
                        try {
                            httpActionHandler.processAction(request, responseWriter, ctx, getLocalAddresses(ctx), isProxyingRequest(ctx), false);
                        } catch (Throwable throwable) {
                            String message = ControlPlaneFailureResponse.logUnexpectedFailure(mockServerLogger, request, throwable);
                            // answer, as the other error paths here do, so the client is not left waiting
                            // and the connection's exchange tracking stays paired
                            responseWriter.writeResponse(request, ControlPlaneFailureResponse.dataPlaneFailureResponse(message), false);
                        }
                    } else {
                        // from here the writer claims the exchange's final response and runs the response transformers
                        TransformingWriter.markDataPlane(responseWriter, request);
                        try {
                            httpActionHandler.processAction(request, responseWriter, ctx, getLocalAddresses(ctx), isProxyingRequest(ctx), false);
                        } catch (Throwable throwable) {
                            TransformingWriter.failUnanswered(mockServerLogger, responseWriter, request, throwable);
                        }
                    }

                }
            }
        } catch (Throwable throwable) {
            ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
        }
    }

    /**
     * Serve {@code GET /mockserver/llm/optimisationReport}. Retrieves the
     * recorded request/response pairs from the event log, delegates to the
     * core {@link org.mockserver.llm.analysis.LlmOptimisationReportService} to
     * build the report / brief, and writes JSON (default) or markdown. An empty
     * capture yields a 200 with an empty report / "no LLM traffic" brief.
     */
    private void handleOptimisationReport(HttpRequest request, ResponseWriter responseWriter) {
        // Building the report retrieves, redacts and renders potentially large captured traffic
        // (retrieveRecordedPairs blocks on the retrieve future; service.build redacts + renders), so
        // it must not run on the Netty event loop. Offload to the scheduler and write the response
        // from there — ctx.writeAndFlush is thread-safe and hops back onto the channel event loop, so
        // the response (status/body/content-type) and error handling below are byte-for-byte unchanged.
        httpState.getScheduler().submit(() -> {
            try {
                String format = request.getFirstQueryStringParameter("format");
                if (format == null || format.isEmpty()) {
                    format = "json";
                }
                java.util.Optional<org.mockserver.llm.analysis.LlmDatasetExporter.DatasetFormat> datasetFormat =
                    org.mockserver.llm.analysis.LlmDatasetExporter.DatasetFormat.fromWire(format);
                if (!datasetFormat.isPresent()
                    && !"json".equalsIgnoreCase(format) && !"markdown".equalsIgnoreCase(format) && !"csv".equalsIgnoreCase(format)) {
                    writeError(request, responseWriter, RequestErrors.invalid("invalid optimisation report request", "?format", "is not a report format", "give one of json, markdown, csv, openai-evals, fine-tune or promptfoo"));
                    return;
                }

                org.mockserver.llm.analysis.LlmOptimisationReportService.Filter filter =
                    new org.mockserver.llm.analysis.LlmOptimisationReportService.Filter(
                        request.getFirstQueryStringParameter("session"),
                        request.getFirstQueryStringParameter("host"),
                        request.getFirstQueryStringParameter("provider"));

                org.mockserver.llm.analysis.LlmOptimisationReportService service =
                    new org.mockserver.llm.analysis.LlmOptimisationReportService(configuration);
                org.mockserver.llm.analysis.LlmOptimisationReportService.Result result =
                    service.build(retrieveRecordedPairs(), filter);

                if (datasetFormat.isPresent()) {
                    String dataset = service.renderDataset(result, datasetFormat.get());
                    // promptfoo emits a single JSON test-suite document; the eval / fine-tune
                    // formats emit JSON Lines (one sample per line).
                    String contentType = datasetFormat.get() == org.mockserver.llm.analysis.LlmDatasetExporter.DatasetFormat.PROMPTFOO
                        ? "application/json; charset=utf-8" : "application/x-ndjson; charset=utf-8";
                    responseWriter.writeResponse(request, OK, dataset, contentType);
                } else if ("markdown".equalsIgnoreCase(format)) {
                    responseWriter.writeResponse(request, OK, service.renderBrief(result), "text/markdown; charset=utf-8");
                } else if ("csv".equalsIgnoreCase(format)) {
                    responseWriter.writeResponse(request, OK, service.renderCsv(result), "text/csv; charset=utf-8");
                } else {
                    String json = ObjectMapperFactory.createObjectMapper()
                        .writerWithDefaultPrettyPrinter().writeValueAsString(result.getReport());
                    responseWriter.writeResponse(request, OK, json, "application/json");
                }
            } catch (Throwable throwable) {
                ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
            }
        });
    }

    /**
     * Serve {@code PUT /mockserver/llm/diffRuns}. Diffs two recorded agent runs at
     * the prompt level. The request body selects each run with the same
     * {@code session}/{@code host}/{@code provider} filter the optimisation report
     * uses:
     * <pre>{@code
     * {
     *   "before": {"session": "...", "host": "...", "provider": "..."},
     *   "after":  {"session": "...", "host": "...", "provider": "..."},
     *   "normalization": { ...NormalizationOptions... }   // optional
     * }
     * }</pre>
     * Each side is turned into an {@link org.mockserver.llm.analysis.LlmOptimisationReportService.Result}
     * (reusing the report plumbing for provider detection + token/cost totals), then
     * {@link org.mockserver.llm.analysis.AgentRunDiff} normalises the prompts and
     * diffs them at the message level. Message text is masked for credential shapes
     * before it is returned.
     */
    private void handleDiffRuns(HttpRequest request, ResponseWriter responseWriter) {
        // Retrieving + decoding potentially large captured traffic must not run on the Netty
        // event loop (same rationale as handleOptimisationReport), so offload to the scheduler.
        httpState.getScheduler().submit(() -> {
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = ObjectMapperFactory.createObjectMapper();
                String bodyText = request.getBodyAsText();
                com.fasterxml.jackson.databind.JsonNode body = bodyText == null || bodyText.trim().isEmpty()
                    ? mapper.createObjectNode() : RequestErrors.readJson(bodyText);

                org.mockserver.llm.analysis.LlmOptimisationReportService.Filter beforeFilter = filterFromNode(body.path("before"));
                org.mockserver.llm.analysis.LlmOptimisationReportService.Filter afterFilter = filterFromNode(body.path("after"));

                org.mockserver.model.NormalizationOptions options = null;
                if (body.has("normalization") && body.get("normalization").isObject()) {
                    options = normalizationOptions(mapper, body);
                }

                org.mockserver.llm.analysis.LlmOptimisationReportService service =
                    new org.mockserver.llm.analysis.LlmOptimisationReportService(configuration);
                List<org.mockserver.model.LogEventRequestAndResponse> pairs = retrieveRecordedPairs();
                org.mockserver.llm.analysis.LlmOptimisationReportService.Result beforeResult = service.build(pairs, beforeFilter);
                org.mockserver.llm.analysis.LlmOptimisationReportService.Result afterResult = service.build(pairs, afterFilter);

                // Redact each run's requests via the SAME FixtureRedactor the export path uses
                // (default sensitive headers/query params + configured fixtureBodyRedactFields)
                // BEFORE the diff decodes and surfaces their prompt text, so a configured body
                // field (e.g. non-credential PII) is masked in beforeText/afterText. AgentRunDiff's
                // maskSecrets stays on top as credential-shape defence-in-depth.
                org.mockserver.fixture.FixtureRedactor redactor = service.redactor();
                org.mockserver.llm.analysis.AgentRunDiff.RunSide before = runSide(beforeResult, redactor);
                org.mockserver.llm.analysis.AgentRunDiff.RunSide after = runSide(afterResult, redactor);

                org.mockserver.llm.analysis.AgentRunDiff.RunDiffResult diff =
                    new org.mockserver.llm.analysis.AgentRunDiff().diff(before, after, options);

                responseWriter.writeResponse(request, OK, serializeDiff(mapper, diff), "application/json");
            } catch (Throwable throwable) {
                ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
            }
        });
    }

    private static org.mockserver.model.NormalizationOptions normalizationOptions(com.fasterxml.jackson.databind.ObjectMapper mapper, com.fasterxml.jackson.databind.JsonNode body) {
        try {
            return mapper.treeToValue(body.get("normalization"), org.mockserver.model.NormalizationOptions.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
            SchemaProblem problem = RequestErrors.problem(invalid);
            String location = "$.normalization" + (problem.getLocation() == null ? "" : problem.getLocation().substring(1));
            throw new MockServerErrorException(MockServerError.error(ErrorKind.INVALID_REQUEST, "invalid run diff request")
                .problem(problem.toBuilder().location(location).pointer(RequestErrors.pointer(location)).build())
                .credentials(Credentials.in(body))
                .build());
        }
    }

    private static org.mockserver.llm.analysis.LlmOptimisationReportService.Filter filterFromNode(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return new org.mockserver.llm.analysis.LlmOptimisationReportService.Filter(null, null, null);
        }
        // emptyToNull for parity with the MCP diff_agent_runs path (Filter also blank-to-nulls,
        // but normalising here keeps the two callers byte-identical).
        return new org.mockserver.llm.analysis.LlmOptimisationReportService.Filter(
            emptyToNull(node.path("session").asText(null)),
            emptyToNull(node.path("host").asText(null)),
            emptyToNull(node.path("provider").asText(null)));
    }

    private static String emptyToNull(String value) {
        return value == null || value.trim().isEmpty() ? null : value;
    }

    /**
     * Build a diff {@link org.mockserver.llm.analysis.AgentRunDiff.RunSide} from a
     * report result: the included exchanges' requests (redacted via
     * {@code redactor} before their prompt text is surfaced), the provider detected
     * from the first LLM exchange, and the token / cost totals from the report.
     */
    private static org.mockserver.llm.analysis.AgentRunDiff.RunSide runSide(
        org.mockserver.llm.analysis.LlmOptimisationReportService.Result result,
        org.mockserver.fixture.FixtureRedactor redactor) {
        List<HttpRequest> requests = new java.util.ArrayList<>();
        org.mockserver.model.Provider provider = null;
        for (org.mockserver.llm.analysis.LlmOptimisationReportBuilder.CapturedExchange exchange : result.getIncludedExchanges()) {
            if (exchange.getRequest() == null) {
                continue;
            }
            // Detect on the RAW exchange (path/host/body-shape) then decode the REDACTED request,
            // mirroring the export path's toSample: redaction masks header/query/body-field VALUES
            // but preserves the JSON structure detection and the codec rely on.
            if (provider == null) {
                provider = org.mockserver.llm.client.LlmProviderSniffer
                    .detectForAnalysis(exchange.getRequest(), exchange.getResponse()).orElse(null);
            }
            org.mockserver.model.RequestDefinition redacted = redactor.redactRequestDefinition(exchange.getRequest());
            requests.add(redacted instanceof HttpRequest ? (HttpRequest) redacted : exchange.getRequest());
        }
        org.mockserver.llm.analysis.LlmOptimisationReport.Totals totals = result.getReport().getTotals();
        return new org.mockserver.llm.analysis.AgentRunDiff.RunSide(
            requests, provider,
            totals != null ? totals.getInputTokens() : null,
            totals != null ? totals.getOutputTokens() : null,
            totals != null ? totals.getEstimatedCostUsd() : null);
    }

    private static String serializeDiff(com.fasterxml.jackson.databind.ObjectMapper mapper,
                                        org.mockserver.llm.analysis.AgentRunDiff.RunDiffResult diff) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode root = mapper.createObjectNode();
        root.put("promptChanged", diff.isPromptChanged());
        root.put("messageCountBefore", diff.getMessageCountBefore());
        root.put("messageCountAfter", diff.getMessageCountAfter());
        com.fasterxml.jackson.databind.node.ArrayNode messages = root.putArray("messageDiffs");
        for (org.mockserver.llm.analysis.AgentRunDiff.MessageDiff md : diff.getMessageDiffs()) {
            com.fasterxml.jackson.databind.node.ObjectNode m = messages.addObject();
            m.put("changeType", md.getChangeType().name());
            m.put("role", md.getRole());
            m.put("beforeText", md.getBeforeText());
            m.put("afterText", md.getAfterText());
        }
        com.fasterxml.jackson.databind.node.ArrayNode added = root.putArray("toolCallsAdded");
        diff.getToolCallsAdded().forEach(added::add);
        com.fasterxml.jackson.databind.node.ArrayNode removed = root.putArray("toolCallsRemoved");
        diff.getToolCallsRemoved().forEach(removed::add);
        if (diff.getTokenDelta() != null) {
            org.mockserver.llm.analysis.AgentRunDiff.TokenDelta d = diff.getTokenDelta();
            com.fasterxml.jackson.databind.node.ObjectNode t = root.putObject("tokenDelta");
            t.put("inputTokensBefore", d.getInputTokensBefore());
            t.put("inputTokensAfter", d.getInputTokensAfter());
            t.put("inputTokensDelta", d.getInputTokensDelta());
            t.put("outputTokensBefore", d.getOutputTokensBefore());
            t.put("outputTokensAfter", d.getOutputTokensAfter());
            t.put("outputTokensDelta", d.getOutputTokensDelta());
            t.put("costUsdBefore", d.getCostUsdBefore());
            t.put("costUsdAfter", d.getCostUsdAfter());
            t.put("costUsdDelta", d.getCostUsdDelta());
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    /**
     * Retrieve all recorded request/response pairs from the event log as a list,
     * for the optimisation report. Returns an empty list when nothing is recorded.
     */
    private List<org.mockserver.model.LogEventRequestAndResponse> retrieveRecordedPairs() {
        HttpRequest retrieveRequest = HttpRequest.request()
            .withMethod("PUT")
            .withPath(PATH_PREFIX + "/retrieve")
            .withQueryStringParameter("type", "REQUEST_RESPONSES")
            .withQueryStringParameter("format", "JSON");
        HttpResponse retrieveResponse = httpState.retrieve(retrieveRequest);
        String body = retrieveResponse.getBodyAsString();
        if (retrieveResponse.getStatusCode() != null && retrieveResponse.getStatusCode() != OK.code()) {
            throw new IllegalStateException("retrieving recorded requests and responses failed with status " + retrieveResponse.getStatusCode() + ": " + body);
        }
        java.util.List<org.mockserver.model.LogEventRequestAndResponse> result = new java.util.ArrayList<>();
        if (body != null && !body.trim().isEmpty()) {
            try {
                org.mockserver.model.LogEventRequestAndResponse[] pairs =
                    new org.mockserver.serialization.LogEventRequestAndResponseSerializer(mockServerLogger).deserializeArray(body);
                result.addAll(java.util.Arrays.asList(pairs));
            } catch (IllegalArgumentException e) {
                // no parseable pairs (e.g. "[]") — treat as none
            }
        }
        return result;
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        ctx.flush();
        // a mid-pipeline handler that swallows channelReadComplete starves Netty's HTTP/2
        // flow-control flush (Http2ConnectionHandler.channelReadComplete -> writePendingBytes),
        // stalling any h2 response larger than the peer's initial window - so propagate the event
        ctx.fireChannelReadComplete();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (directMemoryLimitReached(cause)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat(DIRECT_MEMORY_LIMIT_REACHED + ctx.channel() + " - " + cause.getMessage())
            );
            ServerClosedChannels.markClosed(ctx.channel());
        } else if (connectionClosedException(cause)) {
            mockServerLogger.logEvent(
                new LogEntry()
                    .setLogLevel(Level.ERROR)
                    .setMessageFormat("exception caught by " + server.getClass() + " handler -> closing pipeline " + ctx.channel())
                    .setThrowable(cause)
            );
            ServerClosedChannels.markClosed(ctx.channel());
        } else if (isSslOrDecoderFault(cause)) {
            if (mockServerLogger.isEnabledForInstance(Level.WARN)) {
                mockServerLogger.logEvent(
                    new LogEntry()
                        .setLogLevel(Level.WARN)
                        .setMessageFormat("SSL or decoder fault caught by " + server.getClass() + " handler -> closing pipeline " + ctx.channel() + sniDescription(ctx.channel()))
                        .setThrowable(boundedFault(cause))
                );
            }
            ServerClosedChannels.markClosed(ctx.channel());
        }
        // left unmarked: the client closed or reset the connection
        closeOnFlush(ctx.channel());
    }

    private static void writeError(HttpRequest request, ResponseWriter responseWriter, MockServerError error) {
        responseWriter.writeResponse(request, error.toResponse(request, ErrorForm.TEXT), true);
    }

    // each requested value that is not a port number, refused before any port is bound; null when every one is
    private static MockServerError notPortNumbers(List<Integer> ports) {
        MockServerError.Builder error = null;
        for (int index = 0; ports != null && index < ports.size(); index++) {
            Integer port = ports.get(index);
            if (port == null || port < 0 || port > 65535) {
                String location = "$.ports[" + index + "]";
                if (error == null) {
                    error = MockServerError.error(ErrorKind.INVALID_REQUEST, "the ports could not be bound");
                }
                error.problem(SchemaProblem.problem(SchemaProblem.Kind.RANGE, "is not a port number, found " + port)
                    .location(location).pointer(RequestErrors.pointer(location))
                    .expected("0 to 65535").found(String.valueOf(port))
                    .hint("give port numbers from 1 to 65535, or 0 for any free port")
                    .build());
            }
        }
        return error == null ? null : error.build();
    }

    // the port LifeCycle names when it cannot bind one, so the caller is told which of theirs it was
    private static Integer portNamedIn(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            Matcher port = BIND_FAILURE_PORT.matcher(String.valueOf(cause.getMessage()));
            if (port.find()) {
                return Integer.valueOf(port.group(1));
            }
        }
        return null;
    }

    private static final Pattern BIND_FAILURE_PORT = Pattern.compile("binding MockServer to port (\\d{1,5})\\b");

    // NIO's BindException, or the native transports' own exception, which is not one
    private static Throwable bindExceptionIn(Throwable throwable) {
        return BindFailure.find(throwable);
    }

    // a BindException's message is MockServer's or the JDK's own words; a native one is the raw system call, so its reason is worded
    private static String bindFailureReason(Throwable bindFailure) {
        if (bindFailure == null) {
            return "could not all be bound";
        }
        if (bindFailure instanceof BindException && bindFailure.getMessage() != null && !bindFailure.getMessage().isBlank()) {
            return bindFailure.getMessage();
        }
        switch (BindFailure.reason(bindFailure)) {
            case IN_USE:
                return "includes a port that is already in use";
            case PERMISSION_DENIED:
                return "includes a port that MockServer may not listen on, such as one below 1024 without the privilege to bind it";
            case ADDRESS_NOT_AVAILABLE:
                return "could not be bound on the address MockServer listens on";
            default:
                return "includes a port that is already in use, or that MockServer may not listen on";
        }
    }
}
