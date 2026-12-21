package org.mockserver.codec;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.util.ReferenceCountUtil;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Over real sockets: a request rejected for its {@code Expect} header is answered, then its connection ends with a
 * lingering close, so a client that writes its whole body, and a request after it, before reading anything still
 * reads the rejection and a clean end of stream. Nothing after the rejection reaches the handlers behind the
 * aggregator, not even a report of the rejected request as cut short when the connection closes.
 */
public class RejectedExpectationLingeringCloseTest {

    private static final int MAX_CONTENT_LENGTH = 1024;
    private static final int BODY_LENGTH = 4 * 1024 * 1024;

    private EventLoopGroup group;
    private Channel server;
    private final BlockingQueue<Channel> accepted = new LinkedBlockingQueue<>();
    private final List<Object> reachedTheTail = new CopyOnWriteArrayList<>();
    private final CountDownLatch inactive = new CountDownLatch(1);

    @Before
    public void startServer() throws InterruptedException {
        group = new NioEventLoopGroup(1);
        server = new ServerBootstrap()
            .group(group)
            .channel(NioServerSocketChannel.class)
            .childHandler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel channel) {
                    channel.pipeline().addLast(new HttpServerCodec());
                    channel.pipeline().addLast(HttpObjectAggregators.httpObjectAggregator(MAX_CONTENT_LENGTH));
                    channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            reachedTheTail.add(msg instanceof HttpRequest ? ((HttpRequest) msg).uri() : msg.getClass().getSimpleName());
                            ReferenceCountUtil.release(msg);
                        }

                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                            reachedTheTail.add(cause);
                        }

                        @Override
                        public void channelInactive(ChannelHandlerContext ctx) {
                            // after the aggregator's own channelInactive, which would report a request cut short
                            inactive.countDown();
                        }
                    });
                    accepted.add(channel);
                }
            })
            .bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
    }

    @After
    public void stopServer() {
        server.close().syncUninterruptibly();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    @Test
    public void shouldDeliverExpectationFailedToAClientStillSendingTheBody() throws Exception {
        assertRejectedThenLingeringClose("Expect: foo", "HTTP/1.1 417 ");
    }

    @Test
    public void shouldDeliverTooLargeToAClientStillSendingTheBodyOfARequestExpectingContinue() throws Exception {
        assertRejectedThenLingeringClose("Expect: 100-continue", "HTTP/1.1 413 ");
    }

    private void assertRejectedThenLingeringClose(String expect, String statusLine) throws Exception {
        Channel channel;
        try (Socket client = new Socket("127.0.0.1", ((InetSocketAddress) server.localAddress()).getPort())) {
            client.setSoTimeout(10_000);
            channel = accepted.poll(10, TimeUnit.SECONDS);
            assertThat(channel, notNullValue());
            OutputStream out = client.getOutputStream();
            out.write(ascii("POST /upload HTTP/1.1\r\nHost: x\r\n" + expect + "\r\nContent-Length: " + BODY_LENGTH + "\r\n\r\n"));
            byte[] chunk = new byte[16 * 1024];
            try {
                for (int written = 0; written < BODY_LENGTH; written += chunk.length) {
                    out.write(chunk);
                }
                out.write(ascii("GET /after HTTP/1.1\r\nHost: x\r\n\r\n"));
                out.flush();
            } catch (IOException e) {
                throw new AssertionError("the connection failed while the body was sent", e);
            }

            String response = readUntilEndOfStream(client.getInputStream());
            assertThat(response, startsWith(statusLine));
            assertThat(response.toLowerCase(), containsString("connection: close"));
            assertThat("one response only", response.indexOf("HTTP/1.1", 1), is(-1));
            assertThat("the output ended, and the socket waits for the client to close", channel.isOpen(), is(true));
        }
        assertThat("closed once the client closed", channel.closeFuture().await(10, TimeUnit.SECONDS), is(true));
        assertThat("the close reached the tail", inactive.await(10, TimeUnit.SECONDS), is(true));
        assertThat("no request, and no report of one cut short, after the rejection", reachedTheTail, empty());
    }

    private static String readUntilEndOfStream(InputStream in) {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            for (int read = in.read(buf); read >= 0; read = in.read(buf)) {
                received.write(buf, 0, read);
            }
        } catch (IOException e) {
            throw new AssertionError("the connection failed after " + received.size() + " bytes: [" + received.toString(StandardCharsets.UTF_8) + "]", e);
        }
        return received.toString(StandardCharsets.UTF_8);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }
}
