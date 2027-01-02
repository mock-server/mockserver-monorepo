package org.mockserver.logging;

import com.google.common.annotations.VisibleForTesting;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.log.model.LogEntry;
import org.mockserver.mock.HttpState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.logging.LogManager;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.log.model.LogEntry.LogMessageType.*;
import static org.mockserver.log.model.LogEntry.LogMessageTypeCategory.resolveEffectiveLevel;
import static org.slf4j.event.Level.ERROR;

/**
 * @author jamesdbloom
 */
public class MockServerLogger {

    private static volatile Consumer<LogEntry> globalLogEventListener;

    static {
        // Only install the default java.util.logging format here. This static initializer
        // MUST NOT read ConfigurationProperties: MockServerLogger and ConfigurationProperties
        // reference each other, and if MockServerLogger.<clinit> touched ConfigurationProperties
        // two threads first-touching the two classes concurrently would deadlock on their class
        // init locks (the cause of the reverted parallel-Surefire deadlock). The configured log
        // level is applied separately by configureLogger(), invoked from ConfigurationProperties'
        // static initializer (once its properties are loaded) and from its log-level / system-out
        // setters.
        Slf4jProviderFallback.selectBundledProviderIfNoneRegistered();
        installDefaultJavaLoggingFormat();
    }

    /**
     * Installs the default java.util.logging handler and format. Deliberately free of any
     * {@link ConfigurationProperties} dependency so it is safe to run from this class's static
     * initializer. The format (including the MockServer version) is identical to the default
     * previously installed by {@link #configureLogger()}, so log output formatting is unchanged.
     */
    private static void installDefaultJavaLoggingFormat() {
        try {
            if (System.getProperty("java.util.logging.config.file") == null && System.getProperty("java.util.logging.config.class") == null) {
                LogManager.getLogManager().readConfiguration(new ByteArrayInputStream(("" +
                    "handlers=org.mockserver.logging.StandardOutConsoleHandler" + NEW_LINE +
                    "org.mockserver.logging.StandardOutConsoleHandler.level=ALL" + NEW_LINE +
                    "org.mockserver.logging.StandardOutConsoleHandler.formatter=org.mockserver.logging.MockServerLogFormatter" + NEW_LINE +
                    "org.mockserver.level=INFO" + NEW_LINE +
                    "io.netty.level=WARNING" + NEW_LINE +
                    kafkaClientLevels("WARNING")).getBytes(UTF_8)));
            }
        } catch (Throwable throwable) {
            // Deliberate stderr fallback (NOT a logging-convention violation): this is the logging
            // subsystem's own bootstrap failure path, before logging is even configured. Routing this
            // through logEvent()/the slf4j convention is impossible here because logEvent() reads
            // ConfigurationProperties (disableLogging, logLevel), which would re-introduce the
            // MockServerLogger <-> ConfigurationProperties class-init dependency this method exists to
            // avoid (the cause of the reverted parallel-Surefire deadlock). System.err is the only
            // safe sink at this point (explicit stream form to make the stderr target deliberate).
            throwable.printStackTrace(System.err);
        }
    }

    static String javaLoggingConfiguration(String javaLoggerLogLevel, boolean systemOut, boolean json) {
        return (systemOut ? "handlers=org.mockserver.logging.StandardOutConsoleHandler" + NEW_LINE +
            "org.mockserver.logging.StandardOutConsoleHandler.level=ALL" + NEW_LINE +
            "org.mockserver.logging.StandardOutConsoleHandler.formatter=" + (json ? MockServerJsonLogFormatter.class : MockServerLogFormatter.class).getName() + NEW_LINE : "") +
            "org.mockserver.level=" + javaLoggerLogLevel + NEW_LINE +
            "io.netty.level=" + (Arrays.asList("TRACE", "FINEST").contains(javaLoggerLogLevel) ? "FINE" : "WARNING") + NEW_LINE +
            kafkaClientLevels(Arrays.asList("FINE", "FINEST").contains(javaLoggerLogLevel) ? "INFO" : "WARNING");
    }

    // the Kafka client logs its whole configuration at INFO each time a client is created; the second line is the
    // client relocated into the no-dependencies jar
    private static String kafkaClientLevels(String level) {
        return "org.apache.kafka.level=" + level + NEW_LINE + "shaded_package.org.apache.kafka.level=" + level;
    }

    public static void configureLogger() {
        try {
            if (System.getProperty("java.util.logging.config.file") == null && System.getProperty("java.util.logging.config.class") == null) {
                installDefaultJavaLoggingFormat();
                boolean json = jsonLogFormat();
                if (isNotBlank(ConfigurationProperties.javaLoggerLogLevel())) {
                    String loggingConfiguration = javaLoggingConfiguration(ConfigurationProperties.javaLoggerLogLevel(), !ConfigurationProperties.disableSystemOut(), json);
                    LogManager.getLogManager().readConfiguration(new ByteArrayInputStream(loggingConfiguration.getBytes(UTF_8)));
                }
                JsonLogFields.formatterInstalled = json && !ConfigurationProperties.disableSystemOut() && isNotBlank(ConfigurationProperties.javaLoggerLogLevel());
            }
        } catch (Throwable throwable) {
            new MockServerLogger().logEvent(
                new LogEntry()
                    .setType(SERVER_CONFIGURATION)
                    .setLogLevel(ERROR)
                    .setMessageFormat("exception while configuring Java logging - " + throwable.getMessage())
                    .setThrowable(throwable)
            );
        }
    }

    // an unknown value is reported once per value, so a repeated configureLogger() does not repeat it
    private static volatile String reportedUnknownLogFormat;

    private static boolean jsonLogFormat() {
        String logFormat = ConfigurationProperties.logFormat();
        if (!logFormat.equals("json") && !logFormat.equals("text") && !logFormat.equals(reportedUnknownLogFormat)) {
            reportedUnknownLogFormat = logFormat;
            new MockServerLogger().logEvent(
                new LogEntry()
                    .setType(SERVER_CONFIGURATION)
                    .setLogLevel(Level.WARN)
                    .setMessageFormat("unknown logFormat:{}so writing text log lines, set logFormat to text or json")
                    .setArguments(logFormat)
            );
        }
        return logFormat.equals("json");
    }

    private final Configuration configuration;
    private final Logger logger;
    private HttpState httpStateHandler;
    // the limiters that have logged through this logger, created on the first failure; weak, so a discarded handler's limiter goes
    private Set<RepeatedFailureLog> repeatedFailureLogs;

    @VisibleForTesting
    public MockServerLogger() {
        this(MockServerLogger.class);
    }

    @VisibleForTesting
    public MockServerLogger(final Logger logger) {
        this.configuration = null;
        this.logger = logger;
        this.httpStateHandler = null;
    }

    @VisibleForTesting
    public MockServerLogger(final Configuration configuration, final Logger logger) {
        this.configuration = configuration;
        this.logger = logger;
        this.httpStateHandler = null;
    }

    public MockServerLogger(final Class<?> loggerClass) {
        this.configuration = null;
        this.logger = LoggerFactory.getLogger(loggerClass);
        this.httpStateHandler = null;
    }

    public MockServerLogger(final Configuration configuration, final Class<?> loggerClass) {
        this.configuration = configuration;
        this.logger = LoggerFactory.getLogger(loggerClass);
        this.httpStateHandler = null;
    }

    public MockServerLogger(final @Nullable HttpState httpStateHandler) {
        this.configuration = null;
        this.logger = null;
        this.httpStateHandler = httpStateHandler;
    }

    public MockServerLogger(final Configuration configuration, final @Nullable HttpState httpStateHandler) {
        this.configuration = configuration;
        this.logger = null;
        this.httpStateHandler = httpStateHandler;
    }

    /**
     * The {@link Configuration} this logger was constructed with, or {@code null} when it was built
     * without one (test-support constructors, client-side use).
     *
     * <p>Exposed because {@code MockServerLogger} is already the configuration carrier threaded
     * through the whole matcher graph: matchers such as {@code RegexStringMatcher},
     * {@code XPathMatcher} and {@code JsonStringMatcher} — and the shared
     * {@code MatchingTimeoutExecutor} — are constructed with a logger and nothing else, yet must
     * honour instance-scoped matching settings ({@code regexMatchingTimeoutMillis} and
     * {@code xpathMatchingTimeoutMillis}, settable over {@code PUT /mockserver/configuration}, and the
     * startup-only {@code customJsonUnitMatchersClass}). Reading the configuration off the logger they already
     * hold avoids threading a second parameter through ~15 matcher construction sites for values
     * those sites never otherwise touch.
     *
     * <p>Callers MUST treat {@code null} as "no instance configured" and fall back to
     * {@link ConfigurationProperties}, exactly as {@link #isEnabledForInstance(Level)} and
     * {@link #isDisableLogging()} already do.
     */
    public Configuration getConfiguration() {
        return configuration;
    }

    public MockServerLogger setHttpStateHandler(HttpState httpStateHandler) {
        this.httpStateHandler = httpStateHandler;
        return this;
    }

    synchronized void trackRepeatedFailures(RepeatedFailureLog repeatedFailureLog) {
        if (repeatedFailureLogs == null) {
            repeatedFailureLogs = Collections.newSetFromMap(new WeakHashMap<>());
        }
        repeatedFailureLogs.add(repeatedFailureLog);
    }

    /**
     * For a reset and a log clear: every {@link RepeatedFailureLog} that logged through this logger logs the
     * count of the failures it left out and forgets them, so the same failure afterwards is logged again.
     */
    public void logRepeatedFailureCountsAndForget() {
        List<RepeatedFailureLog> tracked;
        synchronized (this) {
            if (repeatedFailureLogs == null) {
                return;
            }
            tracked = new ArrayList<>(repeatedFailureLogs);
        }
        for (RepeatedFailureLog repeatedFailureLog : tracked) {
            repeatedFailureLog.logAllCountsAndForget();
        }
    }

    public static void setGlobalLogEventListener(Consumer<LogEntry> listener) {
        globalLogEventListener = listener;
    }

    public void logEvent(LogEntry logEntry) {
        if (logEntry.getType() == RECEIVED_REQUEST
            || logEntry.getType() == FORWARDED_REQUEST
            || logEntry.getType() == EXPECTATION_RESPONSE
            || logEntry.isAlwaysLog()
            || isEnabledForInstance(logEntry.getLogLevel())) {
            Consumer<LogEntry> listener = globalLogEventListener;
            if (listener != null) {
                listener.accept(logEntry);
            }
            if (httpStateHandler != null) {
                httpStateHandler.log(logEntry);
            } else if (configuration != null) {
                writeToSystemOut(logger, logEntry, configuration);
            } else {
                writeToSystemOut(logger, logEntry);
            }
        }
    }

    public boolean isEnabledForInstance(final Level level) {
        if (configuration != null) {
            return isEnabled(level, configuration.logLevel());
        }
        return isEnabled(level, ConfigurationProperties.logLevel());
    }

    public boolean isDisableLogging() {
        if (configuration != null) {
            return configuration.disableLogging();
        }
        return ConfigurationProperties.disableLogging();
    }

    /**
     * Writes the entry's message to {@code logger} when the configuration enables its level. The message is not
     * rendered when nothing would print it, such as a java.util.logging logger with no handler once
     * {@code disableSystemOut} is set; every other reader renders it from the entry when it reads it.
     */
    public static void writeToSystemOut(Logger logger, LogEntry logEntry, Configuration configuration) {
        if (!configuration.disableLogging()) {
            Level effectiveLevel = resolveEffectiveLevel(logEntry.getType(), configuration.logLevelOverrides(), configuration.logLevel());
            if ((logEntry.isAlwaysLog() || isEnabled(logEntry.getLogLevel(), effectiveLevel)) && !LogOutputProbe.discards(logger, logEntry.getLogLevel())) {
                LogEntry.RedactedView redacted = logEntry.redactedView(configuration);
                String message = redacted.getMessage();
                if (isNotBlank(message)) {
                    writeLogEntry(logger, logEntry, redacted, message, configuration.compactLogFormat());
                }
            }
        }
    }

    public static void writeToSystemOut(Logger logger, LogEntry logEntry) {
        if (!ConfigurationProperties.disableLogging()) {
            Level effectiveLevel = resolveEffectiveLevel(logEntry.getType(), ConfigurationProperties.logLevelOverrides(), ConfigurationProperties.logLevel());
            if ((logEntry.isAlwaysLog() || isEnabled(logEntry.getLogLevel(), effectiveLevel)) && !LogOutputProbe.discards(logger, logEntry.getLogLevel())) {
                LogEntry.RedactedView redacted = logEntry.redactedView(null);
                String message = redacted.getMessage();
                if (isNotBlank(message)) {
                    writeLogEntry(logger, logEntry, redacted, message, ConfigurationProperties.compactLogFormat());
                }
            }
        }
    }

    // the rendered message is passed in: an entry quoting a request does not memoise it, so rendering twice costs twice
    private static void writeLogEntry(Logger logger, LogEntry logEntry, LogEntry.RedactedView redacted, String renderedMessage, boolean compact) {
        String message = compact ? redacted.getCompactMessage() : renderedMessage;
        Throwable throwable = redacted.getThrowable();
        if (JsonLogFields.formatterInstalled && LogOutputProbe.writesToJavaUtilLogging(logger)) {
            // the JSON formatter writes the port, type and correlation id as fields, from this entry;
            // a logger bound to another SLF4J backend never reaches it, so it keeps the text line's port prefix
            JsonLogFields.ENTRY_BEING_WRITTEN.set(logEntry);
            try {
                write(logger, logEntry.getLogLevel(), message, throwable);
            } finally {
                JsonLogFields.ENTRY_BEING_WRITTEN.remove();
            }
            return;
        }
        write(logger, logEntry.getLogLevel(), portInformation(logEntry) + message, throwable);
    }

    private static void write(Logger logger, Level level, String message, Throwable throwable) {
        switch (level) {
            case ERROR:
                logger.error(message, throwable);
                break;
            case WARN:
                logger.warn(message, throwable);
                break;
            case INFO:
                logger.info(message, throwable);
                break;
            case DEBUG:
                logger.debug(message, throwable);
                break;
            case TRACE:
                logger.trace(message, throwable);
                break;
        }
    }

    private static String portInformation(LogEntry logEntry) {
        Integer port = logEntry.getPort();
        if (port != null) {
            return port + " ";
        } else {
            return "";
        }
    }

    public static boolean isEnabled(final Level level) {
        return isEnabled(level, ConfigurationProperties.logLevel());
    }

    public static boolean isEnabled(final Level level, final Level configuredLevel) {
        return configuredLevel != null && level.toInt() >= configuredLevel.toInt();
    }
}
