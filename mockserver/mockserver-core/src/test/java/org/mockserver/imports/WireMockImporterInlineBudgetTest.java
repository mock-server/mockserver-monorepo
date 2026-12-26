package org.mockserver.imports;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.mock.action.http.FileBodyMaterialiser;
import org.mockserver.model.FileBody;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockserver.model.HttpRequest.request;

public class WireMockImporterInlineBudgetTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void stubsSharingOneFileInlineItOnlyUntilTheImportBudgetIsSpent() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "page.txt").toPath(), "x".repeat(2_980) + " {{request.path}}");
        ImportResult result = new WireMockImporter(10_000).importExpectations(stubsNaming("page.txt", 20), ImportRedaction.Options.enabled(), files.getAbsolutePath());

        List<Expectation> expectations = result.getExpectations();
        assertThat(expectations, hasSize(20));
        for (int i = 0; i < 3; i++) {
            assertThat("stub " + i + " is rendered", expectations.get(i).getHttpResponseTemplate(), is(notNullValue()));
        }
        for (int i = 3; i < 20; i++) {
            assertThat("stub " + i + " is served from disk", expectations.get(i).getHttpResponse().getBody(), instanceOf(FileBody.class));
            assertThat(expectations.get(i).getHttpResponseTemplate(), is(nullValue()));
        }
        List<String> budgetWarnings = budgetWarnings(result);
        assertThat(budgetWarnings, hasSize(17));
        assertThat(budgetWarnings, everyItem(containsString("raise maxRequestBodySize")));
    }

    @Test
    public void aStubPastTheBudgetIsServedFromDiskByteForByte() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Path page = new File(files, "page.txt").toPath();
        Files.writeString(page, "café ☃ \"quoted\" \\ {{request.path}} {{request.query.q}}\n".repeat(40), UTF_8);
        ImportResult result = new WireMockImporter(Files.size(page) * 3 / 2).importExpectations(stubsNaming("page.txt", 2), ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        FileBody fromDisk = (FileBody) result.getExpectations().get(1).getHttpResponse().getBody();
        byte[] served = new FileBodyMaterialiser(new MockServerLogger(), new Configuration()).materialise(fromDisk, request().withPath("/p1")).getRawBytes();
        assertThat(served, is(Files.readAllBytes(page)));
        assertThat(budgetWarnings(result), hasSize(1));
    }

    @Test
    public void countsTheTranslatedTemplateNotJustTheFileAgainstTheBudget() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "segments.txt").toPath(), "{{request.path.0}}".repeat(50));
        String longSegment = "s".repeat(2_000);
        String stub = """
            { "request": { "urlPath": "/%s" },
              "response": { "status": 200, "bodyFileName": "segments.txt", "transformers": [ "response-template" ] } }
            """.formatted(longSegment);

        ImportResult result = new WireMockImporter(10_000).importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(budgetWarnings(result), hasSize(1));

        ImportResult roomy = new WireMockImporter(1_000_000).importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());
        assertThat(roomy.getExpectations().get(0).getHttpResponseTemplate().getTemplate(), containsString(longSegment.repeat(50)));
    }

    @Test
    public void servesAnInlineBodyAsWrittenWhenItsTranslationOutgrowsTheBudget() {
        String body = "{{request.path.0}}".repeat(50);
        String stub = """
            { "request": { "urlPath": "/%s" },
              "response": { "status": 200, "body": "%s", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(2_000), body);

        ImportResult result = new WireMockImporter(10_000).importExpectations(stub);

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(nullValue()));
        assertThat(result.getExpectations().get(0).getHttpResponse().getBodyAsString(), is(body));
        assertThat(growthWarnings(result), hasSize(1));
        assertThat(new WireMockImporter(1_000_000).importExpectations(stub).getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
    }

    @Test
    public void servesAHeaderAsWrittenWhenItsTranslationOutgrowsTheBudget() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "page.txt").toPath(), "hello {{request.query.name}}");
        String header = "{{request.path.0}}".repeat(50);
        String stub = """
            { "request": { "urlPath": "/%s" },
              "response": { "status": 200, "headers": { "X-Echo": "%s" }, "bodyFileName": "page.txt", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(2_000), header);

        ImportResult result = new WireMockImporter(10_000).importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(nullValue()));
        assertThat(result.getExpectations().get(0).getHttpResponse().getFirstHeader("X-Echo"), is(header));
        assertThat(growthWarnings(result), hasSize(1));
    }

    @Test
    public void inlineTemplatesShareTheBudgetAcrossStubs() {
        String stub = """
            { "request": { "urlPath": "/%s" }, "response": { "status": 200, "body": "{{request.path.0}}", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(4_000));
        String stubs = "[" + stub + "," + stub + "," + stub + "]";

        ImportResult result = new WireMockImporter(10_000).importExpectations(stubs);

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        assertThat(result.getExpectations().get(1).getHttpResponseTemplate(), is(notNullValue()));
        assertThat(result.getExpectations().get(2).getHttpResponseTemplate(), is(nullValue()));
        assertThat(growthWarnings(result), hasSize(1));
    }

    @Test
    public void refusesEveryStubThatNamesAFileAlreadyRefused() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "page.txt").toPath(), "x".repeat(5_984) + "{{request.path}}");
        Files.writeString(new File(files, "over.txt").toPath(), "x".repeat(20_000) + "{{request.path}}");
        Files.writeString(new File(files, "plain.txt").toPath(), "no references");
        StringBuilder stubs = new StringBuilder("[");
        for (String name : new String[]{"page.txt", "over.txt", "plain.txt"}) {
            for (int i = 0; i < 3; i++) {
                stubs.append(stubs.length() == 1 ? "" : ",")
                    .append("{ \"request\": { \"urlPath\": \"/").append(name).append(i).append("\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"")
                    .append(name).append("\", \"transformers\": [ \"response-template\" ] } }");
            }
        }

        ImportResult result = new WireMockImporter(10_000).importExpectations(stubs.append("]").toString(), ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        for (int i = 1; i < 9; i++) {
            assertThat("stub " + i + " is served from disk", result.getExpectations().get(i).getHttpResponse().getBody(), instanceOf(FileBody.class));
        }
        assertThat(budgetWarnings(result), hasSize(2));
        assertThat(result.getWarnings().stream().filter(warning -> warning.getDetail().contains("larger than the 10000-byte")).count(), is(3L));
    }

    @Test
    public void aFileRefusedForOneStubsLongPathIsStillInlinedForAShortPath() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "segment.txt").toPath(), "{{request.path.0}}".repeat(10));
        String stubs = """
            [ { "request": { "urlPath": "/%s" }, "response": { "status": 200, "bodyFileName": "segment.txt", "transformers": [ "response-template" ] } },
              { "request": { "urlPath": "/short" }, "response": { "status": 200, "bodyFileName": "segment.txt", "transformers": [ "response-template" ] } } ]
            """.formatted("s".repeat(2_000));

        ImportResult result = new WireMockImporter(10_000).importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(result.getExpectations().get(1).getHttpResponseTemplate().getTemplate(), containsString("short".repeat(10)));
        assertThat(budgetWarnings(result), hasSize(1));
    }

    @Test
    public void aFileTheCacheCannotHoldIsReadOnceWhenItIsRefused() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        // inlined for 5,000 characters, but its 20 segment numbers take more of the file cache than that
        StringBuilder references = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            references.append("{{request.path.").append(i).append("}}");
        }
        Files.writeString(new File(files, "cheap.txt").toPath(), "x".repeat(5_000 - references.length()) + references);
        // its text fits what is left, but quotes double its JSON length, and the cache has no room for it
        Files.writeString(new File(files, "quotes.txt").toPath(), "\"".repeat(3_984) + "{{request.path}}");
        Map<String, Integer> reads = new HashMap<>();

        ImportResult result = countingImporter(10_000, reads).importExpectations(
            "[" + stub("/" + String.join("/", java.util.Collections.nCopies(21, "p")), "cheap.txt") + "," + stub("/q0", "quotes.txt") + "," + stub("/q1", "quotes.txt") + "," + stub("/q2", "quotes.txt") + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        for (int i = 1; i < 4; i++) {
            assertThat(result.getExpectations().get(i).getHttpResponse().getBody(), instanceOf(FileBody.class));
        }
        assertThat(budgetWarnings(result), hasSize(3));
        assertThat(reads.get("quotes.txt"), is(1));
    }

    @Test
    public void aFileReadWhileTheCacheIsFullOfAnUnchargedFileIsReadOnce() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        // cached but not charged: its first stub's long path makes it too large
        Files.writeString(new File(files, "segments.txt").toPath(), "{{request.path.0}}".repeat(300));
        Files.writeString(new File(files, "quotes.txt").toPath(), "\"".repeat(5_084) + "{{request.path}}");
        Map<String, Integer> reads = new HashMap<>();

        ImportResult result = countingImporter(10_000, reads).importExpectations(
            "[" + stub("/" + "s".repeat(100), "segments.txt") + "," + stub("/q0", "quotes.txt") + "," + stub("/q1", "quotes.txt") + "," + stub("/q2", "quotes.txt") + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        for (int i = 0; i < 4; i++) {
            assertThat(result.getExpectations().get(i).getHttpResponse().getBody(), instanceOf(FileBody.class));
        }
        assertThat(budgetWarnings(result), hasSize(4));
        assertThat(reads.get("segments.txt"), is(1));
        assertThat(reads.get("quotes.txt"), is(1));
    }

    @Test
    public void chargesTheFileCacheForEachSegmentNumberAFileReferences() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        // 6,000 characters and 60 segment numbers: too big for a 10,000-character cache at 96 a number, not at 32
        StringBuilder references = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            references.append("{{request.path.").append(i).append("}}");
        }
        Files.writeString(new File(files, "segments.txt").toPath(), "x".repeat(6_000 - references.length()) + references);
        String longPath = "/" + String.join("/", java.util.Collections.nCopies(60, "s".repeat(200)));
        String shortPath = "/" + String.join("/", java.util.Collections.nCopies(60, "a"));

        ImportResult result = new WireMockImporter(10_000).importExpectations(
            "[" + stub(longPath, "segments.txt") + "," + stub(shortPath, "segments.txt") + "]", ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), instanceOf(FileBody.class));
        // not cached, so the first refusal holds for the short path too
        assertThat(result.getExpectations().get(1).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(budgetWarnings(result), hasSize(2));
    }

    private static WireMockImporter countingImporter(long budget, Map<String, Integer> reads) {
        return new WireMockImporter(budget) {
            @Override
            InputStream openBodyFile(Path file) throws IOException {
                reads.merge(file.getFileName().toString(), 1, Integer::sum);
                return super.openBodyFile(file);
            }
        };
    }

    private static String stub(String path, String bodyFileName) {
        return "{ \"request\": { \"urlPath\": \"" + path + "\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"" + bodyFileName
            + "\", \"transformers\": [ \"response-template\" ] } }";
    }

    @Test
    public void aNormalImportIsTheSameAsWithAnUnlimitedBudget() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "greeting.txt").toPath(), "hello {{request.query.name}}");
        Files.writeString(new File(files, "plain.json").toPath(), "{\"plain\":true}");
        String stubs = """
            [ { "request": { "urlPath": "/a" }, "response": { "status": 200, "bodyFileName": "greeting.txt", "transformers": [ "response-template" ] } },
              { "request": { "urlPath": "/b" }, "response": { "status": 200, "bodyFileName": "greeting.txt", "transformers": [ "response-template" ] } },
              { "request": { "urlPath": "/c" }, "response": { "status": 200, "bodyFileName": "plain.json" } } ]
            """;

        ImportResult withDefaults = new WireMockImporter().importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());
        ImportResult unlimited = new WireMockImporter(Long.MAX_VALUE / 2).importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(withDefaults.getExpectations(), is(unlimited.getExpectations()));
        assertThat(withDefaults.getWarnings().toString(), is(unlimited.getWarnings().toString()));
        assertThat(budgetWarnings(withDefaults), is(empty()));
        assertThat(withDefaults.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        assertThat(withDefaults.getExpectations().get(1).getHttpResponseTemplate(), is(notNullValue()));
    }

    @Test
    public void refusesToInlineAFileLargerThanTheLimit() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "fits.txt").toPath(), "x".repeat(84) + "{{request.path}}");
        Files.writeString(new File(files, "over.txt").toPath(), "x".repeat(85) + "{{request.path}}");
        String stubs = """
            [ { "request": { "urlPath": "/fits" }, "response": { "status": 200, "bodyFileName": "fits.txt", "transformers": [ "response-template" ] } },
              { "request": { "urlPath": "/over" }, "response": { "status": 200, "bodyFileName": "over.txt", "transformers": [ "response-template" ] } } ]
            """;

        ImportResult fits = new WireMockImporter(100).importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(fits.getExpectations().get(0).getHttpResponseTemplate(), is(notNullValue()));
        assertThat(fits.getExpectations().get(1).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(fits.getWarnings(), hasSize(2));
        assertThat(fits.getWarnings().get(1).getItem(), is("stub[1]"));
        assertThat(fits.getWarnings().get(1).getDetail(), containsString("larger than the 100-byte maxRequestBodySize limit"));
    }

    @Test
    public void warnsOnABodyFileNameThatIsNotAValidPathAndImportsTheRest() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String stubs = """
            [ { "request": { "urlPath": "/nul" }, "response": { "status": 200, "bodyFileName": "a\\u0000b.txt" } },
              { "request": { "urlPath": "/ok" }, "response": { "status": 200, "body": "ok" } } ]
            """;

        ImportResult result = new WireMockImporter().importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations(), hasSize(2));
        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), is(nullValue()));
        assertThat(result.getExpectations().get(1).getHttpResponse().getBodyAsString(), is("ok"));
        assertThat(result.getWarnings(), hasSize(1));
        assertThat(result.getWarnings().get(0).getItem(), is("stub[0]"));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("not a valid file name"));
    }

    static String stubsNaming(String bodyFileName, int count) {
        StringBuilder stubs = new StringBuilder("{ \"mappings\": [");
        for (int i = 0; i < count; i++) {
            stubs.append(i == 0 ? "" : ",")
                .append("{ \"request\": { \"urlPath\": \"/p").append(i).append("\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"")
                .append(bodyFileName).append("\", \"transformers\": [ \"response-template\" ] } }");
        }
        return stubs.append("] }").toString();
    }

    private static List<String> growthWarnings(ImportResult result) {
        return result.getWarnings().stream()
            .map(ImportWarning::getDetail)
            .filter(detail -> detail.contains("translate to more text"))
            .collect(Collectors.toList());
    }

    private static List<String> budgetWarnings(ImportResult result) {
        return result.getWarnings().stream()
            .map(ImportWarning::getDetail)
            .filter(detail -> detail.contains("would take this import past"))
            .collect(Collectors.toList());
    }
}
