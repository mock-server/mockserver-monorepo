package org.mockserver.cli;

import org.junit.Assume;
import org.junit.Test;
import org.mockserver.version.Version;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * The jar-with-dependencies, run as the command line and the Docker image run it, with the count of a repeated failure
 * still to log, stops promptly whether it is stopped over the API or sent {@code SIGTERM} (as {@code docker stop} does),
 * and logs neither the count nor the stop twice. A stop may not print the count.
 */
public class MainStopRepeatedFailureCountIntegrationTest {

    private static final int FAILURES = 7;
    private static final Pattern STARTED_ON_PORT = Pattern.compile("started on port: (\\d+)");
    private static final Pattern COUNT_LINE = Pattern.compile("this many more times since it was last logged:\\s*(\\d+)");

    @Test
    public void shouldStopPromptlyWithoutWritingAnythingTwiceWhenStoppedOverTheApi() throws Exception {
        assertStop(true);
    }

    @Test
    public void shouldStopPromptlyWithoutWritingAnythingTwiceWhenSentSigterm() throws Exception {
        Assume.assumeFalse("Process.destroy() is not SIGTERM on Windows", System.getProperty("os.name").toLowerCase().startsWith("windows"));
        assertStop(false);
    }

    private void assertStop(boolean overTheApi) throws Exception {
        Process process = null;
        StringBuffer output = new StringBuffer();
        try {
            List<String> command = Arrays.asList(
                System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
                "-jar", assemblyJar().getAbsolutePath(),
                "-serverPort", "0"
            );
            ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
            processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
            process = processBuilder.start();
            CompletableFuture<Void> outputClosed = new CompletableFuture<>();
            int port = readPortAndOutput(process, output, outputClosed).get(60, TimeUnit.SECONDS);
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            send(client, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mockserver/expectation"))
                .PUT(HttpRequest.BodyPublishers.ofString("{\"httpRequest\":{\"path\":\"/fails\"},\"httpResponseClassCallback\":{\"callbackClass\":\"com.example.NoSuchCallback\"}}")));
            for (int i = 0; i < FAILURES; i++) {
                send(client, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/fails")));
            }

            // when, on a server gone idle
            TimeUnit.MILLISECONDS.sleep(1500);
            if (overTheApi) {
                send(client, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mockserver/stop")).PUT(HttpRequest.BodyPublishers.noBody()));
            } else {
                // SIGTERM, as Process.destroy() sends, but without closing this end of the output, which destroy() does
                process.toHandle().destroy();
            }

            // then
            assertThat(output.toString(), process.waitFor(overTheApi ? 30 : 10, TimeUnit.SECONDS), is(true));
            outputClosed.get(10, TimeUnit.SECONDS);
            assertThat(output.toString(), process.exitValue(), is(overTheApi ? 0 : 143));
            Matcher counts = COUNT_LINE.matcher(output);
            int countLines = 0;
            while (counts.find()) {
                countLines++;
            }
            assertThat("the count is written at most once\n" + output, countLines <= 1, is(true));
            int stopLines = output.toString().split("stopped for port", -1).length - 1;
            assertThat("the stop is logged at most once\n" + output, stopLines <= 1, is(true));
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static File assemblyJar() {
        File target = new File(System.getProperty("project.basedir", System.getProperty("user.dir", ".")), "target");
        File jar = new File(target, "mockserver-netty-" + Version.getVersion() + "-jar-with-dependencies.jar");
        if (!jar.isFile()) {
            throw new IllegalStateException("could not find " + jar.getAbsolutePath() + " - was the assembly built (package phase)?");
        }
        return jar;
    }

    private static void send(HttpClient client, HttpRequest.Builder request) throws Exception {
        client.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.discarding());
    }

    private static CompletableFuture<Integer> readPortAndOutput(Process process, StringBuffer output, CompletableFuture<Void> outputClosed) {
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    output.append(line).append('\n');
                    Matcher started = STARTED_ON_PORT.matcher(line);
                    if (started.find()) {
                        port.complete(Integer.parseInt(started.group(1)));
                    }
                }
            } catch (Exception exception) {
                port.completeExceptionally(exception);
            } finally {
                outputClosed.complete(null);
            }
            port.completeExceptionally(new IllegalStateException("MockServer exited without starting:\n" + output));
        }, "MainStopRepeatedFailureCountIntegrationTest-output");
        reader.setDaemon(true);
        reader.start();
        return port;
    }
}
