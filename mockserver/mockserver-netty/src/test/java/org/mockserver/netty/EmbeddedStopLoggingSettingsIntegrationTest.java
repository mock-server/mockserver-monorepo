package org.mockserver.netty;

import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.log.MockServerEventLog;
import org.mockserver.log.model.LogEntry;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;

/**
 * An application that embeds MockServer, sets java.util.logging's {@code org.mockserver} logger to its own liking and
 * stops MockServer in its own shutdown hook gets only what those settings let through, also for the lines MockServer
 * writes while the JVM exits: nothing at {@code OFF}, nothing below the level, nothing its filter rejects, and with its
 * own handler nothing on the console. Each case exits with requests still being logged.
 */
public class EmbeddedStopLoggingSettingsIntegrationTest {

    private static final String CONFIGURED = "EMBEDDING-APPLICATION-CONFIGURED-LOGGING";
    private static final String PATH = "/embedded-request-path-marker";
    private static final String OWN_HANDLER = "OWN-HANDLER:";

    @Test
    public void shouldWriteNothingWhenTheLoggerIsOff() throws Exception {
        Output output = runApplication("OFF");

        assertThat(output.stdout, output.stdoutAfterConfigured().trim(), is(""));
    }

    @Test
    public void shouldWriteNothingBelowTheLoggersLevel() throws Exception {
        Output output = runApplication("LEVEL");

        assertThat(output.stdout, output.stdoutAfterConfigured(), not(containsString(PATH)));
    }

    @Test
    public void shouldWriteNothingTheLoggersFilterRejects() throws Exception {
        Output output = runApplication("FILTER");

        assertThat(output.stdout, output.stdoutAfterConfigured(), not(containsString(PATH)));
    }

    @Test
    public void shouldWriteOnlyToTheApplicationsOwnHandler() throws Exception {
        Output output = runApplication("HANDLER");

        assertThat(output.stdout, output.stdoutAfterConfigured(), not(containsString(PATH)));
        assertThat(output.stderr, output.stderr, containsString(OWN_HANDLER));
        assertThat(output.stderr, output.stderr, containsString(PATH));
    }

    private static Output runApplication(String mode) throws Exception {
        List<String> command = Arrays.asList(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-cp", System.getProperty("java.class.path"),
            Application.class.getName(),
            mode
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        Process process = processBuilder.start();
        try {
            CompletableFuture<String> stdout = read(process.getInputStream());
            CompletableFuture<String> stderr = read(process.getErrorStream());
            assertThat("the application exits", process.waitFor(60, TimeUnit.SECONDS), is(true));
            Output output = new Output(stdout.get(10, TimeUnit.SECONDS), stderr.get(10, TimeUnit.SECONDS));
            assertThat("exit " + process.exitValue() + "\n" + output.stdout + "\n" + output.stderr, process.exitValue(), is(0));
            assertThat(output.stdout, output.stdout, containsString(CONFIGURED));
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static CompletableFuture<String> read(InputStream stream) {
        CompletableFuture<String> text = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            StringBuilder lines = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    lines.append(line).append('\n');
                }
            } catch (Exception ignored) {
                // what was read is still returned
            }
            text.complete(lines.toString());
        }, "EmbeddedStopLoggingSettingsIntegrationTest-output");
        reader.setDaemon(true);
        reader.start();
        return text;
    }

    private static final class Output {
        private final String stdout;
        private final String stderr;

        private Output(String stdout, String stderr) {
            this.stdout = stdout;
            this.stderr = stderr;
        }

        private String stdoutAfterConfigured() {
            int configured = stdout.indexOf(CONFIGURED);
            return configured < 0 ? stdout : stdout.substring(configured + CONFIGURED.length());
        }
    }

    /**
     * Starts MockServer, waits until its start-up lines are on the console, sets the {@code org.mockserver} logger as
     * {@code arguments[0]} says, logs requests, then exits with a burst of requests still being logged and MockServer
     * stopped by its own shutdown hook.
     */
    public static class Application {
        private static final String STARTUP_LINES_WRITTEN = "embedding application: start-up lines written";
        // first, so MockServer's console handler, created later, writes through it
        private static final ConsoleWatch CONSOLE = ConsoleWatch.install();
        // java.util.logging holds loggers weakly, so a setting on one nothing else references can be lost
        private static final Logger MOCKSERVER_LOGGER = Logger.getLogger("org.mockserver");
        // a filter applies only to the logger a record is logged on, not to its children, as a level does
        private static final Logger EVENT_LOG_LOGGER = Logger.getLogger(MockServerEventLog.class.getName());

        public static void main(String[] arguments) throws Exception {
            // no warm-up: its background request could log a line at a time nothing here can wait for
            EmbeddedMockServer mockServer = new EmbeddedMockServer(configuration().startupWarmup(false));
            int port = mockServer.getLocalPort();
            // A start-up line is either written on this thread before the constructor returns, or queued on the event
            // log, whose one thread writes each entry to the console, flushed, in the order queued. This line is queued
            // after all of them, so once it is on the console they all are, and none is still passing the logger's
            // check when the setting below changes.
            mockServer.logStartupLinesWritten();
            if (!CONSOLE.awaitWritten(STARTUP_LINES_WRITTEN, 30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the start-up lines were not written within 30 seconds");
            }
            switch (arguments[0]) {
                case "OFF":
                    MOCKSERVER_LOGGER.setLevel(Level.OFF);
                    break;
                case "LEVEL":
                    MOCKSERVER_LOGGER.setLevel(Level.WARNING);
                    break;
                case "FILTER":
                    EVENT_LOG_LOGGER.setFilter(record -> record.getMessage() == null || !record.getMessage().contains(PATH));
                    break;
                case "HANDLER":
                    MOCKSERVER_LOGGER.setUseParentHandlers(false);
                    Handler handler = new StreamHandler(System.err, new SimpleFormatter() {
                        @Override
                        public String format(java.util.logging.LogRecord record) {
                            return OWN_HANDLER + super.format(record);
                        }
                    }) {
                        @Override
                        public synchronized void publish(java.util.logging.LogRecord record) {
                            super.publish(record);
                            flush();
                        }
                    };
                    MOCKSERVER_LOGGER.addHandler(handler);
                    break;
                default:
                    throw new IllegalArgumentException(arguments[0]);
            }
            System.out.println(CONFIGURED);
            System.out.flush();
            Runtime.getRuntime().addShutdownHook(new Thread(mockServer::stop, "embedding application shutdown hook"));
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            for (int i = 0; i < 5; i++) {
                client.send(request(port, i), HttpResponse.BodyHandlers.discarding());
            }
            // the lines above are written while the JVM runs; the burst below is still being logged as it exits
            TimeUnit.MILLISECONDS.sleep(500);
            List<CompletableFuture<HttpResponse<Void>>> burst = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                burst.add(client.sendAsync(request(port, i), HttpResponse.BodyHandlers.discarding()));
            }
            CompletableFuture.allOf(burst.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
            System.exit(0);
        }

        private static final class EmbeddedMockServer extends MockServer {
            private EmbeddedMockServer(Configuration configuration) {
                super(configuration, 0);
            }

            private void logStartupLinesWritten() {
                mockServerLogger.logEvent(new LogEntry()
                    .setType(LogEntry.LogMessageType.SERVER_CONFIGURATION)
                    .setLogLevel(org.slf4j.event.Level.INFO)
                    .setMessageFormat(STARTUP_LINES_WRITTEN));
            }
        }

        private static HttpRequest request(int port, int i) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH + "/" + i))
                .header("Authorization", "Bearer embedded-application-token-" + i)
                .timeout(Duration.ofSeconds(10))
                .build();
        }
    }

    /**
     * Passes everything written to {@code System.out} on to the process's output, and tells when a text has been
     * written there.
     */
    private static final class ConsoleWatch extends OutputStream {
        private final OutputStream out;
        private final ByteArrayOutputStream written = new ByteArrayOutputStream();

        private ConsoleWatch(OutputStream out) {
            this.out = out;
        }

        private static ConsoleWatch install() {
            ConsoleWatch watch = new ConsoleWatch(new FileOutputStream(FileDescriptor.out));
            System.setOut(new PrintStream(watch, true, StandardCharsets.UTF_8));
            return watch;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
            out.flush();
            written.write(bytes, offset, length);
            notifyAll();
        }

        private synchronized boolean awaitWritten(String text, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (!written.toString(StandardCharsets.UTF_8).contains(text)) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return true;
        }
    }
}
