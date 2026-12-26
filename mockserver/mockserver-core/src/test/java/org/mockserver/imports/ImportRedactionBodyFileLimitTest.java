package org.mockserver.imports;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.FileBody;
import org.mockserver.model.HttpRequestAndHttpResponse;
import org.mockserver.model.StringBody;
import org.mockserver.serialization.HttpRequestAndHttpResponseSerializer;
import org.mockserver.testing.AllocationMeasurement;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * Import redaction reads at most {@code maxRequestBodySize} bytes of each body file and of all body files in one
 * import, and replaces a file it may not read in full by {@link FixtureRedactor#UNCHECKED_BODY_FILE_PLACEHOLDER}.
 */
public class ImportRedactionBodyFileLimitTest {

    private static final int LIMIT = 64 * 1024;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final MockServerLogger logger = new MockServerLogger();

    @Test
    public void aRecordedTrafficBodyFileOverTheLimitIsReplacedAfterReadingNoMoreThanTheLimit() throws Exception {
        int fileBytes = 4 * 1024 * 1024;
        File file = new File(temporaryFolder.getRoot(), "large.json");
        Files.writeString(file.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(fileBytes));
        String ndjson = ndjsonLine(responseWithFile(file));
        RecordedTrafficImporter importer = new RecordedTrafficImporter(logger);
        importer.importRecordedTraffic(ndjson, limitedOptions(LIMIT));

        long before = AllocationMeasurement.allocatedBytes();
        HttpRequestAndHttpResponse imported = importer.importRecordedTraffic(ndjson, limitedOptions(LIMIT)).getPairs().get(0);
        long allocated = AllocationMeasurement.allocatedBytes() - before;

        assertThat(imported.getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
        assertThat("bytes allocated redacting a " + fileBytes + "-byte body file", allocated, lessThan((long) fileBytes / 4));
    }

    @Test
    public void aRecordedTrafficBodyFileAtTheLimitIsRedacted() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "exact.json");
        Files.writeString(file.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT));

        HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger)
            .importRecordedTraffic(ndjsonLine(responseWithFile(file)), limitedOptions(LIMIT)).getPairs().get(0);

        String body = imported.getHttpResponse().getBodyAsString();
        assertThat(body, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(body, not(containsString("hunter2")));
    }

    @Test
    public void bodyFilesPastTheImportTotalAreReplaced() throws Exception {
        File first = new File(temporaryFolder.getRoot(), "first.json");
        File second = new File(temporaryFolder.getRoot(), "second.json");
        Files.writeString(first.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 3 / 4));
        Files.writeString(second.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 3 / 4));
        String ndjson = ndjsonLine(responseWithFile(first)) + "\n" + ndjsonLine(responseWithFile(second)) + "\n" + ndjsonLine(responseWithFile(first));

        List<HttpRequestAndHttpResponse> pairs = new RecordedTrafficImporter(logger).importRecordedTraffic(ndjson, limitedOptions(LIMIT)).getPairs();

        assertThat(pairs.get(0).getHttpResponse().getBodyAsString(), containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        assertThat(pairs.get(1).getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
        assertThat(pairs.get(2).getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
    }

    @Test
    public void eachImportHasItsOwnTotal() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "data.json");
        Files.writeString(file.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 3 / 4));
        String ndjson = ndjsonLine(responseWithFile(file));
        RecordedTrafficImporter importer = new RecordedTrafficImporter(logger);

        for (int i = 0; i < 3; i++) {
            String body = importer.importRecordedTraffic(ndjson, limitedOptions(LIMIT)).getPairs().get(0).getHttpResponse().getBodyAsString();
            assertThat(body, containsString(FixtureRedactor.REDACTED_PLACEHOLDER));
        }
    }

    @Test
    public void redactionDisabledKeepsAnOversizedBodyFile() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "large.json");
        Files.writeString(file.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2));

        HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger)
            .importRecordedTraffic(ndjsonLine(responseWithFile(file)), ImportRedaction.Options.disabled().withConfiguration(limit(LIMIT))).getPairs().get(0);

        assertThat(imported.getHttpResponse().getBody(), is(FileBody.file(file.getAbsolutePath())));
    }

    @Test
    public void anExpectationBodyFileOverTheLimitIsReplaced() throws Exception {
        File file = new File(temporaryFolder.getRoot(), "large.json");
        Files.writeString(file.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2));
        Expectation expectation = new Expectation(request("/a")).thenRespond(response().withBody(FileBody.file(file.getAbsolutePath())));

        List<Expectation> redacted = ImportRedaction.redact(List.of(expectation), limitedOptions(LIMIT));

        assertThat(redacted.get(0).getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
    }

    @Test
    public void aWireMockTemplateWhoseBodyFileIsOverTheLimitHoldsThePlaceholderWithAWarning() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "data.json").toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2));
        String stubs = "[ { \"request\": { \"urlPath\": \"/plain\" }, \"response\": { \"status\": 200, \"body\": \"ok\" } },"
            + "  { \"request\": { \"urlPath\": \"/t\" },"
            + "    \"response\": { \"status\": 200, \"headers\": { \"X-Path\": \"{{request.path}}\" }, \"bodyFileName\": \"data.json\","
            + "      \"transformers\": [ \"response-template\" ] } } ]";

        ImportResult result = new WireMockImporter().importExpectations(stubs, limitedOptions(LIMIT), files.getAbsolutePath());

        String template = result.getExpectations().get(1).getHttpResponseTemplate().getTemplate();
        assertThat(template, containsString(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER));
        assertThat(template, not(containsString("hunter2")));
        List<ImportWarning> fileWarnings = result.getWarnings().stream()
            .filter(warning -> warning.getDetail().contains("redaction placeholder"))
            .collect(Collectors.toList());
        assertThat(fileWarnings, hasSize(1));
        assertThat(fileWarnings.get(0).getItem(), is("stub[1]"));
        assertThat(fileWarnings.get(0).getConstruct(), is("response.bodyFileName"));
        assertThat(fileWarnings.get(0).getDetail(), containsString("maxRequestBodySize"));
    }

    @Test
    public void aWireMockBodyFileOverTheLimitIsStillServedFromDisk() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "large.json").toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2));
        String stub = "{ \"request\": { \"urlPath\": \"/large\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"large.json\" } }";

        ImportResult result = new WireMockImporter().importExpectations(stub, limitedOptions(LIMIT), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(),
            is(FileBody.file(new File(files, "large.json").toPath().toRealPath().toString())));
        assertThat(result.getWarnings(), hasSize(0));
    }

    @Test
    public void aWarningNamesTheRecordedExchangeWhoseBodyFileWasReplaced() throws Exception {
        File small = new File(temporaryFolder.getRoot(), "small.json");
        File large = new File(temporaryFolder.getRoot(), "large.json");
        Files.writeString(small.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT / 4));
        Files.writeString(large.toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2));
        List<org.mockserver.log.model.LogEntry> warnings = new java.util.ArrayList<>();
        MockServerLogger capturing = new MockServerLogger() {
            @Override
            public boolean isEnabledForInstance(org.slf4j.event.Level level) {
                return true;
            }

            @Override
            public void logEvent(org.mockserver.log.model.LogEntry logEntry) {
                if (logEntry.getLogLevel() == org.slf4j.event.Level.WARN) {
                    warnings.add(logEntry);
                }
            }
        };

        new RecordedTrafficImporter(capturing).importRecordedTraffic(ndjsonLine(responseWithFile(small)) + "\n" + ndjsonLine(responseWithFile(large)), limitedOptions(LIMIT));

        assertThat(warnings, hasSize(1));
        assertThat(warnings.get(0).getMessageFormat(), containsString("recorded exchange {} "));
        assertThat(warnings.get(0).getArguments()[0], is((Object) 2));
        assertThat(String.valueOf(warnings.get(0).getArguments()[1]), containsString(LIMIT + "-byte allowance"));
    }

    @Test(timeout = 20_000)
    public void aRecordedTrafficBodyFileThatIsAFifoIsReplacedWithoutBlocking() throws Exception {
        File fifo = new File(temporaryFolder.getRoot(), "fifo");
        boolean created;
        try {
            created = new ProcessBuilder("mkfifo", fifo.getAbsolutePath()).start().waitFor() == 0;
        } catch (java.io.IOException noMkfifo) {
            created = false;
        }
        org.junit.Assume.assumeTrue("mkfifo is not available", created);

        HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger)
            .importRecordedTraffic(ndjsonLine(responseWithFile(fifo)), limitedOptions(LIMIT)).getPairs().get(0);

        assertThat(imported.getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
    }

    @Test
    public void aRecordedTrafficBodyFileThatIsADirectoryIsReplaced() throws Exception {
        File directory = temporaryFolder.newFolder("not-a-file");

        HttpRequestAndHttpResponse imported = new RecordedTrafficImporter(logger)
            .importRecordedTraffic(ndjsonLine(responseWithFile(directory)), limitedOptions(LIMIT)).getPairs().get(0);

        assertThat(imported.getHttpResponse().getBody(), is(StringBody.exact(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER)));
    }

    @Test
    public void aTemplatedBodyFileTooLargeToInlineOrCheckGivesOneWarningAboutThePlaceholder() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "data.json").toPath(), ImportRedactionBodyFileTest.largeJsonWithSecret(LIMIT * 2).replace("hunter2", "{{request.path}}"));
        String stub = "{ \"request\": { \"urlPath\": \"/t\" },"
            + "  \"response\": { \"status\": 200, \"headers\": { \"X-Path\": \"{{request.path}}\" }, \"bodyFileName\": \"data.json\","
            + "    \"transformers\": [ \"response-template\" ] } }";

        ImportResult result = new WireMockImporter(limit(LIMIT)).importExpectations(stub, limitedOptions(LIMIT), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate().getTemplate(), containsString(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER));
        List<ImportWarning> fileWarnings = result.getWarnings().stream()
            .filter(warning -> "response.bodyFileName".equals(warning.getConstruct()))
            .collect(Collectors.toList());
        assertThat(fileWarnings, hasSize(1));
        assertThat(fileWarnings.get(0).getDetail(), containsString("redaction placeholder"));
        assertThat(fileWarnings.get(0).getDetail(), not(containsString("served from disk")));
    }

    private static HttpRequestAndHttpResponse responseWithFile(File file) {
        return new HttpRequestAndHttpResponse()
            .withHttpRequest(request("/a"))
            .withHttpResponse(response().withStatusCode(200).withBody(FileBody.file(file.getAbsolutePath())));
    }

    private static ImportRedaction.Options limitedOptions(int limit) {
        return ImportRedaction.Options.enabled().withConfiguration(limit(limit));
    }

    private static Configuration limit(int limit) {
        return new Configuration().maxRequestBodySize(limit);
    }

    private String ndjsonLine(HttpRequestAndHttpResponse pair) {
        return new HttpRequestAndHttpResponseSerializer(logger).serialize(pair).replaceAll("\\s*\\n\\s*", " ").trim();
    }
}
