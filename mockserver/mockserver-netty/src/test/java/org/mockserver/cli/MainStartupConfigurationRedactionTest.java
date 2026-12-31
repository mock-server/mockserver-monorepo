package org.mockserver.cli;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * The INFO line the CLI logs at startup lists the MOCKSERVER_* environment variables, the mockserver.* system
 * properties and the command line options it was given; it must mask each credential as every other configuration
 * view does. Runs the CLI in a fresh JVM, since it reads the real environment and system properties.
 */
public class MainStartupConfigurationRedactionTest {

    private static final String MARKER = "STARTUPSECRET";

    @Test
    public void shouldMaskCredentialsInTheStartupConfigurationLine() throws Exception {
        List<String> command = Arrays.asList(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java",
            "-Xmx256m",
            "-Dmockserver.controlPlaneBasicAuthenticationCredentials=admin:" + MARKER + "-BASIC",
            "-Dmockserver.proxyAuthenticationPassword=" + MARKER + "-PROXY",
            "-Dmockserver.asyncKafkaSslTruststorePassword=" + MARKER + "-TRUSTSTORE",
            "-Dmockserver.proxySetupLogging=false",
            "-cp", System.getProperty("java.class.path"),
            Main.class.getName(),
            "-serverPort", "0",
            "-logLevel", "INFO"
        );
        ProcessBuilder processBuilder = new ProcessBuilder(command).redirectErrorStream(true);
        processBuilder.environment().remove("JAVA_TOOL_OPTIONS");
        processBuilder.environment().put("MOCKSERVER_DATA_PLANE_BEARER_AUTHENTICATION_TOKEN", MARKER + "-BEARER");
        processBuilder.environment().put("MOCKSERVER_LLM_API_KEY", MARKER + "-LLM");
        processBuilder.environment().put("MOCKSERVER_PROMETHEUS_REMOTE_WRITE_HEADERS", "Authorization=Bearer " + MARKER + "-HEADER,X-Team=core");
        processBuilder.environment().put("MOCKSERVER_MAX_EXPECTATIONS", "123");
        Process process = processBuilder.start();
        try {
            String dump = startupConfigurationLine(process).get(90, TimeUnit.SECONDS);

            assertThat(dump, not(containsString(MARKER)));
            assertThat(dump, containsString("mockserver.controlPlaneBasicAuthenticationCredentials=***REDACTED***"));
            assertThat(dump, containsString("mockserver.proxyAuthenticationPassword=***REDACTED***"));
            assertThat(dump, containsString("mockserver.asyncKafkaSslTruststorePassword=***REDACTED***"));
            assertThat(dump, containsString("MOCKSERVER_DATA_PLANE_BEARER_AUTHENTICATION_TOKEN=***REDACTED***"));
            assertThat(dump, containsString("MOCKSERVER_LLM_API_KEY=***REDACTED***"));
            // a header list keeps its other headers readable
            assertThat(dump, containsString("X-Team=core"));
            // and what is not a credential stays as it was
            assertThat(dump, containsString("mockserver.proxySetupLogging=false"));
            assertThat(dump, containsString("MOCKSERVER_MAX_EXPECTATIONS=123"));
            assertThat(dump, containsString("logLevel=INFO"));
        } finally {
            process.destroyForcibly();
            process.waitFor(30, TimeUnit.SECONDS);
        }
    }

    /** The output from the startup line up to the end of its last list, read on its own thread so a hang times out. */
    private static CompletableFuture<String> startupConfigurationLine(Process process) {
        return CompletableFuture.supplyAsync(() -> {
            StringBuilder dump = new StringBuilder();
            int listsEnded = 0;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                boolean started = false;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!started && line.contains("using environment variables")) {
                        started = true;
                    }
                    if (started) {
                        dump.append(line).append('\n');
                        if (line.trim().equals("]") && ++listsEnded == 3) {
                            return dump.toString();
                        }
                    }
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            throw new AssertionError("the CLI ended without logging its startup configuration:\n" + dump);
        });
    }
}
