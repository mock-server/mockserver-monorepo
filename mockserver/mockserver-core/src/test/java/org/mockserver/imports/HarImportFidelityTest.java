package org.mockserver.imports;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import org.junit.Test;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.LogEventRequestAndResponse;
import org.mockserver.model.MediaType;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.har.HarConverter;

import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.mockserver.model.BinaryBody.binary;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * A HAR import serves the bytes the HAR describes: a body exported by MockServer, or captured by a browser, comes back
 * byte for byte, whether it is binary or text, and its headers come back with it.
 */
public class HarImportFidelityTest {

    // the start of a PNG file: bytes that are not valid UTF-8 (0x89) and include NUL and 0xFF
    private static final byte[] PNG_BYTES = {
        (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0x00, 0x00, 0x00, 0x0d, 'I', 'H', 'D', 'R',
        (byte) 0xff, (byte) 0xd8, (byte) 0xc3, (byte) 0x28, (byte) 0xfe, (byte) 0x80
    };

    private final HarConverter harConverter = new HarConverter();

    @Test
    public void aBinaryResponseBodyExportedToHarImportsByteForByte() {
        String har = export(response()
            .withStatusCode(200)
            .withHeader("Content-Type", "image/png")
            .withHeader("X-Cache", "HIT")
            .withBody(binary(PNG_BYTES, MediaType.parse("image/png"))));

        HttpResponse imported = importSingle(har);

        assertThat(servedBytes(imported), is(PNG_BYTES));
        assertThat(imported.getFirstHeader("Content-Type"), is("image/png"));
        assertThat(imported.getFirstHeader("X-Cache"), is("HIT"));
    }

    @Test
    public void aTextResponseBodyExportedToHarImportsByteForByte() {
        String json = "{\"name\":\"café ✓\",\"city\":\"Zürich\"}";
        String har = export(response()
            .withStatusCode(200)
            .withHeader("Content-Type", "application/json; charset=utf-8")
            .withHeader("ETag", "\"v1\"")
            .withBody(json));

        HttpResponse imported = importSingle(har);

        assertThat(servedBytes(imported), is(json.getBytes(UTF_8)));
        assertThat(imported.getBodyAsString(), is(json));
        assertThat(imported.getFirstHeader("ETag"), is("\"v1\""));
    }

    @Test
    public void aBase64BinaryBodyCapturedByABrowserImportsByteForByte() {
        // as Chrome DevTools "Save all as HAR with content" writes an image response
        String har = "{\"log\":{\"version\":\"1.2\",\"creator\":{\"name\":\"WebInspector\",\"version\":\"537.36\"},\"entries\":[{" +
            "\"request\":{\"method\":\"GET\",\"url\":\"https://cdn.example.com/logo.png\",\"httpVersion\":\"http/2.0\",\"headers\":[],\"queryString\":[]}," +
            "\"response\":{\"status\":200,\"statusText\":\"\",\"httpVersion\":\"http/2.0\"," +
            "\"headers\":[{\"name\":\"content-type\",\"value\":\"image/png\"},{\"name\":\"cache-control\",\"value\":\"max-age=3600\"}]," +
            "\"content\":{\"size\":" + PNG_BYTES.length + ",\"mimeType\":\"image/png\",\"text\":\"" + Base64.getEncoder().encodeToString(PNG_BYTES) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse imported = importSingle(har);

        assertThat(imported.getBody(), instanceOf(BinaryBody.class));
        assertThat(servedBytes(imported), is(PNG_BYTES));
        assertThat(imported.getFirstHeader("cache-control"), is("max-age=3600"));
    }

    @Test
    public void aBase64BodyWithNoMimeTypeThatIsNotTextImportsByteForByte() {
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/blob\"}," +
            "\"response\":{\"status\":200,\"content\":{\"text\":\"" + Base64.getEncoder().encodeToString(PNG_BYTES) + "\",\"encoding\":\"base64\"}}}]}}";

        assertThat(servedBytes(importSingle(har)), is(PNG_BYTES));
    }

    @Test
    public void aBase64TextBodyStaysReadableTextAndIsServedInItsDeclaredCharset() {
        byte[] latin1 = "naïve façade".getBytes(ISO_8859_1);
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/legacy\"}," +
            "\"response\":{\"status\":200,\"content\":{\"mimeType\":\"text/plain; charset=ISO-8859-1\"," +
            "\"text\":\"" + Base64.getEncoder().encodeToString(latin1) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse imported = importSingle(har);

        assertThat(imported.getBodyAsString(), is("naïve façade"));
        assertThat(servedBytes(imported), is(latin1));
    }

    @Test
    public void aNonAsciiTextBodyWithNoCharsetIsNotReadAsLatin1() {
        byte[] utf8 = "usuario=josé&contraseña=QZ7VXKJ9MBRT".getBytes(UTF_8);
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/form\"}," +
            "\"response\":{\"status\":200,\"headers\":[{\"name\":\"Content-Type\",\"value\":\"text/plain\"}]," +
            "\"content\":{\"mimeType\":\"text/plain\",\"text\":\"" + Base64.getEncoder().encodeToString(utf8) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse kept = new HarImporter().importExpectations(har, ImportRedaction.Options.disabled()).get(0).getHttpResponse();
        HttpResponse redacted = new HarImporter().importExpectations(har, ImportRedaction.Options.enabled()
            .withAdditionalSensitiveBodyFields(List.of("contraseña"))).get(0).getHttpResponse();

        assertThat(kept.getBody(), instanceOf(BinaryBody.class));
        assertThat(kept.getBody().getContentType(), is("text/plain"));
        assertThat(servedBytes(kept), is(utf8));
        assertThat(new String(servedBytes(redacted), UTF_8).contains("QZ7VXKJ9MBRT"), is(false));
    }

    @Test
    public void eightBitBytesLabelledUtf16AreKeptAsBinaryAndRedacted() {
        byte[] latin1 = "pwd=QZ7VXKJ9MBRT&n=café!".getBytes(ISO_8859_1); // even length, so it also decodes as UTF-16BE
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/form\"}," +
            "\"response\":{\"status\":200,\"headers\":[{\"name\":\"Content-Type\",\"value\":\"text/plain; charset=UTF-16BE\"}]," +
            "\"content\":{\"text\":\"" + Base64.getEncoder().encodeToString(latin1) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse kept = new HarImporter().importExpectations(har, ImportRedaction.Options.disabled()).get(0).getHttpResponse();
        HttpResponse redacted = importSingle(har);

        assertThat(kept.getBody(), instanceOf(BinaryBody.class));
        assertThat(servedBytes(kept), is(latin1));
        assertThat(new String(servedBytes(redacted), ISO_8859_1).contains("QZ7VXKJ9MBRT"), is(false));
    }

    @Test
    public void anAsciiTextBodyWithNoCharsetStaysText() {
        String har = "{\"log\":{\"entries\":[{\"request\":{\"method\":\"GET\",\"url\":\"http://example.com/txt\"}," +
            "\"response\":{\"status\":200,\"headers\":[{\"name\":\"Content-Type\",\"value\":\"text/plain\"}]," +
            "\"content\":{\"mimeType\":\"text/plain\",\"text\":\"" + Base64.getEncoder().encodeToString("plain ascii".getBytes(UTF_8)) + "\",\"encoding\":\"base64\"}}}]}}";

        HttpResponse imported = importSingle(har);

        assertThat(imported.getBodyAsString(), is("plain ascii"));
        assertThat(imported.getBody(), instanceOf(org.mockserver.model.StringBody.class));
    }

    @Test
    public void anImportedBinaryBodySurvivesTheControlPlaneSerializationRoundTrip() {
        String har = export(response().withStatusCode(200).withHeader("Content-Type", "application/octet-stream")
            .withBody(binary(PNG_BYTES)));
        Expectation expectation = new HarImporter().importExpectations(har).get(0);
        ExpectationSerializer serializer = new ExpectationSerializer(new MockServerLogger());

        Expectation reloaded = serializer.deserialize(serializer.serialize(expectation));

        assertThat(servedBytes(reloaded.getHttpResponse()), is(PNG_BYTES));
    }

    private String export(HttpResponse httpResponse) {
        return harConverter.serialize(List.of(new LogEventRequestAndResponse()
            .withTimestamp("2026-12-01T10:00:00.000Z")
            .withHttpRequest(request("/assets/item").withMethod("GET").withHeader("host", "example.com"))
            .withHttpResponse(httpResponse)));
    }

    private static HttpResponse importSingle(String har) {
        List<Expectation> expectations = new HarImporter().importExpectations(har);
        assertThat(expectations.size(), is(1));
        return expectations.get(0).getHttpResponse();
    }

    private static byte[] servedBytes(HttpResponse response) {
        ByteBuf buffer = new BodyDecoderEncoder().bodyToByteBuf(response.getBody(), response.getFirstHeader("Content-Type"));
        try {
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }
}
