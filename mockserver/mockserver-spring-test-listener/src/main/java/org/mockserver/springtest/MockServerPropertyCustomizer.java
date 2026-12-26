package org.mockserver.springtest;

import org.mockserver.configuration.BinaryMessageFraming;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.socket.SocketAddresses;
import org.mockserver.socket.tls.ForwardProxyTLSX509CertificatesTrustManager;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockPropertySource;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.MergedContextConfiguration;
import org.springframework.test.context.support.TestPropertySourceUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.mockserver.configuration.Configuration.configuration;
import static org.slf4j.event.Level.WARN;

public class MockServerPropertyCustomizer implements ContextCustomizer {
    private static final Pattern MOCK_SERVER_PORT_PATTERN = Pattern.compile("\\$\\{mockServerPort}");
    private static final String MOCKSERVER_PROPERTY_PREFIX = "mockserver.";
    private static final MockServerLogger LOGGER = new MockServerLogger(MockServerPropertyCustomizer.class);
    /**
     * Configuration properties whose value is a map or a list of structured entries, which a single annotation string
     * cannot express; each is warned about and ignored.
     */
    static final Set<String> UNSUPPORTED_PROPERTIES = Collections.unmodifiableSet(new TreeSet<>(Arrays.asList(
        "logLevelOverrides", "controlPlaneJWTAuthenticationMatchingClaims", "proxyPass", "proxyPassMappings"
    )));
    /**
     * {@link Configuration} setters that are not configuration properties: they trigger an action or take a Java
     * object (a listener, a delay, a test stub) rather than a value.
     */
    static final Set<String> NOT_PROPERTIES = Collections.unmodifiableSet(new TreeSet<>(Arrays.asList(
        "rebuildTLSContext", "rebuildServerTLSContext", "logEventListener", "binaryProxyListener", "connectionDelay", "extensionTemplateHelperStub"
    )));
    private static final Map<String, Method> SIMPLE_SETTERS = simpleSetters();

    private static volatile ClientAndServer clientAndServer;
    private static volatile List<String> clientAndServerProperties = Collections.emptyList();

    private final List<String> properties;
    private final List<String> springProperties;
    private final List<String> mockServerProperties;

    MockServerPropertyCustomizer(List<String> properties) {
        this.properties = properties;
        this.springProperties = properties.stream()
            .filter(p -> !isMockServerProperty(p))
            .collect(Collectors.toList());
        this.mockServerProperties = properties.stream()
            .filter(MockServerPropertyCustomizer::isMockServerProperty)
            .collect(Collectors.toList());
    }

    private static boolean isMockServerProperty(String property) {
        return property != null && property.startsWith(MOCKSERVER_PROPERTY_PREFIX);
    }

    static synchronized ClientAndServer getOrCreateClientAndServer() {
        return getOrCreateClientAndServer(Collections.emptyList());
    }

    static synchronized ClientAndServer getOrCreateClientAndServer(List<String> mockServerProperties) {
        if (clientAndServer == null || !clientAndServer.isRunning()) {
            Configuration configuration = buildConfiguration(mockServerProperties);
            clientAndServer = ClientAndServer.startClientAndServer(configuration, 0);
            final ClientAndServer serverToStop = clientAndServer;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                serverToStop.stop();
                clientAndServer = null;
            }));
            clientAndServerProperties = new ArrayList<>(mockServerProperties);
        } else {
            warnIfPropertiesIgnored(clientAndServerProperties, mockServerProperties);
        }
        return clientAndServer;
    }

    /**
     * The JVM has one {@code @MockServerTest} server, configured by the first class that starts it. Names (never
     * values, which may be credentials) the {@code mockserver.*} keys a later class asked for that do not apply.
     */
    static void warnIfPropertiesIgnored(List<String> startedWith, List<String> requested) {
        Set<String> started = startedWith.stream().map(MockServerPropertyCustomizer::normalised).collect(Collectors.toSet());
        Set<String> ignored = requested.stream()
            .filter(property -> !started.contains(normalised(property)))
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!ignored.isEmpty()) {
            String keys = ignored.stream()
                .map(property -> property.contains("=") ? property.substring(0, property.indexOf('=')).trim() : property)
                .distinct()
                .collect(Collectors.joining(", "));
            logWarning("the shared @MockServerTest server is already running with the mockserver.* properties of the first test class that started it,"
                + " so these properties of a later test class are ignored: " + keys
                + "; give every @MockServerTest class the same mockserver.* properties, or use @MockServerInstance for a server with its own settings");
        }
    }

    @Override
    public void customizeContext(ConfigurableApplicationContext context, MergedContextConfiguration mergedConfig) {
        exposePorts(context, getOrCreateClientAndServer(mockServerProperties), springProperties);
    }

    /**
     * Sets {@code mockServerPort} and {@code mockServerDnsPort} (-1 when DNS mocking is not on) in the context's
     * environment, where a {@code ${mockServerDnsPort}} in a property is resolved when it is read.
     */
    static void exposePorts(ConfigurableApplicationContext context, ClientAndServer server, List<String> springProperties) {
        int port = server.getPort();
        int dnsPort = server.getDnsPort();

        context
            .getEnvironment()
            .getPropertySources()
            .addLast(new MockPropertySource().withProperty("mockServerPort", port).withProperty("mockServerDnsPort", dnsPort));

        springProperties.forEach(property -> {
                String replacement = MOCK_SERVER_PORT_PATTERN.matcher(property).replaceAll(String.valueOf(port));
                TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, replacement);
            }
        );
    }

    static Configuration buildConfiguration(List<String> mockServerProperties) {
        Configuration config = configuration();
        for (String property : mockServerProperties) {
            int equalsIndex = property.indexOf('=');
            if (equalsIndex < 0) {
                logWarning("ignoring malformed property (no '=' found): " + property);
                continue;
            }
            String fullKey = property.substring(0, equalsIndex).trim();
            String value = property.substring(equalsIndex + 1).trim();

            if (!fullKey.startsWith(MOCKSERVER_PROPERTY_PREFIX)) {
                continue;
            }
            String key = fullKey.substring(MOCKSERVER_PROPERTY_PREFIX.length());

            try {
                applyProperty(config, key, value);
            } catch (IllegalArgumentException e) {
                logWarning("failed to apply property " + fullKey + ": " + e.getMessage());
            }
        }
        return config;
    }

    @SuppressWarnings("deprecation")
    private static void applyProperty(Configuration config, String key, String value) {
        switch (key) {
            // --- String properties ---
            case "initializationClass":
                config.initializationClass(value);
                break;
            case "initializationJsonPath":
                config.initializationJsonPath(value);
                break;
            case "initializationOpenAPIPath":
                config.initializationOpenAPIPath(value);
                break;
            case "extensions":
                // per instance: each @MockServerInstance builds its own Configuration, so each loads its own extensions
                config.extensions(value);
                break;
            case "extensionScanning":
                config.extensionScanning(parseStrictBoolean(value, key));
                break;
            case "extensionStartTimeoutMillis":
                config.extensionStartTimeoutMillis(Long.parseLong(value));
                break;
            case "extensionAdminMaxInFlight":
                config.extensionAdminMaxInFlight(Integer.parseInt(value));
                break;
            case "extensionAdminTimeoutMillis":
                config.extensionAdminTimeoutMillis(Long.parseLong(value));
                break;
            case "extensionListenerQueueSize":
                config.extensionListenerQueueSize(Integer.parseInt(value));
                break;
            case "extensionListenerMaxBytes":
                config.extensionListenerMaxBytes(Long.parseLong(value));
                break;
            case "extensionHelperTimeoutMillis":
                config.extensionHelperTimeoutMillis(Long.parseLong(value));
                break;
            case "extensionHelperMaxInFlight":
                config.extensionHelperMaxInFlight(Integer.parseInt(value));
                break;
            case "extensionDataPlaneMaxInFlight":
                config.extensionDataPlaneMaxInFlight(Integer.parseInt(value));
                break;
            case "extensionDataPlaneTimeoutMillis":
                config.extensionDataPlaneTimeoutMillis(Long.parseLong(value));
                break;
            case "openAPIContextPathPrefix":
                config.openAPIContextPathPrefix(value);
                break;
            case "persistedExpectationsPath":
                config.persistedExpectationsPath(value);
                break;
            case "memoryUsageCsvDirectory":
                config.memoryUsageCsvDirectory(value);
                break;
            case "localBoundIP":
                config.localBoundIP(value);
                break;
            case "corsAllowOrigin":
                config.corsAllowOrigin(value);
                break;
            case "controlPlaneCorsAllowOrigin":
                config.controlPlaneCorsAllowOrigin(value);
                break;
            case "controlPlaneTrustedHostSuffixes":
                config.controlPlaneTrustedHostSuffixes(value);
                break;
            case "corsAllowMethods":
                config.corsAllowMethods(value);
                break;
            case "corsAllowHeaders":
                config.corsAllowHeaders(value);
                break;
            case "javascriptAllowedClasses":
                config.javascriptAllowedClasses(value);
                break;
            case "javascriptDisallowedClasses":
                config.javascriptDisallowedClasses(value);
                break;
            case "javascriptDisallowedText":
                config.javascriptDisallowedText(value);
                break;
            case "velocityDisallowedText":
                config.velocityDisallowedText(value);
                break;
            case "mustacheDisallowedText":
                config.mustacheDisallowedText(value);
                break;
            case "forwardProxyAuthenticationUsername":
                config.forwardProxyAuthenticationUsername(value);
                break;
            case "forwardProxyAuthenticationPassword":
                config.forwardProxyAuthenticationPassword(value);
                break;
            case "proxyAuthenticationRealm":
                config.proxyAuthenticationRealm(value);
                break;
            case "proxyAuthenticationUsername":
                config.proxyAuthenticationUsername(value);
                break;
            case "proxyAuthenticationPassword":
                config.proxyAuthenticationPassword(value);
                break;
            case "noProxyHosts":
                config.noProxyHosts(value);
                break;
            case "livenessHttpGetPath":
                config.livenessHttpGetPath(value);
                break;
            case "controlPlaneTLSMutualAuthenticationCAChain":
                config.controlPlaneTLSMutualAuthenticationCAChain(value);
                break;
            case "controlPlanePrivateKeyPath":
                config.controlPlanePrivateKeyPath(value);
                break;
            case "controlPlaneX509CertificatePath":
                config.controlPlaneX509CertificatePath(value);
                break;
            case "controlPlaneJWTAuthenticationJWKSource":
                config.controlPlaneJWTAuthenticationJWKSource(value);
                break;
            case "controlPlaneJWTAuthenticationExpectedAudience":
                config.controlPlaneJWTAuthenticationExpectedAudience(value);
                break;
            case "tlsProtocols":
                config.tlsProtocols(value);
                break;
            case "directoryToSaveDynamicSSLCertificate":
                config.directoryToSaveDynamicSSLCertificate(value);
                break;
            case "sslCertificateDomainName":
                config.sslCertificateDomainName(value);
                break;
            case "certificateAuthorityPrivateKey":
                config.certificateAuthorityPrivateKey(value);
                break;
            case "certificateAuthorityCertificate":
                config.certificateAuthorityCertificate(value);
                break;
            case "privateKeyPath":
                config.privateKeyPath(value);
                break;
            case "x509CertificatePath":
                config.x509CertificatePath(value);
                break;
            case "tlsMutualAuthenticationCertificateChain":
                config.tlsMutualAuthenticationCertificateChain(value);
                break;
            case "forwardProxyTLSCustomTrustX509Certificates":
                config.forwardProxyTLSCustomTrustX509Certificates(value);
                break;
            case "forwardProxyPrivateKey":
                config.forwardProxyPrivateKey(value);
                break;
            case "forwardProxyCertificateChain":
                config.forwardProxyCertificateChain(value);
                break;

            // --- String property with special overload (logLevel) ---
            case "logLevel":
                config.logLevel(value);
                break;

            // --- Boolean properties ---
            case "disableSystemOut":
                config.disableSystemOut(parseStrictBoolean(value, key));
                break;
            case "disableLogging":
                config.disableLogging(parseStrictBoolean(value, key));
                break;
            case "detailedMatchFailures":
                config.detailedMatchFailures(parseStrictBoolean(value, key));
                break;
            case "launchUIForLogLevelDebug":
                config.launchUIForLogLevelDebug(parseStrictBoolean(value, key));
                break;
            case "metricsEnabled":
                config.metricsEnabled(parseStrictBoolean(value, key));
                break;
            case "mcpEnabled":
                config.mcpEnabled(parseStrictBoolean(value, key));
                break;
            case "compactLogFormat":
                config.compactLogFormat(parseStrictBoolean(value, key));
                break;
            case "outputMemoryUsageCsv":
                config.outputMemoryUsageCsv(parseStrictBoolean(value, key));
                break;
            case "matchersFailFast":
                config.matchersFailFast(parseStrictBoolean(value, key));
                break;
            case "alwaysCloseSocketConnections":
                config.alwaysCloseSocketConnections(parseStrictBoolean(value, key));
                break;
            case "http1PipeliningInOrder":
                logWarning("mockserver." + key + " was removed in 9.3.0 and is ignored: HTTP/1.1 requests pipelined on one connection are always answered in the order they arrived");
                break;
            case "useSemicolonAsQueryParameterSeparator":
                config.useSemicolonAsQueryParameterSeparator(parseStrictBoolean(value, key));
                break;
            case "assumeAllRequestsAreHttp":
                config.assumeAllRequestsAreHttp(parseStrictBoolean(value, key));
                break;
            case "forwardBinaryRequestsWithoutWaitingForResponse":
            case "forwardBinaryRequestsUseSingleConnection":
                logWarning("mockserver." + key + " was removed in 9.0.0 and is ignored: a proxied binary connection is always relayed on one upstream connection");
                break;
            case "matchBinaryExpectationsWhenProxying":
                config.matchBinaryExpectationsWhenProxying(parseStrictBoolean(value, key));
                break;
            case "forwardBinaryServerFirstWaitMillis":
                config.forwardBinaryServerFirstWaitMillis(Long.parseLong(value));
                break;
            case "binaryMessageLengthIncludesPrefix":
                config.binaryMessageLengthIncludesPrefix(parseStrictBoolean(value, key));
                break;
            case "enableCORSForAPI":
                config.enableCORSForAPI(parseStrictBoolean(value, key));
                break;
            case "enableCORSForAllResponses":
                config.enableCORSForAllResponses(parseStrictBoolean(value, key));
                break;
            case "corsAllowCredentials":
                config.corsAllowCredentials(parseStrictBoolean(value, key));
                break;
            case "velocityDisallowClassLoading":
                config.velocityDisallowClassLoading(parseStrictBoolean(value, key));
                break;
            case "templateFailureAsServerError":
                config.templateFailureAsServerError(parseStrictBoolean(value, key));
                break;
            case "openAPIResponseValidation":
                config.openAPIResponseValidation(parseStrictBoolean(value, key));
                break;
            case "watchInitializationJson":
                config.watchInitializationJson(parseStrictBoolean(value, key));
                break;
            case "persistExpectations":
                config.persistExpectations(parseStrictBoolean(value, key));
                break;
            case "attemptToProxyIfNoMatchingExpectation":
                config.attemptToProxyIfNoMatchingExpectation(parseStrictBoolean(value, key));
                break;
            case "dnsEnabled":
                config.dnsEnabled(parseStrictBoolean(value, key));
                break;
            case "dnsPort":
                int dnsPort;
                try {
                    dnsPort = Integer.parseInt(value);
                } catch (NumberFormatException nfe) {
                    throw new IllegalArgumentException("mockserver.dnsPort must be an integer between 0 and 65535, got: " + value);
                }
                if (dnsPort < 0 || dnsPort > 65535) {
                    throw new IllegalArgumentException("mockserver.dnsPort must be between 0 and 65535, got: " + dnsPort);
                }
                config.dnsPort(dnsPort);
                break;
            case "proxyRemoteHost":
                config.proxyRemoteHost(value);
                break;
            case "proxyRemotePort":
                int port;
                try {
                    port = Integer.parseInt(value);
                } catch (NumberFormatException nfe) {
                    throw new IllegalArgumentException("mockserver.proxyRemotePort must be an integer between 1 and 65535, got: " + value);
                }
                if (port < 1 || port > 65535) {
                    throw new IllegalArgumentException("mockserver.proxyRemotePort must be between 1 and 65535, got: " + port);
                }
                config.proxyRemotePort(port);
                break;
            case "forwardAdjustHostHeader":
                config.forwardAdjustHostHeader(parseStrictBoolean(value, key));
                break;
            case "forwardDefaultHostHeader":
                config.forwardDefaultHostHeader(value);
                break;
            case "controlPlaneTLSMutualAuthenticationRequired":
                config.controlPlaneTLSMutualAuthenticationRequired(parseStrictBoolean(value, key));
                break;
            case "controlPlaneJWTAuthenticationRequired":
                config.controlPlaneJWTAuthenticationRequired(parseStrictBoolean(value, key));
                break;
            case "proactivelyInitialiseTLS":
                config.proactivelyInitialiseTLS(parseStrictBoolean(value, key));
                break;
            case "dynamicallyCreateCertificateAuthorityCertificate":
                config.dynamicallyCreateCertificateAuthorityCertificate(parseStrictBoolean(value, key));
                break;
            case "preventCertificateDynamicUpdate":
                config.preventCertificateDynamicUpdate(parseStrictBoolean(value, key));
                break;
            case "tlsMutualAuthenticationRequired":
                config.tlsMutualAuthenticationRequired(parseStrictBoolean(value, key));
                break;
            case "tlsMutualAuthenticationAllowBundledCa":
                config.tlsMutualAuthenticationAllowBundledCa(parseStrictBoolean(value, key));
                break;

            // --- Integer properties ---
            case "maxExpectations":
                config.maxExpectations(Integer.parseInt(value));
                break;
            case "maxLogEntries":
                config.maxLogEntries(Integer.parseInt(value));
                break;
            case "maxLoggedMatchFailures":
                config.maxLoggedMatchFailures(Integer.parseInt(value));
                break;
            case "maxWebSocketExpectations":
                config.maxWebSocketExpectations(Integer.parseInt(value));
                break;
            case "nioEventLoopThreadCount":
                config.nioEventLoopThreadCount(Integer.parseInt(value));
                break;
            case "actionHandlerThreadCount":
                config.actionHandlerThreadCount(Integer.parseInt(value));
                break;
            case "clientNioEventLoopThreadCount":
                config.clientNioEventLoopThreadCount(Integer.parseInt(value));
                break;
            case "webSocketClientEventLoopThreadCount":
                config.webSocketClientEventLoopThreadCount(Integer.parseInt(value));
                break;
            case "maxInitialLineLength":
                config.maxInitialLineLength(Integer.parseInt(value));
                break;
            case "maxHeaderSize":
                config.maxHeaderSize(Integer.parseInt(value));
                break;
            case "maxChunkSize":
                config.maxChunkSize(Integer.parseInt(value));
                break;
            case "corsMaxAgeInSeconds":
                config.corsMaxAgeInSeconds(Integer.parseInt(value));
                break;
            case "maximumNumberOfRequestToReturnInVerificationFailure":
                config.maximumNumberOfRequestToReturnInVerificationFailure(Integer.parseInt(value));
                break;
            case "binaryMessageLengthPrefixBytes":
                config.binaryMessageLengthPrefixBytes(Integer.parseInt(value.trim()));
                break;
            case "binaryMessageLengthPrefixOffset":
                config.binaryMessageLengthPrefixOffset(Integer.parseInt(value.trim()));
                break;

            // --- Long properties (note: property names differ from setter names) ---
            case "maxFutureTimeout":
                config.maxFutureTimeoutInMillis(Long.parseLong(value));
                break;
            case "maxSocketTimeout":
                config.maxSocketTimeoutInMillis(Long.parseLong(value));
                break;
            case "socketConnectionTimeout":
                config.socketConnectionTimeoutInMillis(Long.parseLong(value));
                break;

            // --- Long properties (property name matches setter name) ---
            case "breakpointTimeoutMillis":
                config.breakpointTimeoutMillis(Long.parseLong(value));
                break;
            case "javascriptTemplateExecutionTimeout":
                config.javascriptTemplateExecutionTimeout(Long.parseLong(value));
                break;
            case "velocityTemplateExecutionTimeout":
                config.velocityTemplateExecutionTimeout(Long.parseLong(value));
                break;

            // --- InetSocketAddress properties ---
            case "forwardHttpProxy":
                config.forwardHttpProxy(parseInetSocketAddress(value, "mockserver.forwardHttpProxy"));
                break;
            case "forwardHttpsProxy":
                config.forwardHttpsProxy(parseInetSocketAddress(value, "mockserver.forwardHttpsProxy"));
                break;
            case "forwardSocksProxy":
                config.forwardSocksProxy(parseInetSocketAddress(value, "mockserver.forwardSocksProxy"));
                break;

            // --- Enum property ---
            case "forwardProxyTLSX509CertificatesTrustManagerType":
                config.forwardProxyTLSX509CertificatesTrustManagerType(
                    ForwardProxyTLSX509CertificatesTrustManager.valueOf(value));
                break;
            case "binaryMessageFraming":
                config.binaryMessageFraming(BinaryMessageFraming.valueOf(value.trim().toUpperCase(Locale.ROOT)));
                break;
            case "binaryMessageLengthPrefixByteOrder":
                config.binaryMessageLengthPrefixByteOrder(ConfigurationProperties.parseByteOrder(value));
                break;

            // --- Set<String> properties (comma-separated) ---
            case "sslSubjectAlternativeNameDomains":
                config.sslSubjectAlternativeNameDomains(splitAndTrim(value));
                break;
            case "sslSubjectAlternativeNameIps":
                config.sslSubjectAlternativeNameIps(splitAndTrim(value));
                break;
            case "controlPlaneJWTAuthenticationRequiredClaims":
                config.controlPlaneJWTAuthenticationRequiredClaims(
                    new HashSet<>(Arrays.asList(splitAndTrim(value))));
                break;
            case "controlPlaneOidcRequiredScopes":
                config.controlPlaneOidcRequiredScopes(new HashSet<>(Arrays.asList(splitAndTrim(value))));
                break;
            case "loadGenerationMetricLabels":
                config.loadGenerationMetricLabels(Arrays.stream(splitAndTrim(value)).filter(label -> !label.isEmpty()).collect(Collectors.toList()));
                break;

            default:
                if (UNSUPPORTED_PROPERTIES.contains(key)) {
                    logWarning("property mockserver." + key + " cannot be set via @MockServerTest"
                        + " (complex type not supported); use ConfigurationProperties or a properties file instead");
                } else if (!applyWithSetter(config, key, value)) {
                    logWarning("mockserver." + key + " is ignored: it is not a per-instance setting that @MockServerTest can apply;"
                        + " if it is a MockServer property that applies to the whole JVM, set it as a system property or in mockserver.properties");
                }
                break;
        }
    }

    /**
     * Applies a property with a single-argument {@link Configuration} setter of the same name whose parameter is a
     * String, boolean, integer, long or double. Returns false when there is no such setter.
     */
    private static boolean applyWithSetter(Configuration config, String key, String value) {
        Method setter = SIMPLE_SETTERS.get(key);
        if (setter == null) {
            return false;
        }
        Class<?> type = setter.getParameterTypes()[0];
        Object argument;
        if (type == String.class) {
            argument = value;
        } else if (type == Boolean.class || type == boolean.class) {
            argument = parseStrictBoolean(value, key);
        } else if (type == Integer.class || type == int.class) {
            argument = Integer.valueOf(value);
        } else if (type == Long.class || type == long.class) {
            argument = Long.valueOf(value);
        } else {
            argument = Double.valueOf(value);
        }
        try {
            setter.invoke(config, argument);
        } catch (IllegalAccessException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        } catch (InvocationTargetException e) {
            // thrown as the explicit cases' setters throw it: an invalid value is warned about, anything else fails
            if (e.getCause() instanceof RuntimeException) {
                throw (RuntimeException) e.getCause();
            }
            if (e.getCause() instanceof Error) {
                throw (Error) e.getCause();
            }
            throw new IllegalArgumentException(String.valueOf(e.getCause()), e.getCause());
        }
        return true;
    }

    private static Map<String, Method> simpleSetters() {
        List<Class<?>> simpleTypes = Arrays.asList(String.class, Boolean.class, boolean.class, Integer.class, int.class, Long.class, long.class, Double.class, double.class);
        Map<String, Method> setters = new HashMap<>();
        for (Method method : Configuration.class.getMethods()) {
            if (method.getDeclaringClass() == Configuration.class
                && !Modifier.isStatic(method.getModifiers())
                && method.getReturnType() == Configuration.class
                && method.getParameterCount() == 1
                && simpleTypes.contains(method.getParameterTypes()[0])
                && !NOT_PROPERTIES.contains(method.getName())) {
                setters.putIfAbsent(method.getName(), method);
            }
        }
        return Collections.unmodifiableMap(setters);
    }

    private static String normalised(String property) {
        int equalsIndex = property.indexOf('=');
        return equalsIndex < 0 ? property.trim() : property.substring(0, equalsIndex).trim() + "=" + property.substring(equalsIndex + 1).trim();
    }

    private static boolean parseStrictBoolean(String value, String propertyName) {
        if ("true".equalsIgnoreCase(value)) {
            return true;
        } else if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(
            "mockserver." + propertyName + " must be 'true' or 'false', got: " + value);
    }

    private static String[] splitAndTrim(String value) {
        String[] parts = value.split(",");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        return parts;
    }

    private static InetSocketAddress parseInetSocketAddress(String value, String propertyName) {
        try {
            java.net.URI uri = new java.net.URI("https://" + value);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || port == -1) {
                throw new IllegalArgumentException(
                    propertyName + " must be in host:port format, got: " + value);
            }
            // a name is looked up for each connection to the proxy, not once here
            return SocketAddresses.unresolvedUnlessIpLiteral(host, port);
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException(
                propertyName + " must be in host:port format, got: " + value, e);
        }
    }

    private static void logWarning(String message) {
        if (MockServerLogger.isEnabled(WARN)) {
            LOGGER.logEvent(
                new LogEntry()
                    .setLogLevel(WARN)
                    .setMessageFormat(message)
            );
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || getClass() != other.getClass()) {
            return false;
        }
        MockServerPropertyCustomizer that = (MockServerPropertyCustomizer) other;
        return Objects.equals(properties, that.properties);
    }

    @Override
    public int hashCode() {
        return Objects.hash(properties);
    }
}
