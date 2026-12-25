package org.mockserver.netty.integration.mock;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Headers;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.client.MockServerClient;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.integration.Http2TestClient;
import org.mockserver.netty.integration.NettyBufferLeaks;
import org.mockserver.netty.unification.PortUnificationHandler;

import java.util.Arrays;
import java.util.Collection;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.CONTINUATION;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.DATA;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.HEADERS;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.RST_STREAM;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.emptySettings;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.frame;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.ping;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.rstStream;
import static org.mockserver.netty.integration.mock.RawHttp2Connection.windowUpdate;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * The limits that keep one HTTP/2 connection from costing MockServer more than it costs its client, over cleartext
 * HTTP/2 with prior knowledge and over TLS with ALPN, each driven with the fewest frames that cross it: the connection
 * is closed (with {@code GOAWAY} where the client can still read it), a fresh connection is still served afterwards,
 * and no buffer leaks. The limits are Netty's server defaults and MockServer's own settings, so a change to how
 * MockServer builds its HTTP/2 codec that loses one fails here.
 */
@RunWith(Parameterized.class)
public class Http2AbuseProtectionIntegrationTest {

    private static final int MAX_HEADER_SIZE = 16_384;
    // Netty's server defaults (AbstractHttp2ConnectionHandlerBuilder)
    private static final int RESETS_ALLOWED_PER_WINDOW = 200;
    private static final int EMPTY_DATA_FRAMES_ALLOWED = 2;
    private static final int SMALL_CONTINUATIONS_ALLOWED = 16;
    private static final int QUEUED_CONTROL_FRAMES_ALLOWED = 10_000;
    // An acknowledgement is as long as the frame it answers, so this bounds the bytes the server must queue: about twice
    // Linux's largest TCP send buffer (tcp_wmem max, 4 MiB) plus 10,000 acknowledgements. Over h2c the flood stops at the close.
    private static final int CONTROL_FLOOD_BYTES_AT_MOST = 8 * 1024 * 1024;
    private static final int SMALL_RECEIVE_BUFFER = 4 * 1024;
    private static final long WAIT_MILLIS = 5_000;

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static EventLoopGroup clientGroup;

    @Parameterized.Parameter
    public String transport;

    @Parameterized.Parameter(1)
    public boolean tls;

    private int leaksBefore;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> transports() {
        return Arrays.asList(new Object[]{"h2c", false}, new Object[]{"h2", true});
    }

    @BeforeClass
    public static void startServer() {
        clientGroup = new NioEventLoopGroup(1);
        mockServer = new MockServer(configuration().maxHeaderSize(MAX_HEADER_SIZE), 0);
        mockServerClient = new MockServerClient("localhost", mockServer.getLocalPort());
        mockServerClient.when(request().withPath("/served")).respond(response().withBody("served"));
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
        clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    @Before
    public void recordLeaks() {
        leaksBefore = NettyBufferLeaks.recorded();
    }

    @After
    public void serverStillServesAFreshConnectionAndLeakedNothing() throws Exception {
        try (Http2TestClient fresh = tls ? Http2TestClient.tls(clientGroup, port()) : Http2TestClient.h2c(clientGroup, port())) {
            Http2TestClient.Exchange exchange = fresh.send(get("/served"), true);
            assertThat(transport + ": a fresh connection afterwards", exchange.status(), is(200));
            assertThat(transport + ": a fresh connection afterwards", exchange.body(), is("served"));
        }
        NettyBufferLeaks.assertNoneSince(leaksBefore);
    }

    /**
     * CVE-2023-44487: streams opened and reset at once cost the server work for each without counting towards
     * the concurrent stream limit.
     */
    @Test
    public void shouldCloseAConnectionThatResetsMoreStreamsThanAllowed() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            for (int i = 0; i <= RESETS_ALLOWED_PER_WINDOW; i++) {
                int stream = 1 + 2 * i;
                connection.writeHeaders(stream, post("/upload"), false);
                connection.write(rstStream(stream, Http2Error.CANCEL.code()));
            }
            connection.flush();

            assertClosedWith(connection.awaitTermination(WAIT_MILLIS), Http2Error.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    public void shouldCloseAConnectionThatSendsSettingsWithoutReadingTheAcknowledgements() throws Exception {
        assertClosedForControlFramesItDoesNotRead(emptySettings());
    }

    @Test
    public void shouldCloseAConnectionThatSendsPingsWithoutReadingTheAcknowledgements() throws Exception {
        assertClosedForControlFramesItDoesNotRead(ping(0x0123456789ABCDEFL));
    }

    /**
     * Proves that some limit on the acknowledgements queued for a client that does not read closes the connection, not
     * that the limit is Netty's 10,000: the kernel's socket buffers absorb an unknown share of the flood first.
     */
    private void assertClosedForControlFramesItDoesNotRead(byte[] controlFrame) throws Exception {
        try (RawHttp2Connection connection = RawHttp2Connection.open(tls, port(), SMALL_RECEIVE_BUFFER)) {
            // over TLS the close waits out SslHandler's close_notify flush timeout (3 s), as the client is not reading
            RawHttp2Connection.Flood flood = connection.writeRepeatedlyWithoutReading(controlFrame, CONTROL_FLOOD_BYTES_AT_MOST / controlFrame.length, 8_000);
            assertThat(transport + ": a limit on queued control frames closed the connection: " + flood, flood.closedByServer, is(true));
            assertThat(transport + ": the close came after at least as many frames as Netty's queue limit (its exact value is not checked): " + flood,
                flood.written > QUEUED_CONTROL_FRAMES_ALLOWED, is(true));

            // the GOAWAY is queued behind the acknowledgements the server could not write, so a reset socket may drop it
            RawHttp2Connection.Termination termination = connection.awaitTermination(WAIT_MILLIS);
            assertThat(transport + ": " + termination, termination.closedByServer, is(true));
            if (termination.goAwayErrorCode != null) {
                assertThat(transport + ": " + termination, termination.goAwayErrorCode, is(Http2Error.ENHANCE_YOUR_CALM.code()));
            }
        }
    }

    @Test
    public void shouldCloseAConnectionThatSendsEmptyDataFramesThatDoNotEndTheStream() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            connection.writeHeaders(1, post("/upload"), false);
            for (int i = 0; i <= EMPTY_DATA_FRAMES_ALLOWED; i++) {
                connection.write(frame(DATA, 0, 1, new byte[0]));
            }
            connection.flush();

            assertClosedWith(connection.awaitTermination(WAIT_MILLIS), Http2Error.ENHANCE_YOUR_CALM);
        }
    }

    @Test
    public void shouldCloseAConnectionThatSendsAWindowUpdateOfZeroForTheConnection() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            connection.write(windowUpdate(0, 0));
            connection.flush();

            assertClosedWith(connection.awaitTermination(WAIT_MILLIS), Http2Error.PROTOCOL_ERROR);
        }
    }

    @Test
    public void shouldCloseAConnectionWhoseWindowUpdatesOverflowTheConnectionWindow() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            connection.write(windowUpdate(0, Integer.MAX_VALUE));
            connection.flush();

            assertClosedWith(connection.awaitTermination(WAIT_MILLIS), Http2Error.FLOW_CONTROL_ERROR);
        }
    }

    @Test
    public void shouldCloseAConnectionThatSendsManySmallContinuationFrames() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            connection.write(frame(HEADERS, 0, 1, connection.headerBlock(get("/served"))));
            for (int i = 0; i <= SMALL_CONTINUATIONS_ALLOWED; i++) {
                connection.write(frame(CONTINUATION, 0, 1, new byte[0]));
            }
            connection.flush();

            assertClosedWith(connection.awaitTermination(WAIT_MILLIS), Http2Error.ENHANCE_YOUR_CALM);
        }
    }

    /**
     * A stream over the limit is refused on its own: the connection, and the streams already open on it, go on.
     */
    @Test
    public void shouldRefuseAStreamOverTheConcurrentStreamLimitAndKeepTheConnection() throws Exception {
        int limit = PortUnificationHandler.HTTP2_MAX_CONCURRENT_STREAMS;
        try (RawHttp2Connection connection = connect()) {
            assertThat(transport, connection.serverSettings().maxConcurrentStreams(), is((long) limit));
            for (int i = 0; i < limit; i++) {
                connection.writeHeaders(1 + 2 * i, post("/upload"), false);
            }
            int overTheLimit = 1 + 2 * limit;
            connection.writeHeaders(overTheLimit, post("/upload"), false);
            connection.flush();

            RawHttp2Connection.Frame refusal = connection.awaitFrame(frame -> frame.type == RST_STREAM && frame.streamId == overTheLimit, WAIT_MILLIS);
            assertThat(transport + ": the stream over the limit is reset", refusal, notNullValue());
            assertThat(transport, refusal.errorCode(), anyOf(is(Http2Error.REFUSED_STREAM.code()), is(Http2Error.PROTOCOL_ERROR.code())));

            // once a stream ends, another may open on the same connection
            connection.write(rstStream(1, Http2Error.CANCEL.code()));
            int next = overTheLimit + 2;
            connection.writeHeaders(next, get("/served"), true);
            connection.flush();
            RawHttp2Connection.Frame served = connection.awaitFrame(frame -> frame.type == HEADERS && frame.streamId == next, WAIT_MILLIS);
            assertThat(transport + ": a stream within the limit is served", served, notNullValue());
            assertThat(transport, served.headers.status().toString(), is("200"));
        }
    }

    /**
     * A header list over {@code maxHeaderSize} is answered {@code 431} on its own stream; the connection goes on.
     */
    @Test
    public void shouldAnswer431ToAHeaderListOverTheLimitAndKeepTheConnection() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            assertThat(transport, connection.serverSettings().maxHeaderListSize(), is((long) MAX_HEADER_SIZE));
            connection.writeHeaders(1, get("/served").add("x-filler", filler(MAX_HEADER_SIZE + 100)), true);
            connection.flush();

            RawHttp2Connection.Frame refused = connection.awaitFrame(frame -> frame.type == HEADERS && frame.streamId == 1, WAIT_MILLIS);
            assertThat(transport + ": the oversized request is answered", refused, notNullValue());
            assertThat(transport, refused.headers.status().toString(), is("431"));

            connection.writeHeaders(3, get("/served"), true);
            connection.flush();
            RawHttp2Connection.Frame served = connection.awaitFrame(frame -> frame.type == HEADERS && frame.streamId == 3, WAIT_MILLIS);
            assertThat(transport + ": the connection still serves", served, notNullValue());
            assertThat(transport, served.headers.status().toString(), is("200"));
        }
    }

    /**
     * A header block more than a quarter over {@code maxHeaderSize}, sent as {@code HEADERS} and {@code CONTINUATION}
     * frames, closes the connection before the server holds all of it.
     */
    @Test
    public void shouldCloseAConnectionWhoseHeaderBlockIsFarOverTheLimit() throws Exception {
        try (RawHttp2Connection connection = connect()) {
            connection.writeHeaders(1, get("/served").add("x-filler", filler(3 * MAX_HEADER_SIZE)), true);
            connection.flush();

            RawHttp2Connection.Termination termination = connection.awaitTermination(WAIT_MILLIS);
            assertClosedWith(termination, Http2Error.PROTOCOL_ERROR);
        }
    }

    private void assertClosedWith(RawHttp2Connection.Termination termination, Http2Error expected) {
        assertThat(transport + ": " + termination, termination.goAwayErrorCode, is(expected.code()));
        assertThat(transport + ": " + termination, termination.closedByServer, is(true));
    }

    private RawHttp2Connection connect() throws Exception {
        return RawHttp2Connection.open(tls, port(), 0);
    }

    private static int port() {
        return mockServer.getLocalPort();
    }

    private Http2Headers get(String path) {
        return pseudoHeaders("GET", path);
    }

    private Http2Headers post(String path) {
        return pseudoHeaders("POST", path);
    }

    private Http2Headers pseudoHeaders(String method, String path) {
        return new DefaultHttp2Headers()
            .method(method)
            .scheme(tls ? "https" : "http")
            .authority("localhost:" + port())
            .path(path);
    }

    // letters and digits in no order, so that HPACK's Huffman code shortens them by only about a quarter
    private static String filler(int length) {
        Random random = new Random(length);
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return value.toString();
    }
}
