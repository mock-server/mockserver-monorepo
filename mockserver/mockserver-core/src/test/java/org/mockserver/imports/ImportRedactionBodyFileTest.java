package org.mockserver.imports;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Body;
import org.mockserver.model.FileBody;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.HttpRequestAndHttpResponseSerializer;
import org.mockserver.testing.AllocationMeasurement;

import java.io.File;
import java.nio.file.Files;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Import redaction of {@link FileBody} bodies within the default limit: a body file is not read where redaction keeps
 * the reference, and otherwise is redacted exactly as when the whole file is read.
 */
public class ImportRedactionBodyFileTest {

    private static final int LARGE_FILE_BYTES = 4 * 1024 * 1024;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final MockServerLogger logger = new MockServerLogger();

    @Test
    public void aWireMockBodyFileIsKeptWithoutBeingRead() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "large.json").toPath(), largeJsonWithSecret(LARGE_FILE_BYTES));
        String stub = "{ \"request\": { \"urlPath\": \"/large\" },"
            + "  \"response\": { \"status\": 200, \"headers\": { \"Content-Type\": \"application/json\" }, \"bodyFileName\": \"large.json\" } }";
        WireMockImporter importer = new WireMockImporter();
        importer.importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        long before = AllocationMeasurement.allocatedBytes();
        ImportResult result = importer.importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());
        long allocated = AllocationMeasurement.allocatedBytes() - before;

        assertThat("bytes allocated importing a stub that names a " + LARGE_FILE_BYTES + "-byte file", allocated, lessThan((long) LARGE_FILE_BYTES / 4));
        assertThat(result.getWarnings(), is(empty()));
        Body<?> body = result.getExpectations().get(0).getHttpResponse().getBody();
        assertThat(body, instanceOf(FileBody.class));
        assertThat(((FileBody) body).getFilePath(), is(new File(files, "large.json").toPath().toRealPath().toString()));
    }

    @Test
    public void aWireMockBodyFileHoldingASecretFieldIsKeptAsAFileReference() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "user.json").toPath(), "{\"name\":\"Alice\",\"password\":\"hunter2\"}");
        String stub = "{ \"request\": { \"urlPath\": \"/user\" },"
            + "  \"response\": { \"status\": 200, \"headers\": { \"Content-Type\": \"application/json\", \"Authorization\": \"Bearer abc\" }, \"bodyFileName\": \"user.json\" } }";

        ImportResult result = new WireMockImporter().importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        HttpResponse response = result.getExpectations().get(0).getHttpResponse();
        assertThat(response.getBody(), is(FileBody.file(new File(files, "user.json").toPath().toRealPath().toString(), org.mockserver.model.MediaType.APPLICATION_JSON)));
        assertThat(response.getFirstHeader("Authorization"), is(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(response.getFirstHeader("Content-Type"), is("application/json"));
        assertThat(result.getWarnings(), is(empty()));
    }

    @Test
    public void aWireMockTemplateWithABodyFileIsRedactedAsBefore() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "data.json").toPath(), "{\"note\":\"plain\",\"password\":\"hunter2\"}");
        String stub = "{ \"request\": { \"urlPath\": \"/t\" },"
            + "  \"response\": { \"status\": 200, \"headers\": { \"X-Path\": \"{{request.path}}\" }, \"bodyFileName\": \"data.json\","
            + "    \"transformers\": [ \"response-template\" ] } }";

        ImportResult result = new WireMockImporter().importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        Expectation expectation = result.getExpectations().get(0);
        String template = expectation.getHttpResponseTemplate().getTemplate();
        assertThat(template, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(template, not(containsString("hunter2")));
        assertThat(template, not(containsString(FixtureRedactor.UNPARSEABLE_BODY_PLACEHOLDER)));
    }

    @Test
    public void aRecordedTrafficBodyFileIsRedactedExactlyAsWhenReadWhole() throws Exception {
        File json = writeFile("data.json", "{ \"user\" : \"alice\", \"api_key\" : \"sk-live-1\", \"nested\": [ {\"token\": \"t\"} ] }".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        File binary = writeFile("data.bin", new byte[]{'{', '"', 'p', 'a', 's', 's', 'w', 'o', 'r', 'd', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'});
        File text = writeFile("data.txt", "plain text with no field names".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        File malformed = writeFile("broken.json", "{\"password\": \"secret\", ".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        for (File file : new File[]{json, binary, text, malformed}) {
            HttpRequestAndHttpResponse pair = new HttpRequestAndHttpResponse()
                .withHttpRequest(request("/upload").withMethod("POST").withBody(FileBody.file(file.getAbsolutePath())))
                .withHttpResponse(response().withStatusCode(200).withBody(FileBody.file(file.getAbsolutePath())));
            HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger).importRecordedTraffic(ndjsonLine(pair)).getPairs().get(0);

            FixtureRedactor wholeFileRedactor = wholeFileRedactor();
            HttpResponse expectedResponse = wholeFileRedactor.redactResponseObject(pair.getHttpResponse());
            Body<?> expectedRequestBody = ((org.mockserver.model.HttpRequest) wholeFileRedactor.redactRequestDefinition(pair.getHttpRequest())).getBody();

            assertThat(file.getName(), imported.getHttpResponse().getBody(), is(expectedResponse.getBody()));
            assertThat(file.getName(), imported.getHttpResponse().getBody().getRawBytes(), is(expectedResponse.getBody().getRawBytes()));
            assertThat(file.getName(), imported.getHttpRequest().getBody(), is(expectedRequestBody));
            assertThat(file.getName(), imported.getHttpRequest().getBody().getRawBytes(), is(expectedRequestBody.getRawBytes()));
        }
    }

    @Test
    public void aMissingRecordedTrafficBodyFileIsKept() {
        String missing = new File(temporaryFolder.getRoot(), "missing.json").getAbsolutePath();
        HttpRequestAndHttpResponse pair = new HttpRequestAndHttpResponse()
            .withHttpRequest(request("/a"))
            .withHttpResponse(response().withStatusCode(200).withBody(FileBody.file(missing)));

        HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger).importRecordedTraffic(ndjsonLine(pair)).getPairs().get(0);

        assertThat(imported.getHttpResponse().getBody(), is(FileBody.file(missing)));
    }

    private FixtureRedactor wholeFileRedactor() {
        Set<String> headers = new LinkedHashSet<>(FixtureRedactor.defaultSensitiveHeaders());
        return new FixtureRedactor(headers, ImportRedaction.DEFAULT_SENSITIVE_BODY_FIELDS);
    }

    private File writeFile(String name, byte[] content) throws Exception {
        File file = new File(temporaryFolder.getRoot(), name);
        Files.write(file.toPath(), content);
        return file;
    }

    private String ndjsonLine(HttpRequestAndHttpResponse pair) {
        return new HttpRequestAndHttpResponseSerializer(logger).serialize(pair).replaceAll("\\s*\\n\\s*", " ").trim();
    }

    static String largeJsonWithSecret(int bytes) {
        String prefix = "{\"password\":\"hunter2\",\"filler\":\"";
        String suffix = "\"}";
        return prefix + "x".repeat(bytes - prefix.length() - suffix.length()) + suffix;
    }
}
