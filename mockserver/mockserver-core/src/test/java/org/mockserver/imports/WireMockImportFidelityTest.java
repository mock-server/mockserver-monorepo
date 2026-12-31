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
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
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
    public void aTemplatedBodyFileOverTheLimitByItselfSaysSoAndDoesNotAdviseSmallerBatches() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}";
        String name = "line\nbreak.txt";
        Files.writeString(new File(files, name).toPath(), template);
        long templateSize = WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE);

        ImportResult result = new WireMockImporter(templateSize - 1).importExpectations(templatedFileStub("line\\nbreak.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponse().getBody(), instanceOf(FileBody.class));
        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("bodyFileName 'line\\nbreak.txt'"));
        assertThat(detail, not(containsString(name)));
        assertThat(detail, containsString("the " + (templateSize - 1) + "-character limit (maxRequestBodySize)"));
        assertThat(detail, containsString("is " + templateSize + " characters by itself"));
        assertThat(detail, containsString("raise maxRequestBodySize to at least " + templateSize));
        assertThat(detail, containsString("importing the stubs in smaller batches does not help"));
        assertThat(detail, not(containsString("or import the stubs in smaller batches")));
        assertThat(detail, not(containsString("hello")));
    }

    @Test
    public void aTemplatedBodyFileThatFitsTheLimitButNotWhatIsLeftAdvisesSmallerBatches() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}";
        Files.writeString(new File(files, "greeting.txt").toPath(), template);
        long templateSize = WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE);
        String stub = templatedFileStub("greeting.txt");

        ImportResult result = new WireMockImporter(templateSize * 3 / 2).importExpectations("[" + stub + "," + stub + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), notNullValue());
        assertThat(result.getExpectations().get(1).getHttpResponse().getBody(), instanceOf(FileBody.class));
        List<ImportWarning> bodyFileWarnings = result.getWarnings().stream()
            .filter(warning -> warning.getConstruct().equals("response.bodyFileName")).collect(Collectors.toList());
        assertThat(bodyFileWarnings, hasSize(1));
        String detail = bodyFileWarnings.get(0).getDetail();
        assertThat(bodyFileWarnings.get(0).getItem(), is("stub[1]"));
        assertThat(detail, containsString("raise maxRequestBodySize or import the stubs in smaller batches"));
        assertThat(detail, not(containsString("by itself")));
    }

    @Test
    public void aStubNamingAFileAlreadyRefusedAsTooLargeByItselfSaysSoToo() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        // quotes double the template's length, and a segment number makes the file too big for the import's file cache
        String template = "\"".repeat(150) + "{{request.path.0}}";
        Files.writeString(new File(files, "quotes.txt").toPath(), template);
        String stub = templatedFileStub("quotes.txt");

        ImportResult result = new WireMockImporter(200).importExpectations("[" + stub + "," + stub + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(2));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("is " + WireMockTemplateTranslator.mustacheJsonLength(template,
            new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE) + " characters by itself"));
        assertThat(result.getWarnings().get(1).getDetail(), containsString("is at least 300 characters by itself"));
        assertThat(result.getWarnings().get(1).getDetail(), not(containsString("or import the stubs in smaller batches")));
    }

    @Test
    public void anInlineTemplateThatOutgrowsTheLimitByItselfDoesNotAdviseSmallerBatches() {
        String stub = """
            { "request": { "urlPath": "/%s" }, "response": { "status": 200, "body": "%s", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(2_000), "{{request.path.0}}".repeat(10));

        ImportResult result = new WireMockImporter(10_000).importExpectations(stub);

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), nullValue());
        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("this stub's response template alone takes more than the 10000-character limit (maxRequestBodySize)"));
        assertThat(detail, containsString("importing the stubs in smaller batches does not help"));
        assertThat(detail, not(containsString("or import the stubs in smaller batches")));
    }

    @Test
    public void inlineTemplatesThatOutgrowTheLimitTogetherAdviseSmallerBatches() {
        String stub = """
            { "request": { "urlPath": "/%s" }, "response": { "status": 200, "body": "{{request.path.0}}", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(4_000));

        ImportResult result = new WireMockImporter(10_000).importExpectations("[" + stub + "," + stub + "," + stub + "]");

        assertThat(result.getExpectations().get(2).getHttpResponseTemplate(), nullValue());
        assertThat(result.getWarnings(), hasSize(1));
        assertThat(result.getWarnings().get(0).getItem(), is("stub[2]"));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("raise maxRequestBodySize or import the stubs in smaller batches"));
        assertThat(result.getWarnings().get(0).getDetail(), not(containsString("alone")));
    }

    @Test
    public void aStubWhoseFileAndHeaderTogetherOutgrowTheLimitDoesNotAdviseSmallerBatches() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "page.txt").toPath(), "x".repeat(6_000) + "{{request.path}}");
        String stub = """
            { "request": { "urlPath": "/%s" },
              "response": { "status": 200, "headers": { "X-Echo": "%s" }, "bodyFileName": "page.txt", "transformers": [ "response-template" ] } }
            """.formatted("s".repeat(500), "{{request.path.0}}".repeat(10));

        ImportResult result = new WireMockImporter(10_000).importExpectations(stub, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), nullValue());
        assertThat(result.getWarnings(), hasSize(1));
        assertThat(result.getWarnings().get(0).getDetail(), containsString("this stub's response template alone takes more than"));
        assertThat(result.getWarnings().get(0).getDetail(), not(containsString("or import the stubs in smaller batches")));
    }

    @Test
    public void aStubOverTheLimitByItselfAfterOthersSpentPartOfItDoesNotAdviseSmallerBatches() {
        String first = "{ \"request\": { \"urlPath\": \"/" + "s".repeat(4_000) + "\" }, \"response\": { \"status\": 200, \"body\": \"{{request.path.0}}\", \"transformers\": [ \"response-template\" ] } }";
        String second = "{ \"request\": { \"urlPath\": \"/" + "t".repeat(2_000) + "\" }, \"response\": { \"status\": 200, \"body\": \"" + "{{request.path.0}}".repeat(10) + "\", \"transformers\": [ \"response-template\" ] } }";

        ImportResult result = new WireMockImporter(10_000).importExpectations("[" + first + "," + second + "]");

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), notNullValue());
        assertThat(result.getExpectations().get(1).getHttpResponseTemplate(), nullValue());
        String detail = result.getWarnings().get(result.getWarnings().size() - 1).getDetail();
        assertThat(detail, containsString("this stub's response template alone takes more than the 10000-character limit"));
        assertThat(detail, not(containsString("or import the stubs in smaller batches")));
    }

    @Test
    public void aRefusedFilesLeastTemplateHoldsForALaterStubWithoutAPathTemplate() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "\"".repeat(200) + "{{request.path.id}}".repeat(30) + "{{request.path.0}}{{request.path.1}}{{request.path.2}}";
        Files.writeString(new File(files, "f.txt").toPath(), template);
        String first = "{ \"request\": { \"urlPathTemplate\": \"/x/{id}\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"f.txt\", \"transformers\": [ \"response-template\" ] } }";
        String second = "{ \"request\": { \"urlPath\": \"/a/b/c\" }, \"response\": { \"status\": 200, \"bodyFileName\": \"f.txt\", \"transformers\": [ \"response-template\" ] } }";

        ImportResult result = new WireMockImporter(1_000).importExpectations("[" + first + "," + second + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        // the second stub's own template fits the limit, so the warning must not say the file is over it by itself
        assertThat(WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/a/b/c", false), Long.MAX_VALUE), lessThanOrEqualTo(1_000L));
        String secondDetail = result.getWarnings().stream()
            .filter(warning -> warning.getItem().equals("stub[1]") && warning.getConstruct().equals("response.bodyFileName"))
            .findFirst().orElseThrow().getDetail();
        assertThat(secondDetail, not(containsString("by itself")));
    }

    @Test
    public void aTemplatedBodyFileOverTheByteLimitHasControlCharactersInItsNameEscaped() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}!";
        Files.writeString(new File(files, "line\nbreak.txt").toPath(), template);

        ImportResult result = new WireMockImporter(template.length() - 1).importExpectations(templatedFileStub("line\\nbreak.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("larger than the " + (template.length() - 1) + "-byte maxRequestBodySize limit"));
        assertThat(detail, containsString("bodyFileName 'line\\nbreak.txt'"));
        assertThat(detail, not(containsString("line\nbreak.txt")));
    }

    @Test
    public void aBodyFileNameThatIsNotFoundHasControlCharactersInItsNameEscaped() throws Exception {
        File files = temporaryFolder.newFolder("__files");

        ImportResult result = new WireMockImporter().importExpectations(templatedFileStub("missing\\r\\n.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("bodyFileName 'missing\\r\\n.txt' was not found"));
        assertThat(detail, not(containsString("missing\r\n.txt")));
    }

    @Test
    public void aBodyFileThatFitsTheLimitIsJudgedWithoutTheStubsTemplatedHeaders() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        Files.writeString(new File(files, "page.txt").toPath(), "x".repeat(6_000) + "{{request.path}}");
        String first = "{ \"request\": { \"urlPath\": \"/" + "s".repeat(5_000) + "\" }, \"response\": { \"status\": 200, \"body\": \"{{request.path.0}}\", \"transformers\": [ \"response-template\" ] } }";
        String second = "{ \"request\": { \"urlPath\": \"/" + "s".repeat(500) + "\" }, \"response\": { \"status\": 200, \"headers\": { \"X-Echo\": \"" + "{{request.path.0}}".repeat(10)
            + "\" }, \"bodyFileName\": \"page.txt\", \"transformers\": [ \"response-template\" ] } }";

        ImportResult both = new WireMockImporter(10_000).importExpectations("[" + first + "," + second + "]", ImportRedaction.Options.enabled(), files.getAbsolutePath());
        ImportResult alone = new WireMockImporter(10_000).importExpectations(second, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        // the file fits the limit by itself, so its warning advises smaller batches even though the file and header together do not fit
        String bodyFileDetail = both.getWarnings().stream()
            .filter(warning -> warning.getItem().equals("stub[1]") && warning.getConstruct().equals("response.bodyFileName"))
            .findFirst().orElseThrow().getDetail();
        assertThat(bodyFileDetail, containsString("or import the stubs in smaller batches"));
        assertThat(bodyFileDetail, not(containsString("by itself")));
        // imported on its own, the stub is refused as too large by itself
        assertThat(alone.getExpectations().get(0).getHttpResponseTemplate(), nullValue());
        assertThat(alone.getWarnings().stream().map(ImportWarning::getDetail).collect(Collectors.toList()),
            hasItem(containsString("this stub's response template alone takes more than the 10000-character limit")));
    }

    @Test
    public void aBodyFileWhoseTemplateIsExactlyTheLimitAdvisesSmallerBatchesOnceSomeOfItIsSpent() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        String template = "hello {{request.query.name}}";
        Files.writeString(new File(files, "greeting.txt").toPath(), template);
        long templateSize = WireMockTemplateTranslator.mustacheJsonLength(template, new WireMockTemplateTranslator.PathContext("/greet", false), Long.MAX_VALUE);
        // a path segment longer than the reference to it, so this stub spends part of the limit
        String first = "{ \"request\": { \"urlPath\": \"/" + "s".repeat(30) + "\" }, \"response\": { \"status\": 200, \"body\": \"{{request.path.0}}\", \"transformers\": [ \"response-template\" ] } }";

        ImportResult result = new WireMockImporter(templateSize).importExpectations("[" + first + "," + templatedFileStub("greeting.txt") + "]",
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations().get(0).getHttpResponseTemplate(), notNullValue());
        assertThat(result.getExpectations().get(1).getHttpResponse().getBody(), instanceOf(FileBody.class));
        String detail = result.getWarnings().stream()
            .filter(warning -> warning.getItem().equals("stub[1]") && warning.getConstruct().equals("response.bodyFileName"))
            .findFirst().orElseThrow().getDetail();
        assertThat(detail, containsString("raise maxRequestBodySize or import the stubs in smaller batches"));
        assertThat(detail, not(containsString("by itself")));
    }

    @Test
    public void aBodyFileNameThatResolvesOutsideTheFilesDirectoryHasControlCharactersInItsNameEscaped() throws Exception {
        File files = temporaryFolder.newFolder("__files");

        ImportResult result = new WireMockImporter().importExpectations(templatedFileStub("../out\\n.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("bodyFileName '../out\\n.txt' resolves outside the files directory"));
        assertThat(detail, not(containsString("out\n.txt")));
    }

    @Test
    public void aSymbolicLinkThatLeadsOutOfTheFilesDirectoryHasControlCharactersInItsNameEscaped() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        File outside = temporaryFolder.newFile("outside.txt");
        Files.writeString(outside.toPath(), "kept outside");
        Files.createSymbolicLink(new File(files, "line\nlink.txt").toPath(), outside.toPath());

        ImportResult result = new WireMockImporter().importExpectations(templatedFileStub("line\\nlink.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("bodyFileName 'line\\nlink.txt' resolves outside the files directory"));
        assertThat(detail, not(containsString("line\nlink.txt")));
    }

    @Test
    public void aBodyFileNameWithNoFilesDirectoryHasControlCharactersInItsNameEscaped() {
        ImportResult result = new WireMockImporter().importExpectations(templatedFileStub("line\\nbreak.txt"));

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("bodyFileName 'line\\nbreak.txt' is not resolved because no files directory was given"));
        assertThat(detail, not(containsString("line\nbreak.txt")));
    }

    @Test
    public void aFilesDirectoryNameInANotFoundWarningHasControlCharactersEscaped() throws Exception {
        File files = temporaryFolder.newFolder("files\nroot");

        ImportResult result = new WireMockImporter().importExpectations(templatedFileStub("missing.txt"),
            ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, containsString("files\\nroot"));
        assertThat(detail, not(containsString("files\nroot")));
    }

    @Test
    public void theReasonAFileSystemRejectsABodyFileNameForHasControlCharactersEscaped() throws Exception {
        File files = temporaryFolder.newFolder("__files");
        // the reason a Windows file system gives quotes the rejected character
        String reason = "Illegal char <\n> at index 4: " + (char) 0x1b + "[31mC:\\files\\line\r";
        WireMockImporter importer = new WireMockImporter() {
            @Override
            Path resolveInFilesDirectory(Path filesRoot, String bodyFileName) {
                throw new InvalidPathException(bodyFileName, reason);
            }
        };
        String stubs = "[ " + templatedFileStub("line\\nbreak.txt") + ", { \"request\": { \"urlPath\": \"/ok\" }, \"response\": { \"status\": 200, \"body\": \"ok\" } } ]";

        ImportResult result = importer.importExpectations(stubs, ImportRedaction.Options.enabled(), files.getAbsolutePath());

        assertThat(result.getExpectations(), hasSize(2));
        assertThat(result.getExpectations().get(1).getHttpResponse().getBodyAsString(), is("ok"));
        assertThat(result.getWarnings(), hasSize(1));
        String detail = result.getWarnings().get(0).getDetail();
        assertThat(detail, is("bodyFileName is not a valid file name (Illegal char <\\n> at index 4: \\u001b[31mC:\\files\\line\\r) — response body omitted"));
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
