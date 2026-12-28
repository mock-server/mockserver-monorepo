package org.mockserver.logging;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.model.LogEntry;
import org.slf4j.event.Level;
import org.slf4j.helpers.LegacyAbstractLogger;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.Assume.assumeFalse;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.log.model.LogEntry.LogMessageType.SERVER_CONFIGURATION;
import static org.mockserver.log.model.LogEntry.LogMessageTypeCategory.resolveEffectiveLevel;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;
import static org.mockserver.testing.AllocationMeasurement.assumeC1Only;

/**
 * With {@code logFormat} left at {@code text}, writing a log entry must allocate no more than it did before the JSON
 * format existed: {@link #textPathBeforeJsonFormat} is that path, copied, and the two are measured on the same entry.
 * Checked in the {@code allocation-tests-without-c2} execution.
 */
public class JsonLogFormatOffCostTest {

    private static final int OPERATIONS = 200_000;
    // the least of several measurements: background work can only add bytes, so the minimum is the code's own cost
    private static final int ATTEMPTS = 3;

    @Test
    public void shouldAddNoAllocationToWritingAnEntryWhenTheJsonFormatIsOff() {
        assumeFalse("a JSON formatter is installed in this JVM", JsonLogFields.formatterInstalled);
        Configuration configuration = configuration().logLevel("INFO");
        CountingLogger logger = new CountingLogger();
        LogEntry entry = new LogEntry()
            .setType(SERVER_CONFIGURATION)
            .setLogLevel(Level.INFO)
            .setPort(1080)
            .setMessageFormat("started on port:{}")
            .setArguments(1080);
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            current(logger, entry, configuration);
            before(logger, entry, configuration);
        }

        long current = current(logger, entry, configuration);
        long before = before(logger, entry, configuration);

        assertThat("the entry was written", logger.messages > 0, is(true));
        // C2 can inline and scalar-replace the copy here but not the real path, so the bound holds only without C2
        assumeC1Only("the bytes of writing a log entry");
        assertThat("bytes per entry now (" + current + ") beyond the text path before the JSON format (" + before + ")", current - before, lessThan(8L));
    }

    private static long current(CountingLogger logger, LogEntry entry, Configuration configuration) {
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long start = allocatedBytes();
            for (int i = 0; i < OPERATIONS; i++) {
                MockServerLogger.writeToSystemOut(logger, entry, configuration);
            }
            least = Math.min(least, (allocatedBytes() - start) / OPERATIONS);
        }
        return least;
    }

    private static long before(CountingLogger logger, LogEntry entry, Configuration configuration) {
        long least = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            long start = allocatedBytes();
            for (int i = 0; i < OPERATIONS; i++) {
                textPathBeforeJsonFormat(logger, entry, configuration);
            }
            least = Math.min(least, (allocatedBytes() - start) / OPERATIONS);
        }
        return least;
    }

    // MockServerLogger.writeToSystemOut(Logger, LogEntry, Configuration) for an INFO entry, as it was before logFormat
    private static void textPathBeforeJsonFormat(org.slf4j.Logger logger, LogEntry logEntry, Configuration configuration) {
        if (!configuration.disableLogging()) {
            Level effectiveLevel = resolveEffectiveLevel(logEntry.getType(), configuration.logLevelOverrides(), configuration.logLevel());
            if ((logEntry.isAlwaysLog() || MockServerLogger.isEnabled(logEntry.getLogLevel(), effectiveLevel)) && !LogOutputProbe.discards(logger, logEntry.getLogLevel())) {
                LogEntry.RedactedView redacted = logEntry.redactedView(configuration);
                String renderedMessage = redacted.getMessage();
                if (isNotBlank(renderedMessage)) {
                    String message = configuration.compactLogFormat() ? redacted.getCompactMessage() : renderedMessage;
                    Integer port = logEntry.getPort();
                    logger.info((port != null ? port + " " : "") + message, redacted.getThrowable());
                }
            }
        }
    }

    // keeps what it is given in fields, so neither path's message can be optimised away, and allocates nothing itself
    private static final class CountingLogger extends LegacyAbstractLogger {
        private volatile Object lastMessage;
        private volatile int messages;

        @Override
        protected String getFullyQualifiedCallerName() {
            return null;
        }

        @Override
        protected void handleNormalizedLoggingCall(Level level, org.slf4j.Marker marker, String messagePattern, Object[] arguments, Throwable throwable) {
            lastMessage = messagePattern;
            messages++;
        }

        @Override
        public boolean isTraceEnabled() {
            return true;
        }

        @Override
        public boolean isDebugEnabled() {
            return true;
        }

        @Override
        public boolean isInfoEnabled() {
            return true;
        }

        @Override
        public boolean isWarnEnabled() {
            return true;
        }

        @Override
        public boolean isErrorEnabled() {
            return true;
        }
    }
}
