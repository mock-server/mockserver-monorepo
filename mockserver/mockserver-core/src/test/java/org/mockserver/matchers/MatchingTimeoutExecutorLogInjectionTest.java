package org.mockserver.matchers;

import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.configuration.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/**
 * A regex timeout logged without a MockServerLogger goes straight to SLF4J, so the user-supplied
 * pattern in it must not be able to start a new log line.
 */
public class MatchingTimeoutExecutorLogInjectionTest {

    @BeforeClass
    public static void configureJavaLoggingFirst() {
        // ConfigurationProperties' first use rereads the java.util.logging configuration, which
        // removes every handler; it must not happen while a handler below is capturing
        ConfigurationProperties.logLevel();
    }

    @Test
    public void timeoutWarningEscapesControlCharactersInPattern() {
        String description = "log injection test " + UUID.randomUUID();
        String pattern = "a+\r\n2026-01-01 WARN forged\u0085line";

        List<String> warnings = captureWarnings(description, () -> {
            MatchingTimeoutExecutor.logRegexTimeout(null, description, 5L, pattern, pattern);
            return null;
        });

        assertThat(warnings, hasSize(1));
        String warning = warnings.get(0);
        assertThat(warning, containsString("pattern:a+\\r\\n2026-01-01 WARN forged\\u0085line"));
        assertThat(warning, not(containsString("\r")));
        assertThat(warning, not(containsString("\n")));
        assertThat(warning, not(containsString("\u0085")));
    }

    @Test
    public void timeoutOutsideMatchingEscapesControlCharactersInExpression() {
        String description = "log injection test " + UUID.randomUUID();
        String expression = "$.items[?(@.name =~ /x\r\nforged/)]";

        List<String> warnings = captureWarnings(description, () ->
            MatchingTimeoutExecutor.callOutsideMatchingWithTimeout(20L, description, expression, () -> {
                Thread.sleep(5_000L);
                return "finished";
            }, "timed out"));

        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0), containsString("/x\\r\\nforged/"));
        assertThat(warnings.get(0), not(containsString("\n")));
    }

    @Test
    public void timeoutWarningKeepsPatternWithoutControlCharactersUnchanged() {
        String description = "log injection test " + UUID.randomUUID();
        String pattern = "(a+)+b";

        List<String> warnings = captureWarnings(description, () -> {
            MatchingTimeoutExecutor.logRegexTimeout(null, description, 5L, pattern, pattern);
            return null;
        });

        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).contains("pattern:(a+)+b — treating as non-match"), is(true));
    }

    private static List<String> captureWarnings(String marker, Callable<?> action) {
        Logger julLogger = Logger.getLogger(MatchingTimeoutExecutor.class.getName());
        List<String> captured = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                String message = String.valueOf(record.getMessage());
                if (record.getLevel() == Level.WARNING && message.contains(marker)) {
                    synchronized (captured) {
                        captured.add(message);
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Level originalLevel = julLogger.getLevel();
        julLogger.addHandler(handler);
        julLogger.setLevel(Level.ALL);
        try {
            action.call();
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(originalLevel);
        }
        synchronized (captured) {
            return new ArrayList<>(captured);
        }
    }
}
