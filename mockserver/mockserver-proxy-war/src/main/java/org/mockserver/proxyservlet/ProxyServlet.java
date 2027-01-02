package org.mockserver.proxyservlet;

import com.google.common.collect.ImmutableSet;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import org.mockserver.authentication.ControlPlaneAuthenticationHandlerFactory;
import org.mockserver.authentication.ProxyAuthenticationValidator;
import org.mockserver.configuration.Configuration;
import org.mockserver.error.ErrorForm;
import org.mockserver.error.ErrorKind;
import org.mockserver.error.MockServerError;
import org.mockserver.extension.ExtensionRegistry;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mappers.HttpServletRequestToMockServerHttpRequestDecoder;
import org.mockserver.mock.HttpState;
import org.mockserver.mock.action.http.HttpActionHandler;
import org.mockserver.model.HttpRequest;
import org.mockserver.proxyconfiguration.ProxyConfiguration;
import org.mockserver.responsewriter.ControlPlaneFailureResponse;
import org.mockserver.responsewriter.ResponseWriter;
import org.mockserver.responsewriter.TransformingWriter;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.PortBindingSerializer;
import org.mockserver.servlet.ServletDataPlaneAuthentication;
import org.mockserver.servlet.responsewriter.CoreDataPlaneWriters;
import org.mockserver.servlet.responsewriter.ServletResponseWriter;
import org.mockserver.socket.tls.NettySslContextFactory;
import org.mockserver.stop.InFlightRequests;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.HttpState.PATH_PREFIX;
import static org.mockserver.model.PortBinding.portBinding;
import static org.mockserver.proxyconfiguration.ProxyConfiguration.proxyConfiguration;

/**
 * @author jamesdbloom
 */
@SuppressWarnings("FieldMayBeFinal")
public class ProxyServlet extends HttpServlet implements ServletContextListener {

    private Configuration configuration;
    private MockServerLogger mockServerLogger;
    // generic handling
    private HttpState httpStateHandler;
    private Scheduler scheduler;
    // serializers
    private PortBindingSerializer portBindingSerializer;
    // mappers
    private HttpServletRequestToMockServerHttpRequestDecoder httpServletRequestToMockServerRequestDecoder;
    // mockserver
    private HttpActionHandler actionHandler;
    private final EventLoopGroup workerGroup;
    private final ExtensionRegistry extensionRegistry;
    private final InFlightRequests inFlightRequests = new InFlightRequests();

    @SuppressWarnings("WeakerAccess")
    public ProxyServlet() {
        this(configuration());
    }

    ProxyServlet(Configuration configuration) {
        this.configuration = configuration;
        ControlPlaneAuthenticationHandlerFactory.requireUsableControlPlaneMutualTls(this.configuration);
        // read before anything is allocated: an invalid combination (SOCKS with HTTP) throws
        List<ProxyConfiguration> proxyConfigurations = proxyConfiguration(this.configuration);
        this.mockServerLogger = new MockServerLogger(MockServerEventLog.class);
        ControlPlaneAuthenticationHandlerFactory.requireUsableControlPlaneBasicAuthentication(this.configuration, this.mockServerLogger);
        // extensions start before anything else is built, so a refused start leaks no thread or event loop
        this.extensionRegistry = this.configuration.extensionsConfigured() ? ExtensionRegistry.start(this.configuration, this.mockServerLogger) : null;
        Scheduler createdScheduler = null;
        HttpState createdHttpState = null;
        EventLoopGroup createdWorkerGroup = null;
        try {
            this.httpServletRequestToMockServerRequestDecoder = new HttpServletRequestToMockServerHttpRequestDecoder(this.configuration, this.mockServerLogger);
            this.scheduler = createdScheduler = new Scheduler(this.configuration, mockServerLogger);
            this.httpStateHandler = createdHttpState = new HttpState(this.configuration, mockServerLogger, this.scheduler, this.extensionRegistry);
            this.mockServerLogger = httpStateHandler.getMockServerLogger();
            this.portBindingSerializer = new PortBindingSerializer(mockServerLogger);
            this.workerGroup = createdWorkerGroup = new NioEventLoopGroup(configuration.nioEventLoopThreadCount(), new Scheduler.SchedulerThreadFactory(this.getClass().getSimpleName() + "-eventLoop"));
            this.actionHandler = new HttpActionHandler(this.configuration, () -> workerGroup, httpStateHandler, proxyConfigurations, new NettySslContextFactory(this.configuration, this.mockServerLogger, true));
            if (this.extensionRegistry != null) {
                // a WAR has no ports of its own to report
                this.extensionRegistry.notifyStarted(Collections.emptyList());
            }
        } catch (Throwable throwable) {
            stopRefusedStart(createdScheduler, createdWorkerGroup, createdHttpState, this.extensionRegistry);
            throw throwable;
        }
    }

    private static void stopRefusedStart(Scheduler scheduler, EventLoopGroup workerGroup, HttpState httpState, ExtensionRegistry extensionRegistry) {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 750, MILLISECONDS).syncUninterruptibly();
        }
        if (httpState != null) {
            httpState.stop();
        }
        if (extensionRegistry != null) {
            extensionRegistry.stop();
        }
    }

    @Override
    public void destroy() {
        shutdown();
    }

    @Override
    public void contextInitialized(ServletContextEvent sce) {

    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        shutdown();
    }

    private void shutdown() {
        // as the Netty server's stop: the requests still being served are recorded before anything below stops
        inFlightRequests.drain(configuration, mockServerLogger);
        // then: the scheduler and the worker group stop below, before httpStateHandler.stop() would answer a pending
        // request filter or response transformer call with its 503
        this.httpStateHandler.stopDataPlaneHooks();
        this.scheduler.shutdown();
        if (!this.workerGroup.isShuttingDown()) {
            this.workerGroup.shutdownGracefully(100, 750, MILLISECONDS).syncUninterruptibly();
        }
        this.httpStateHandler.stop();
        if (this.extensionRegistry != null) {
            this.extensionRegistry.stop();
        }
    }

    @Override
    public void service(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse) {
        inFlightRequests.started();
        try {
            serve(httpServletRequest, httpServletResponse);
        } finally {
            inFlightRequests.finished();
        }
    }

    private void serve(HttpServletRequest httpServletRequest, HttpServletResponse httpServletResponse) {

        // what a response transformer is told; set once the request's Host has been checked
        AtomicBoolean proxying = new AtomicBoolean(true);
        ResponseWriter responseWriter = httpStateHandler.dataPlaneHooks() == null
            ? new ServletResponseWriter(configuration, new MockServerLogger(), httpServletResponse)
            : CoreDataPlaneWriters.servlet(configuration, new MockServerLogger(), httpServletResponse, httpStateHandler, proxying::get);
        HttpRequest request = null;
        boolean dataPlane = false;
        try {

            request = httpServletRequestToMockServerRequestDecoder.mapHttpServletRequestToMockServerRequest(httpServletRequest);
            final String hostHeader = request.getFirstHeader(HOST.toString());
            // checked for every request, so nothing the client sends decides whether the check runs; true when proxy
            // authentication is not configured. The servlet itself refuses only a request for another host without it
            final boolean proxyCredentialsAccepted = ProxyAuthenticationValidator.isAuthenticated(request, configuration.proxyAuthenticationUsername(), configuration.proxyAuthenticationPassword());
            if (isNotBlank(hostHeader)) {
                scheduler.submit(() -> configuration.addSubjectAlternativeName(hostHeader));
            }

            if (!httpStateHandler.handle(request, responseWriter, true)) {

                if (request.getPath().getValue().equals("/_mockserver_callback_websocket")) {

                    responseWriter.writeResponse(request, MockServerError.error(ErrorKind.NOT_SUPPORTED, "object callbacks, which a client registers over a WebSocket, are not supported when MockServer is deployed as a WAR")
                        .fix("use a class callback, or run MockServer as a server or container").build().toResponse(request, ErrorForm.TEXT), true);

                } else if (request.matches("PUT", PATH_PREFIX + "/status", "/status") ||
                    isNotBlank(configuration.livenessHttpGetPath()) && request.matches("GET", configuration.livenessHttpGetPath())) {

                    responseWriter.writeResponse(request, OK, portBindingSerializer.serialize(portBinding(httpServletRequest.getLocalPort())), "application/json");

                } else if (request.matches("PUT", PATH_PREFIX + "/bind", "/bind")) {

                    responseWriter.writeResponse(request, notSupportedInWar(request, "binding more ports"), true);

                } else if (request.matches("PUT", PATH_PREFIX + "/stop", "/stop")) {

                    responseWriter.writeResponse(request, notSupportedInWar(request, "stopping MockServer"), true);

                } else {

                    dataPlane = true;
                    String portExtension = "";
                    if (!(httpServletRequest.getLocalPort() == 443 && httpServletRequest.isSecure() || httpServletRequest.getLocalPort() == 80)) {
                        portExtension = ":" + httpServletRequest.getLocalPort();
                    }
                    Set<String> localAddresses = ImmutableSet.of(
                        httpServletRequest.getLocalAddr() + portExtension,
                        "localhost" + portExtension,
                        "127.0.0.1" + portExtension
                    );
                    // every request for another host is proxied here, so it needs the proxy credentials before it is
                    // matched against an expectation. One for the WAR itself (or with no Host) is a mock request, as on
                    // the Netty server: never forwarded, or it would reach the servlet container from its own address
                    boolean proxyingRequest = isNotBlank(hostHeader) && !localAddresses.contains(hostHeader);
                    proxying.set(proxyingRequest);
                    // authenticate before anything that can match an expectation (and so use up Times or move a
                    // scenario); a data-plane hook such as the request filter runs after this
                    if (!ServletDataPlaneAuthentication.isAuthenticated(configuration, mockServerLogger, httpStateHandler, httpServletRequest, request, responseWriter)) {
                        return;
                    }
                    if (proxyingRequest && !proxyCredentialsAccepted) {
                        actionHandler.writeProxyAuthenticationRequired(request, responseWriter);
                        return;
                    }
                    actionHandler.processAction(request, responseWriter, null, localAddresses, proxyingRequest, true);

                }
            }
        } catch (Throwable throwable) {
            if (request == null) {
                request = httpServletRequestToMockServerRequestDecoder.mapUndecodableServletRequest(httpServletRequest);
                // as HttpRequestHandler classifies a request: the liveness path is control plane too
                dataPlane = !HttpState.isControlPlanePathCandidate(request.getPath().getValue())
                    && !(isNotBlank(configuration.livenessHttpGetPath()) && request.matches("GET", configuration.livenessHttpGetPath()));
            }
            if (dataPlane && httpStateHandler.dataPlaneHooks() != null) {
                // untransformed, and only if no response or earlier failure has claimed the exchange
                TransformingWriter.failUnanswered(mockServerLogger, responseWriter, request, throwable);
            } else if (dataPlane) {
                // answered as a mock response, as HttpRequestHandler answers a data-plane failure
                String message = ControlPlaneFailureResponse.logUnexpectedFailure(mockServerLogger, request, throwable);
                responseWriter.writeResponse(request, ControlPlaneFailureResponse.dataPlaneFailureResponse(message), false);
            } else {
                ControlPlaneFailureResponse.write(mockServerLogger, responseWriter, request, throwable);
            }
        }
    }

    // the servlet container owns the ports and the lifecycle of a WAR
    private static org.mockserver.model.HttpResponse notSupportedInWar(HttpRequest request, String what) {
        return MockServerError.error(ErrorKind.NOT_SUPPORTED, what + " is not supported when MockServer is deployed as a WAR")
            .fix("use the servlet container to change ports or stop the application, or run MockServer as a server or container")
            .build().toResponse(request, ErrorForm.TEXT);
    }
}
