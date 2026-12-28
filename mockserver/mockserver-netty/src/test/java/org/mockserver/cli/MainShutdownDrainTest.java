package org.mockserver.cli;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.configuration.ConfigurationProperties;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * {@code SIGTERM} (the JVM shutdown hook {@link Main} registers) drains the server even when nothing is persisted:
 * readiness turns {@code 503} on a connection that was already open, a new connection is refused, and a request
 * already in flight still gets its response before the server stops.
 */
public class MainShutdownDrainTest {

    private static final int DELAY_SECONDS = 4;

    private long originalDrainMillis;
    private boolean originalPersistExpectations;
    private boolean originalPersistRecordedExpectations;
    private boolean originalPersistRecordedRequestsToDisk;
    private boolean originalRecordOpenStreamsOnStop;
    private boolean originalExitOnNonZeroCode;
    private List<Integer> originalLastStartedPorts;

    @Before
    public void nothingPersisted() {
        // Main.main runs in-process, so a failed start must not exit the test JVM
        originalExitOnNonZeroCode = Main.exitOnNonZeroCode;
        originalLastStartedPorts = Main.lastStartedPorts;
        Main.exitOnNonZeroCode = false;
        originalDrainMillis = ConfigurationProperties.stopDrainMillis();
        originalPersistExpectations = ConfigurationProperties.persistExpectations();
        originalPersistRecordedExpectations = ConfigurationProperties.persistRecordedExpectations();
        originalPersistRecordedRequestsToDisk = ConfigurationProperties.persistRecordedRequestsToDisk();
        originalRecordOpenStreamsOnStop = ConfigurationProperties.recordOpenStreamsOnStop();
        ConfigurationProperties.persistExpectations(false);
        ConfigurationProperties.persistRecordedExpectations(false);
        ConfigurationProperties.persistRecordedRequestsToDisk(false);
        ConfigurationProperties.recordOpenStreamsOnStop(false);
        ConfigurationProperties.stopDrainMillis(20_000L);
    }

    @After
    public void restore() {
        ConfigurationProperties.stopDrainMillis(originalDrainMillis);
        ConfigurationProperties.persistExpectations(originalPersistExpectations);
        ConfigurationProperties.persistRecordedExpectations(originalPersistRecordedExpectations);
        ConfigurationProperties.persistRecordedRequestsToDisk(originalPersistRecordedRequestsToDisk);
        ConfigurationProperties.recordOpenStreamsOnStop(originalRecordOpenStreamsOnStop);
        Main.lastShutdownHook = null;
        Main.exitOnNonZeroCode = originalExitOnNonZeroCode;
        Main.lastStartedPorts = originalLastStartedPorts;
    }

    @Test
    public void shouldDrainInFlightRequestsWhenTheJvmShutsDown() throws Exception {
        Main.lastStartedPorts = null;
        Main.main("-serverPort", "0");
        List<Integer> ports = Main.getLastStartedPorts();
        assertThat("the server started", ports != null && !ports.isEmpty(), is(true));
        int port = ports.get(0);
        Thread hook = Main.lastShutdownHook;
        Thread stopper = null;
        try {
            assertThat("a shutdown hook is registered with nothing persisted", hook, notNullValue());
            assertThat("the shutdown hook is registered with the JVM", Runtime.getRuntime().removeShutdownHook(hook), is(true));
            MockServerClient client = new MockServerClient("127.0.0.1", port);
            client.when(request().withPath("/slow")).respond(response().withBody("drained").withDelay(TimeUnit.SECONDS, DELAY_SECONDS));

            try (Socket probe = connect(port); Socket slow = connect(port)) {
                assertThat(exchange(probe, "GET", "/mockserver/ready"), is("200 {\"status\":\"READY\"}"));
                send(slow, "GET", "/slow");
                awaitReceived(client);

                // when - as on SIGTERM
                stopper = new Thread(hook, "shutdown-hook-under-test");
                stopper.start();

                // then - readiness fails on the connection that was already open
                String readiness = "";
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!readiness.startsWith("503") && System.nanoTime() < deadline) {
                    readiness = exchange(probe, "GET", "/mockserver/ready");
                }
                assertThat(readiness, is("503 {\"status\":\"NOT_READY\"}"));

                // and - a new connection is refused while the drain is still running
                assertThat("a new connection is refused during the drain", refusedWithin(port, 2_000), is(true));
                assertThat("the drain is still waiting for the in-flight request", stopper.isAlive(), is(true));

                // and - the in-flight request still completes
                assertThat(readResponse(slow), is("200 drained"));
            }
            stopper.join(TimeUnit.SECONDS.toMillis(30));
            assertThat("the shutdown hook returned once the drain ended", stopper.isAlive(), is(false));
            assertThat("the server has stopped", new MockServerClient("127.0.0.1", port).hasStopped(), is(true));
        } finally {
            if (stopper == null && hook != null) {
                hook.run();
            }
        }
    }

    private static void awaitReceived(MockServerClient client) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (client.retrieveRecordedRequests(request().withPath("/slow")).length == 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat("precondition: the slow request is in flight", client.retrieveRecordedRequests(request().withPath("/slow")).length, is(1));
    }

    private static boolean refusedWithin(int port, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            } catch (IOException refused) {
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        return false;
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(DELAY_SECONDS + 10));
        return socket;
    }

    private static String exchange(Socket socket, String method, String path) throws IOException {
        send(socket, method, path);
        return readResponse(socket);
    }

    private static void send(Socket socket, String method, String path) throws IOException {
        OutputStream output = socket.getOutputStream();
        output.write((method + " " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    // "<status> <body>" of one HTTP/1.1 response with a Content-Length
    private static String readResponse(Socket socket) throws IOException {
        // read unbuffered, a byte at a time, so nothing of the next response on this connection is consumed
        InputStream input = socket.getInputStream();
        String statusLine = readLine(input);
        int contentLength = 0;
        for (String header = readLine(input); !header.isEmpty(); header = readLine(input)) {
            if (header.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                contentLength = Integer.parseInt(header.substring("content-length:".length()).trim());
            }
        }
        byte[] body = input.readNBytes(contentLength);
        return statusLine.split(" ")[1] + " " + new String(body, StandardCharsets.UTF_8);
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b = input.read(); b != '\n'; b = input.read()) {
            if (b == -1) {
                throw new IOException("connection closed mid-response after: " + line.toString(StandardCharsets.US_ASCII));
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        return line.toString(StandardCharsets.US_ASCII);
    }
}
