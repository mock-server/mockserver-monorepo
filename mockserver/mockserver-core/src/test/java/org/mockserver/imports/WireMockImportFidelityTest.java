package org.mockserver.imports;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.codec.BodyDecoderEncoder;
import org.mockserver.mock.Expectation;
import org.mockserver.model.BinaryBody;
import org.mockserver.model.FileBody;
import org.mockserver.model.HttpResponse;

import java.io.File;
import java.nio.file.Files;
import java.util.Base64;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * A WireMock import serves the bytes the stub describes, and never inlines a templated body file larger than the
 * largest body MockServer accepts.
 */
public class WireMockImportFidelityTest {

    // the start of a PNG file: bytes that are not valid UTF-8 (0x89) and include NUL and 0xFF
    private static final byte[] PNG_BYTES = {
        (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0x00, 0x00, 0x00, 0x0d, 'I', 'H', 'D', 'R',
        (byte) 0xff, (byte) 0xd8, (byte) 0xc3, (byte) 0x28, (byte) 0xfe, (byte) 0x80
    };

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void aBinaryBase64BodyIsServedByteForByte() {
        String stub = "{ \"request\": { \"method\": \"GET\", \"urlPath\": \"/images/logo.png\" }," +
            "  \"response\": { \"status\": 200, \"headers\": { \"Content-Type\": \"image/png\" }," +
            "                \"base64Body\": \"" + Base64.getEncoder().encodeToString(PNG_BYTES) + "\" } }";

        ImportResult result = new WireMockImporter().importExpectations(stub);

        HttpResponse response = result.getExpectations().get(0).getHttpResponse();
        assertThat(response.getBody(), instanceOf(BinaryBody.class));
        assertThat(servedBytes(response), is(PNG_BYTES));
        assertThat(result.getWarnings(), is(empty()));
    }

    @Test
    public void aBinaryBase64BodyWithNoContentTypeIsServedByteForByte() {
        String stub = "{ \"request\": { \"urlPath\": \"/blob\" }," +
            "  \"response\": { \"status\": 200, \"base64Body\": \"" + Base64.getEncoder().encodeToString(PNG_BYTES) + "\" } }";

        HttpResponse response = new WireMockImporter().importExpectations(stub).getExpectations().get(0).getHttpResponse();

        assertThat(servedBytes(response), is(PNG_BYTES));
    }

    @Test
    public void aTextBase64BodyStaysReadableText() {
        String json = "{\"greeting\":\"grüß dich\"}";
        String stub = "{ \"request\": { \"urlPath\": \"/greeting\" }," +
            "  \"response\": { \"status\": 200, \"headers\": { \"Content-Type\": \"application/json\" }," +
            "                \"base64Body\": \"" + Base64.getEncoder().encodeToString(json.getBytes(UTF_8)) + "\" } }";

        HttpResponse response = new WireMockImporter().importExpectations(stub).getExpectations().get(0).getHttpResponse();

        assertThat(response.getBodyAsString(), is(json));
        assertThat(servedBytes(response), is(json.getBytes(UTF_8)));
    }

    @Test
    public void aTemplatedBodyFileUpToTheLimitIsInlinedAsATemplate() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}";
        // the limit covers the response template made from the file, which is longer than the file
        String translated = "hello {{request.queryStringParameters.name.0}}";
        Files.writeString(new File(files, "greeting.txt").toPath(), template);

        ImportResult result = new WireMockImporter(WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE)).importExpectations(templatedFileStub("greeting.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        Expectation expectation = result.getExpectations().get(0);
        assertThat(expectation.getHttpResponseTemplate(), notNullValue());
        assertThat(expectation.getHttpResponseTemplate().getTemplate(), containsString(translated));
        assertThat(expectation.getHttpResponse(), nullValue());
        assertThat(result.getWarnings().stream().map(ImportWarning::getConstruct).collect(Collectors.toList()), not(hasItem("response.bodyFileName")));
    }

    @Test
    public void aTemplatedBodyFileWhoseTemplateIsOverTheLimitIsServedFromDiskWithAWarning() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}";
        File file = new File(files, "greeting.txt");
        Files.writeString(file.toPath(), template);

        ImportResult result = new WireMockImporter(WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE) - 1).importExpectations(templatedFileStub("greeting.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        Expectation expectation = result.getExpectations().get(0);
        assertThat(expectation.getHttpResponseTemplate(), nullValue());
        assertThat(((FileBody) expectation.getHttpResponse().getBody()).getFilePath(), is(file.toPath().toRealPath().toString()));
        assertThat(result.getWarnings(), hasSize(1));
        assertThat(result.getWarnings().get(0).getConstruct(), is("response.bodyFileName"));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("raise maxRequestBodySize"));
    }

    @Test
    public void aTemplatedBodyFileOverTheLimitIsServedFromDiskWithAWarning() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}!";
        File file = new File(files, "greeting.txt");
        Files.writeString(file.toPath(), template);

        ImportResult result = new WireMockImporter(template.length() - 1).importExpectations(templatedFileStub("greeting.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        Expectation expectation = result.getExpectations().get(0);
        assertThat(expectation.getHttpResponseTemplate(), nullValue());
        assertThat(expectation.getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(((FileBody) expectation.getHttpResponse().getBody()).getFilePath(), is(file.toPath().toRealPath().toString()));
        assertThat(result.getWarnings(), hasSize(1));
        ImportWarning warning = result.getWarnings().get(0);
        assertThat(warning.getItem(), is("stub[0]"));
        assertThat(warning.getConstruct(), is("response.bodyFileName"));
        assertThat(warning.getDetail(), containsString("29 bytes"));
        assertThat(warning.getDetail(), containsString("maxRequestBodySize"));
        assertThat(warning.getDetail(), containsString("served from disk without rendering"));
        assertThat(warning.getDetail(), containsString("raise maxRequestBodySize"));
    }

    @Test
    public void aBodyFileNameThatIsNotAValidPathGivesAWarningAndTheRestStillImport() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "ok.txt").toPath(), "fine");
        String stubs = "[ { \"request\": { \"urlPath\": \"/bad\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"in.txt\\u0000\" } }," +
            "  { \"request\": { \"urlPath\": \"/ok\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"ok.txt\" } } ]";

        ImportResult result = new WireMockImporter().importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations(), hasSize(2));
        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), nullValue());
        assertThat(result.getExpectations().get(1).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(result.getWarnings(), hasSize(1));
        assertThat(result.getWarnings().get(0).getItem(), is("stub[0]"));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("not a valid file name"));
    }

    private static String templatedFileStub(String bodyFileName) {
        return "{ \"request\": { \"urlPath\": \"/greet\" }," +
            "  \"response\": { \"status\": 200, \"bodyFileName\": \"" + bodyFileName + "\", \"transformers\": [ \"response-template\" ] } }";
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
