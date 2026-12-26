package org.mockserver.netty.integration.mock;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockserver.client.MockServerClient;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.model.ConnectionOptions;
import org.mockserver.netty.MockServer;
import org.mockserver.netty.integration.PipelinedHttp1Client;
import org.mockserver.netty.integration.PipelinedHttp1Client.Response;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.model.ConnectionOptions.connectionOptions;
import static org.mockserver.model.Delay.delay;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequest;
import static org.mockserver.netty.integration.PipelinedHttp1Client.rawRequestWithBody;
import static org.mockserver.stop.Stop.stopQuietly;

/**
 * A response with a {@code connectionOptions.chunkSize} is sent in at most {@link BodyDecoderEncoder#MAX_CHUNKS}
 * chunks, with or without a {@code chunkDelay}; below that, chunks are cut exactly at the chunk size, and a chunk size
 * of 0 or less sends the whole body as one chunk.
 */
public class ChunkSizeBoundIntegrationTest {

    private static MockServer mockServer;
    private static MockServerClient mockServerClient;
    private static int port;

    @BeforeClass
    public static void startServer() {
        mockServer = new MockServer(configuration().logLevel("WARN"), 0);
        port = mockServer.getLocalPort();
        mockServerClient = new MockServerClient("127.0.0.1", port);
    }

    @AfterClass
    public static void stopServer() {
        stopQuietly(mockServerClient);
        stopQuietly(mockServer);
    }

    @Before
    public void resetExpectations() {
        mockServerClient.reset();
    }

    @Test
    public void shouldSendTheWholeBodyAsOneChunkForAChunkSizeOfZeroOrLess() throws IOException {
        for (int chunkSize : new int[]{0, -1}) {
            mockServerClient.reset();
            String expectation = "{ \"httpRequest\" : { \"path\" : \"/chunked\" }, \"httpResponse\" : { \"body\" : \"some body\", \"connectionOptions\" : { \"chunkSize\" : " + chunkSize + " } } }";
            try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
                client.pipeline(rawRequestWithBody("PUT", "/mockserver/expectation", expectation, "Content-Type: application/json"));
                Response response = client.readResponse();

                assertThat(String.valueOf(chunkSize), response.status, is(201));
            }

            assertThat(String.valueOf(chunkSize), chunksOf("/chunked"), contains("some body"));
        }
    }

    @Test
    public void shouldCutABodyExactlyAtTheChunkSize() throws IOException {
        String body = "some_long_response_body_delivered_in_chunks";
        mockServerClient.when(request("/chunked")).respond(response(body).withConnectionOptions(connectionOptions().withChunkSize(10)));

        List<String> chunks = chunksOf("/chunked");

        assertThat(chunks, contains("some_long_", "response_b", "ody_delive", "red_in_chu", "nks"));
    }

    @Test
    public void shouldSendALargeBodyWithAOneByteChunkSizeInAtMostTheChunkLimit() throws IOException {
        assertBoundedChunks(connectionOptions().withChunkSize(1));
    }

    @Test
    public void shouldSendALargeDelayedBodyWithAOneByteChunkSizeInAtMostTheChunkLimit() throws IOException {
        assertBoundedChunks(connectionOptions().withChunkSize(1).withChunkDelay(delay(MILLISECONDS, 0)));
    }

    private void assertBoundedChunks(ConnectionOptions options) throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 0; body.length() < 100_000; i++) {
            body.append(i).append(',');
        }
        mockServerClient.when(request("/large")).respond(response(body.toString()).withConnectionOptions(options));

        List<String> chunks = chunksOf("/large");

        int expectedChunkSize = (body.length() + BodyDecoderEncoder.MAX_CHUNKS - 1) / BodyDecoderEncoder.MAX_CHUNKS;
        assertThat(chunks.size(), lessThanOrEqualTo(BodyDecoderEncoder.MAX_CHUNKS));
        assertThat(chunks.size(), is((body.length() + expectedChunkSize - 1) / expectedChunkSize));
        List<Integer> sizes = new ArrayList<>();
        chunks.subList(0, chunks.size() - 1).forEach(chunk -> sizes.add(chunk.length()));
        assertThat(sizes, everyItem(is(expectedChunkSize)));
        assertThat(String.join("", chunks), is(body.toString()));
    }

    /**
     * The chunks of a chunked response, as they were framed on the wire.
     */
    private static List<String> chunksOf(String path) throws IOException {
        try (PipelinedHttp1Client client = PipelinedHttp1Client.plain(port)) {
            client.pipeline(rawRequest("GET", path, "Connection: close"));
            String head = client.readHead();
            assertThat(head, containsString("HTTP/1.1 200 OK"));
            assertThat(head.toLowerCase(), containsString("transfer-encoding: chunked"));
            assertThat(head.toLowerCase(), not(containsString("content-length")));
            String wire = client.readUntilClosedOrQuiet(10_000);
            List<String> chunks = new ArrayList<>();
            int position = 0;
            while (true) {
                int lineEnd = wire.indexOf("\r\n", position);
                int size = Integer.parseInt(wire.substring(position, lineEnd), 16);
                position = lineEnd + 2;
                if (size == 0) {
                    assertThat(wire.substring(position), is("\r\n"));
                    return chunks;
                }
                chunks.add(wire.substring(position, position + size));
                position += size;
                assertThat(wire.substring(position, position + 2), is("\r\n"));
                position += 2;
            }
        }
    }
}
