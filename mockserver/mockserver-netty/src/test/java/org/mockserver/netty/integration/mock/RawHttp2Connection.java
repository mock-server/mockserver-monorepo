package org.mockserver.netty.integration.mock;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http2.DefaultHttp2HeadersDecoder;
import io.netty.handler.codec.http2.DefaultHttp2HeadersEncoder;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersEncoder;
import io.netty.handler.codec.http2.Http2Settings;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.mockserver.netty.MockServerCaTrustTestSupport.caTrustingSslContext;

/**
 * An HTTP/2 connection made with a plain socket, which writes whatever frames it is given, valid or not, with no
 * flow control and no automatic acknowledgements, and reads the server's frames only when asked to.
 */
final class RawHttp2Connection implements AutoCloseable {

    static final int DATA = 0x0;
    static final int HEADERS = 0x1;
    static final int RST_STREAM = 0x3;
    static final int SETTINGS = 0x4;
    static final int PING = 0x6;
    static final int GOAWAY = 0x7;
    static final int WINDOW_UPDATE = 0x8;
    static final int CONTINUATION = 0x9;

    static final int END_STREAM = 0x1;
    static final int ACK = 0x1;
    static final int END_HEADERS = 0x4;
    private static final int PADDED = 0x8;
    private static final int PRIORITY = 0x20;

    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_FRAGMENT = Http2CodecUtil.DEFAULT_MAX_FRAME_SIZE;

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final DefaultHttp2HeadersEncoder encoder = new DefaultHttp2HeadersEncoder(Http2HeadersEncoder.NEVER_SENSITIVE, true);
    private final DefaultHttp2HeadersDecoder decoder = new DefaultHttp2HeadersDecoder(false);
    private final Http2Settings serverSettings = new Http2Settings();
    private volatile boolean closedByClient;

    private RawHttp2Connection(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new DataInputStream(socket.getInputStream());
        this.out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
    }

    /**
     * Connects with prior knowledge (cleartext) or ALPN {@code h2} (TLS), sends the preface and an empty
     * {@code SETTINGS}, reads the server's {@code SETTINGS} and acknowledges them.
     *
     * @param receiveBufferSize the socket's receive buffer, set before it connects; 0 leaves the default
     */
    static RawHttp2Connection open(boolean tls, int port, int receiveBufferSize) throws Exception {
        Socket plain = new Socket();
        Socket socket = plain;
        try {
            if (receiveBufferSize > 0) {
                plain.setReceiveBufferSize(receiveBufferSize);
            }
            plain.setTcpNoDelay(true);
            plain.setSoTimeout(5_000);
            plain.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            if (tls) {
                socket = h2OverTls(plain, port);
            }
            socket.setSoTimeout(5_000);
            RawHttp2Connection connection = new RawHttp2Connection(socket);
            connection.handshake();
            return connection;
        } catch (Exception | Error e) {
            try {
                socket.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    /**
     * Starts TLS over {@code plain}, trusting only the MockServer CA, verifying the certificate names
     * {@code localhost} and requiring ALPN {@code h2}; if the handshake or the ALPN check fails, the TLS socket, and so {@code plain}, is closed.
     */
    private static SSLSocket h2OverTls(Socket plain, int port) throws Exception {
        SSLSocket sslSocket = (SSLSocket) caTrustingSslContext().getSocketFactory().createSocket(plain, "localhost", port, true);
        try {
            SSLParameters parameters = sslSocket.getSSLParameters();
            parameters.setApplicationProtocols(new String[]{"h2"});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            sslSocket.setSSLParameters(parameters);
            sslSocket.setSoTimeout(5_000);
            sslSocket.startHandshake();
            if (!"h2".equals(sslSocket.getApplicationProtocol())) {
                throw new IllegalStateException("server did not negotiate h2, negotiated: " + sslSocket.getApplicationProtocol());
            }
            return sslSocket;
        } catch (Exception | Error e) {
            // closing the SSLSocket (autoClose) also closes the plain socket under it
            try {
                sslSocket.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    private void handshake() throws IOException {
        out.write(PREFACE);
        write(frame(SETTINGS, 0, 0, new byte[0]));
        flush();
        Frame settings = awaitFrame(frame -> frame.type == SETTINGS && (frame.flags & ACK) == 0, 5_000);
        if (settings == null) {
            throw new IllegalStateException("no SETTINGS from server");
        }
        for (int i = 0; i + 6 <= settings.payload.length; i += 6) {
            char id = (char) (((settings.payload[i] & 0xFF) << 8) | (settings.payload[i + 1] & 0xFF));
            long value = readUnsignedInt(settings.payload, i + 2);
            serverSettings.put(id, Long.valueOf(value));
        }
        write(frame(SETTINGS, ACK, 0, new byte[0]));
        flush();
    }

    Http2Settings serverSettings() {
        return serverSettings;
    }

    static byte[] frame(int type, int flags, int streamId, byte[] payload) {
        byte[] frame = new byte[9 + payload.length];
        frame[0] = (byte) (payload.length >>> 16);
        frame[1] = (byte) (payload.length >>> 8);
        frame[2] = (byte) payload.length;
        frame[3] = (byte) type;
        frame[4] = (byte) flags;
        frame[5] = (byte) ((streamId >>> 24) & 0x7F);
        frame[6] = (byte) (streamId >>> 16);
        frame[7] = (byte) (streamId >>> 8);
        frame[8] = (byte) streamId;
        System.arraycopy(payload, 0, frame, 9, payload.length);
        return frame;
    }

    static byte[] rstStream(int streamId, long errorCode) {
        return frame(RST_STREAM, 0, streamId, uint32(errorCode));
    }

    static byte[] windowUpdate(int streamId, long increment) {
        return frame(WINDOW_UPDATE, 0, streamId, uint32(increment));
    }

    static byte[] ping(long data) {
        byte[] payload = new byte[8];
        for (int i = 0; i < 8; i++) {
            payload[i] = (byte) (data >>> (56 - 8 * i));
        }
        return frame(PING, 0, 0, payload);
    }

    static byte[] emptySettings() {
        return frame(SETTINGS, 0, 0, new byte[0]);
    }

    /**
     * @return the HPACK block of {@code headers}, encoded against this connection's dynamic table, so blocks must be
     * sent in the order they are encoded
     */
    byte[] headerBlock(Http2Headers headers) throws Exception {
        ByteBuf buffer = Unpooled.buffer();
        try {
            encoder.encodeHeaders(0, headers, buffer);
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    /**
     * Writes {@code headers} as a {@code HEADERS} frame and as many {@code CONTINUATION} frames as the block needs.
     */
    void writeHeaders(int streamId, Http2Headers headers, boolean endStream) throws Exception {
        byte[] block = headerBlock(headers);
        int offset = 0;
        boolean first = true;
        do {
            int length = Math.min(MAX_FRAGMENT, block.length - offset);
            byte[] fragment = new byte[length];
            System.arraycopy(block, offset, fragment, 0, length);
            offset += length;
            int flags = (offset == block.length ? END_HEADERS : 0) | (first && endStream ? END_STREAM : 0);
            write(frame(first ? HEADERS : CONTINUATION, flags, streamId, fragment));
            first = false;
        } while (offset < block.length);
    }

    void write(byte[] bytes) throws IOException {
        out.write(bytes);
    }

    void flush() throws IOException {
        out.flush();
    }

    /**
     * Writes {@code frame} {@code count} times without reading, then one more every 50 ms, until a write fails because
     * the server has closed the connection or {@code timeoutMillis} passes. The writes are on a thread of their own so
     * that a server that stops reading cannot hang the test; if they are still blocked at the end, the socket is closed.
     */
    Flood writeRepeatedlyWithoutReading(byte[] frame, int count, long timeoutMillis) throws IOException, InterruptedException {
        flush();
        int perBatch = Math.max(1, (32 * 1024) / frame.length);
        byte[] batch = new byte[perBatch * frame.length];
        for (int i = 0; i < perBatch; i++) {
            System.arraycopy(frame, 0, batch, i * frame.length, frame.length);
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long[] written = new long[1];
        boolean[] failed = new boolean[1];
        Thread writer = new Thread(() -> {
            try {
                OutputStream raw = socket.getOutputStream();
                while (written[0] < count) {
                    int frames = (int) Math.min(perBatch, count - written[0]);
                    raw.write(batch, 0, frames * frame.length);
                    raw.flush();
                    written[0] += frames;
                }
                while (System.nanoTime() < deadline) {
                    Thread.sleep(50);
                    raw.write(frame);
                    raw.flush();
                    written[0]++;
                }
            } catch (IOException closed) {
                failed[0] = !closedByClient;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "raw-http2-writer");
        writer.setDaemon(true);
        writer.start();
        writer.join(timeoutMillis + 1_000);
        if (writer.isAlive()) {
            close();
            writer.join(5_000);
        }
        return new Flood(written[0], failed[0]);
    }

    /**
     * How many copies of a frame were written, and whether the writes stopped because the server closed the connection.
     */
    static final class Flood {
        final long written;
        final boolean closedByServer;

        Flood(long written, boolean closedByServer) {
            this.written = written;
            this.closedByServer = closedByServer;
        }

        @Override
        public String toString() {
            return "Flood{written=" + written + ", closedByServer=" + closedByServer + "}";
        }
    }

    /**
     * Reads the server's frames until it closes the connection or {@code timeoutMillis} passes.
     */
    Termination awaitTermination(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        Long goAwayErrorCode = null;
        try {
            while (System.nanoTime() < deadline) {
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                Frame frame = readFrame();
                if (frame == null) {
                    return new Termination(goAwayErrorCode, !closedByClient);
                }
                if (frame.type == GOAWAY && goAwayErrorCode == null) {
                    goAwayErrorCode = readUnsignedInt(frame.payload, 4);
                }
            }
        } catch (SocketTimeoutException timeout) {
            return new Termination(goAwayErrorCode, false);
        } catch (IOException closed) {
            // reset by the server, or the socket closed by this client after a timeout
            return new Termination(goAwayErrorCode, !closedByClient);
        }
        return new Termination(goAwayErrorCode, false);
    }

    /**
     * Reads the server's frames until one matches, decoding the header block of every {@code HEADERS} frame (the
     * server's frames carry no {@code CONTINUATION}), and returns that frame, or {@code null} once the server closes the
     * connection or {@code timeoutMillis} passes.
     */
    Frame awaitFrame(Predicate<Frame> matches, long timeoutMillis) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try {
            while (System.nanoTime() < deadline) {
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                Frame frame = readFrame();
                if (frame == null) {
                    return null;
                }
                if (frame.type == HEADERS) {
                    frame.headers = decode(frame);
                }
                if (matches.test(frame)) {
                    return frame;
                }
            }
        } catch (SocketTimeoutException timeout) {
            return null;
        }
        return null;
    }

    private Http2Headers decode(Frame frame) throws IOException {
        int offset = 0;
        int end = frame.payload.length;
        if ((frame.flags & PADDED) != 0) {
            end -= frame.payload[0] & 0xFF;
            offset = 1;
        }
        if ((frame.flags & PRIORITY) != 0) {
            offset += 5;
        }
        ByteBuf block = Unpooled.wrappedBuffer(frame.payload, offset, end - offset);
        try {
            return decoder.decodeHeaders(frame.streamId, block);
        } catch (Exception e) {
            throw new IOException("could not decode the server's header block", e);
        } finally {
            block.release();
        }
    }

    /**
     * @return the next frame, or {@code null} at the end of the stream
     */
    private Frame readFrame() throws IOException {
        byte[] header = new byte[9];
        try {
            in.readFully(header);
        } catch (EOFException end) {
            return null;
        }
        int length = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
        byte[] payload = new byte[length];
        try {
            in.readFully(payload);
        } catch (EOFException end) {
            return null;
        }
        int streamId = (int) (readUnsignedInt(header, 5) & 0x7FFFFFFF);
        return new Frame(header[3] & 0xFF, header[4] & 0xFF, streamId, payload);
    }

    static byte[] uint32(long value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value};
    }

    private static long readUnsignedInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFFL) << 24) | ((bytes[offset + 1] & 0xFFL) << 16) | ((bytes[offset + 2] & 0xFFL) << 8) | (bytes[offset + 3] & 0xFFL);
    }

    @Override
    public void close() {
        closedByClient = true;
        try {
            socket.close();
        } catch (IOException ignore) {
            // already closed
        }
    }

    static final class Frame {
        final int type;
        final int flags;
        final int streamId;
        final byte[] payload;
        Http2Headers headers;

        Frame(int type, int flags, int streamId, byte[] payload) {
            this.type = type;
            this.flags = flags;
            this.streamId = streamId;
            this.payload = payload;
        }

        long errorCode() {
            return readUnsignedInt(payload, 0);
        }

        @Override
        public String toString() {
            return "Frame{type=" + type + ", flags=" + flags + ", streamId=" + streamId + ", length=" + payload.length + "}";
        }
    }

    /**
     * How a connection ended: the error code of the first {@code GOAWAY} read, if one was, and whether the server
     * closed the connection (rather than the read timing out).
     */
    static final class Termination {
        final Long goAwayErrorCode;
        final boolean closedByServer;

        Termination(Long goAwayErrorCode, boolean closedByServer) {
            this.goAwayErrorCode = goAwayErrorCode;
            this.closedByServer = closedByServer;
        }

        @Override
        public String toString() {
            return "Termination{goAwayErrorCode=" + goAwayErrorCode + ", closedByServer=" + closedByServer + "}";
        }
    }
}
