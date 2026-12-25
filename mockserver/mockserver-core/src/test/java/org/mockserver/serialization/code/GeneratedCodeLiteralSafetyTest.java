package org.mockserver.serialization.code;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import io.netty.handler.codec.http.cookie.ClientCookieEncoder;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mappers.MockServerHttpRequestToFullHttpRequest;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.NottableString;
import org.mockserver.model.StringBody;
import org.mockserver.serialization.ExpectationExportSerializer;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.curl.HttpRequestToCurlSerializer;
import org.mockserver.serialization.java.ExpectationToJavaSerializer;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.junit.Assume.assumeTrue;
import static org.mockserver.model.Cookie.cookie;
import static org.mockserver.model.HttpForward.forward;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonBody.json;
import static org.mockserver.model.OpenAPIDefinition.openAPI;

/**
 * Generated code quotes every value as a literal: each value in an expectation or recorded request comes back
 * unchanged when the generated code is parsed by the target language, whatever characters it holds, and no part
 * of a value is evaluated. Each generator's output is run through its language's own parser or interpreter where
 * that toolchain is on the PATH, against a stub client that prints each expectation it is given.
 */
@RunWith(Parameterized.class)
public class GeneratedCodeLiteralSafetyTest {

    static final List<String> VALUES = Arrays.asList(
        "double \" quote",
        "single ' quote",
        "back\\slash and trailing backslash \\",
        "escapes \\n \\t \\u0041 \\\" \\'",
        "new\nline and carriage\r\nreturn and tab\t",
        "dollar $HOME ${HOME} $(true) $1",
        "backtick ` and `true`",
        "hash #{0} #@x #$y",
        "triple \"\"\" quote and ''' quote",
        "raw \"# and \"## and \"### end",
        "line\nJSON\nend",
        "line\n  JSON);\nend",
        "unicode \u00e9 \u4e2d\u6587 \ud83d\ude00",
        "separators \u2028 \u2029 and mark \ufeff",
        "controls \u0001 \u001f \u007f \u0085",
        "percent %s %n %d %41 %2f and braces {$x} {0}",
        "php <?php ?> and script </script>",
        "@at-sign start",
        "-dash start",
        "__proto__",
        "brace\n}\nend",
        "glob [1-3] and {a,b}",
        "direction \u202a \u202e \u2066 \u2069 end",
        "''' leading triple quote",
        "  ''' indented triple quote",
        "@note(",
        "~tilde start",
        "\"quote start",
        "{{variable}}",
        "@contentType(text) value",
        "[",
        " surrounding space ",
        "PROPFIND"
    );

    static final List<String> FIELDS = Arrays.asList(
        "path", "method", "host", "headerName", "headerValue", "queryName", "queryValue",
        "cookieName", "cookieValue", "body", "jsonBody", "socketAddressHost",
        "responseHeader", "responseBody", "forwardHost", "openApiSpec", "openApiOperation"
    );

    private static final List<String> REQUEST_ONLY_FIELDS = Arrays.asList(
        "path", "method", "host", "headerName", "headerValue", "queryName", "queryValue",
        "cookieName", "cookieValue", "body"
    );

    private static final List<String> POSTMAN_FIELDS = Arrays.asList(
        "path", "method", "headerName", "headerValue", "queryName", "queryValue", "cookieName", "cookieValue", "body",
        "responseHeader", "responseBody", "reasonPhrase", "responseContentType"
    );

    private static final List<String> BRUNO_FIELDS = Arrays.asList(
        "path", "method", "host", "headerName", "headerValue", "queryName", "queryValue",
        "cookieName", "cookieValue", "body", "jsonBody", "responseBody"
    );

    private static final ObjectMapper STRICT_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern GO_MODULE = Pattern.compile("\"(github\\.com/mock-server/mockserver-monorepo/mockserver-client-go/v([0-9]+))\"");

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> generators() {
        return Arrays.asList(new Object[][]{
            {"JAVA"}, {"JAVASCRIPT"}, {"PYTHON"}, {"GO"}, {"CSHARP"}, {"RUBY"}, {"RUST"}, {"PHP"}, {"CURL"}, {"BRUNO"}, {"BRUNO_LANG"}, {"POSTMAN"}
        });
    }

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final String generator;
    private final ExpectationSerializer expectationSerializer = new ExpectationSerializer(new MockServerLogger(), true);

    public GeneratedCodeLiteralSafetyTest(String generator) {
        this.generator = generator;
    }

    @Test
    public void shouldQuoteEveryValueAsALiteral() throws Exception {
        List<Case> cases = cases("CURL".equals(generator) ? REQUEST_ONLY_FIELDS : generator.startsWith("BRUNO") ? BRUNO_FIELDS : "POSTMAN".equals(generator) ? POSTMAN_FIELDS : FIELDS);
        switch (generator) {
            case "JAVA":
                assertJavaLiterals(cases);
                break;
            case "CURL":
                assertCurlArguments(cases);
                break;
            case "BRUNO":
                assertBrunoRequests(cases, false);
                break;
            case "BRUNO_LANG":
                assertBrunoRequests(cases, true);
                break;
            case "POSTMAN":
                assertPostmanRequests(cases);
                break;
            default:
                assertEmbeddedJson(cases);
        }
    }

    static List<Case> cases(List<String> fields) {
        List<Case> cases = new ArrayList<>();
        for (String field : fields) {
            for (String value : VALUES) {
                cases.add(new Case(field, value));
            }
        }
        return cases;
    }

    static final class Case {
        private final String field;
        private final String value;

        private Case(String field, String value) {
            this.field = field;
            this.value = value;
        }

        HttpRequest request() {
            HttpRequest request = HttpRequest.request("/p").withMethod("POST");
            if (!"host".equals(field)) {
                request.withHeader("Host", "localhost:1080");
            }
            switch (field) {
                case "path":
                    return request.withPath("/p/" + value);
                case "method":
                    return request.withMethod(value);
                case "host":
                    return request.withHeader("Host", value);
                case "headerName":
                    // a later header closes any bracket the name opens
                    return request.withHeader(value, "v").withHeader("x-after", "a ) b");
                case "headerValue":
                    return request.withHeader("x-h", value);
                case "queryName":
                    return request.withQueryStringParameter(value, "v");
                case "queryValue":
                    return request.withQueryStringParameter("q", value);
                case "cookieName":
                    return request.withCookie(cookie(value, "v"));
                case "cookieValue":
                    return request.withCookie(cookie("c", value));
                case "body":
                    return request.withBody(value);
                case "jsonBody":
                    return request.withBody(json(jsonBodyValue()));
                case "socketAddressHost":
                    return request.withSocketAddress(value, 80);
                default:
                    return request;
            }
        }

        String jsonBodyValue() {
            return "0\n" + value;
        }

        Expectation expectation() {
            Expectation expectation;
            if ("openApiSpec".equals(field)) {
                // a leading { or [ would make the spec be read as an inline document
                expectation = new Expectation(openAPI(javaLiteral(), "op"));
            } else if ("openApiOperation".equals(field)) {
                expectation = new Expectation(openAPI("spec.yaml", value));
            } else {
                expectation = new Expectation(request());
            }
            switch (field) {
                case "responseHeader":
                    return expectation.thenRespond(response("ok").withHeader("x-r", value));
                case "responseBody":
                    return expectation.thenRespond(response(value));
                case "reasonPhrase":
                    return expectation.thenRespond(response("ok").withReasonPhrase(value));
                case "responseContentType":
                    return expectation.thenRespond(response().withBody(new StringBody("ok", new MediaType("text", value))));
                case "forwardHost":
                    return expectation.thenForward(forward().withHost(value).withPort(80));
                default:
                    return expectation.thenRespond(response("ok"));
            }
        }

        /**
         * The string the Java generator must write as one literal for this case.
         */
        String javaLiteral() {
            switch (field) {
                case "path":
                    return "/p/" + value;
                case "jsonBody":
                    return jsonBodyValue();
                case "openApiSpec":
                    return "spec " + value;
                default:
                    return value;
            }
        }

        @Override
        public String toString() {
            return field + " " + STRICT_JSON.valueToTree(value);
        }
    }

    // ---- Java: every value is one string literal in the parsed source

    private void assertJavaLiterals(List<Case> cases) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assumeTrue("no Java compiler", compiler != null);
        ExpectationToJavaSerializer javaSerializer = new ExpectationToJavaSerializer();
        List<JavaFileObject> sources = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            String code = javaSerializer.serialize(List.of(cases.get(i).expectation()));
            String source = "class Generated" + i + " {\n    void generated() {\n" + code + "\n    }\n}\n";
            sources.add(new SimpleJavaFileObject(URI.create("string:///Generated" + i + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source;
                }
            });
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavacTask task = (JavacTask) compiler.getTask(null, null, diagnostics, List.of("-proc:none"), null, sources);
        List<String> errors = new ArrayList<>();
        List<List<String>> literals = new ArrayList<>();
        for (CompilationUnitTree unit : task.parse()) {
            List<String> unitLiterals = new ArrayList<>();
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitLiteral(LiteralTree node, Void unused) {
                    if (node.getValue() instanceof String) {
                        unitLiterals.add((String) node.getValue());
                    }
                    return null;
                }
            }.scan(unit, null);
            literals.add(unitLiterals);
        }
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                errors.add(diagnostic.getSource().getName() + ": " + diagnostic.getMessage(null));
            }
        }
        assertThat(errors.toString(), errors, is(empty()));
        assertThat(literals.size(), is(cases.size()));
        for (int i = 0; i < cases.size(); i++) {
            assertThat(cases.get(i).toString(), literals.get(i), hasItem(cases.get(i).javaLiteral()));
        }
    }

    // ---- curl: the shell splits the command into exactly the intended arguments

    private void assertCurlArguments(List<Case> cases) throws Exception {
        Optional<String> sh = onPath("sh");
        assumeTrue("no sh on the PATH", sh.isPresent());
        HttpRequestToCurlSerializer curlSerializer = new HttpRequestToCurlSerializer(new MockServerLogger());
        for (Case testCase : cases) {
            HttpRequest request = testCase.request();
            String command = curlSerializer.toCurl(request);
            Path script = temporaryFolder.newFile().toPath();
            Files.write(script, ("curl() { printf '%s\\0' \"$@\"; }\n" + command + "\n").getBytes(StandardCharsets.UTF_8));
            run(List.of(sh.get(), "-n", script.toString()), script.getParent(), Map.of());
            String output = run(List.of(sh.get(), script.toString()), script.getParent(), Map.of());
            List<String> arguments = new ArrayList<>(Arrays.asList(output.split("\0", -1)));
            assertThat(testCase + " ends with a separator", arguments.remove(arguments.size() - 1), is(""));
            assertThat(testCase.toString(), arguments, is(expectedCurlArguments(request)));
            boolean omitsAHeader = request.getHeaderList().stream().anyMatch(header -> header.getName().getValue().startsWith("@"));
            assertThat(testCase + " notes an omitted header", command.endsWith(" # omitted 1 header(s) whose name starts with @, which curl reads as a file"), is(omitsAHeader));
        }
    }

    private static String percentEncodePath(String path) {
        StringBuilder encoded = new StringBuilder();
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            boolean keptEscape = b == '%' && i + 2 < bytes.length
                && Character.digit(bytes[i + 1], 16) >= 0 && Character.digit(bytes[i + 2], 16) >= 0;
            if (Character.isLetterOrDigit(b) && b < 0x80 || "/-._~!$&'()*+,;=:@".indexOf(b) >= 0 || keptEscape) {
                encoded.append((char) b);
            } else {
                encoded.append(String.format("%%%02X", b));
            }
        }
        return encoded.toString();
    }

    private static List<String> expectedCurlArguments(HttpRequest request) {
        List<String> arguments = new ArrayList<>();
        arguments.add("-v");
        String uri = new MockServerHttpRequestToFullHttpRequest(new MockServerLogger(), null).getURI(request, null);
        String path = request.getPath() != null ? request.getPath().getValue() : "";
        if (uri.startsWith(path)) {
            // the curl serializer percent-encodes the path, and sends the query as it is
            uri = percentEncodePath(path) + uri.substring(path.length());
        }
        String url = "http://" + request.getFirstHeader("Host") + (uri.startsWith("/") ? uri : "/" + uri);
        if (url.matches("(?s).*[\\[\\]{}].*")) {
            arguments.add("--globoff");
        }
        arguments.add(url);
        String method = request.getMethod().getValue();
        if (!method.equalsIgnoreCase("GET")) {
            arguments.add("-X");
            arguments.add(method);
        }
        for (Header header : request.getHeaderList()) {
            if (header.getName().getValue().startsWith("@")) {
                continue;
            }
            for (NottableString value : header.getValues()) {
                arguments.add("-H");
                arguments.add(header.getName().getValue() + ": " + value.getValue());
            }
        }
        List<io.netty.handler.codec.http.cookie.Cookie> cookies = new ArrayList<>();
        for (org.mockserver.model.Cookie cookie : request.getCookieList()) {
            cookies.add(new DefaultCookie(cookie.getName().getValue(), cookie.getValue().getValue()));
        }
        if (!cookies.isEmpty()) {
            arguments.add("-H");
            arguments.add("cookie: " + ClientCookieEncoder.LAX.encode(cookies));
        }
        String body = request.getBodyAsString();
        if (body != null && !body.isBlank()) {
            arguments.add(body.startsWith("@") ? "--data-raw" : "--data");
            arguments.add(body);
        }
        return arguments;
    }

    // ---- Bruno: each request file reads back, by Bruno's grammar, as the same request, with a note for
    // ---- each part that is left out or changed, and holds no variable reference Bruno would fill in

    private static final Set<String> BRUNO_STANDARD_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD", "CONNECT", "TRACE");
    private static final String BRUNO_PARSER = String.join("\n",
        "const lang = require(require('path').join(process.argv[2], '@usebruno', 'lang'));",
        "const fs = require('fs');",
        "for (const file of fs.readdirSync(process.argv[3]).sort()) {",
        "  const text = fs.readFileSync(require('path').join(process.argv[3], file), 'utf8');",
        "  let line;",
        "  try { line = { file, result: lang.bruToJsonV2(text) }; } catch (e) { line = { file, error: String(e.message) }; }",
        "  console.log(JSON.stringify(line));",
        "}",
        "");

    private void assertBrunoRequests(List<Case> cases, boolean withBrunosParser) throws Exception {
        ExpectationExportSerializer exporter = new ExpectationExportSerializer(new MockServerLogger());
        Path files = temporaryFolder.newFolder("bru").toPath();
        List<String> sources = new ArrayList<>();
        for (Case testCase : cases) {
            String file = null;
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(exporter.serializeAsBrunoCollection(List.of(testCase.expectation()))))) {
                for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (!entry.getName().equals("bruno.json") && !entry.getName().startsWith("environments/")) {
                        file = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }
            }
            assertThat(testCase + " has a request file", file != null, is(true));
            if (!withBrunosParser) {
                BrunoFileReader.Request read;
                try {
                    read = BrunoFileReader.read(file);
                } catch (AssertionError e) {
                    throw new AssertionError(testCase + " " + e.getMessage() + " in " + STRICT_JSON.valueToTree(file), e);
                }
                assertBrunoRequest(testCase, read);
            }
            Files.write(files.resolve(String.format("%05d.bru", sources.size())), file.getBytes(StandardCharsets.UTF_8));
            sources.add(file);
        }

        if (!withBrunosParser) {
            return;
        }
        // Bruno's own parser, where its package is installed: MOCKSERVER_BRUNO_LANG_MODULES names a node_modules
        // folder that holds @usebruno/lang
        String modules = System.getenv("MOCKSERVER_BRUNO_LANG_MODULES");
        Optional<String> node = onPath("node");
        assumeTrue("node and MOCKSERVER_BRUNO_LANG_MODULES are needed to run Bruno's own parser",
            node.isPresent() && modules != null && Files.isDirectory(Paths.get(modules, "@usebruno", "lang")));
        Path parser = temporaryFolder.newFile("parse-bru.js").toPath();
        Files.write(parser, BRUNO_PARSER.getBytes(StandardCharsets.UTF_8));
        String output = run(List.of(node.get(), parser.toString(), modules, files.toString()), parser.getParent(), Map.of());
        String[] lines = output.split("\n");
        assertThat("one parse per file", lines.length, is(cases.size()));
        for (int i = 0; i < lines.length; i++) {
            JsonNode parsed = STRICT_JSON.readTree(lines[i]);
            Case testCase = cases.get(i);
            assertThat(testCase + " parses " + parsed.path("error").asText(""), parsed.has("result"), is(true));
            assertBrunoRequest(testCase, brunoRequest(testCase, parsed.get("result")));
        }
    }

    /**
     * The request Bruno's own parser read.
     */
    private static BrunoFileReader.Request brunoRequest(Case testCase, JsonNode result) {
        BrunoFileReader.Request request = new BrunoFileReader.Request();
        result.fieldNames().forEachRemaining(request.blocks::add);
        assertThat(testCase + " parsed blocks " + request.blocks, Set.of("meta", "http", "headers", "body", "docs").containsAll(request.blocks), is(true));
        List<String> httpFields = new ArrayList<>();
        result.get("http").fieldNames().forEachRemaining(httpFields::add);
        assertThat(testCase + " parsed request fields " + httpFields, Set.of("method", "url", "body").containsAll(httpFields), is(true));
        for (String field : List.of("/meta/name", "/http/method", "/http/url")) {
            assertThat(testCase + " parsed " + field + " in " + result, result.at(field).isTextual(), is(true));
        }
        request.name = result.at("/meta/name").asText();
        request.method = result.at("/http/method").asText();
        request.url = result.at("/http/url").asText();
        for (JsonNode header : result.path("headers")) {
            assertThat(testCase + " parsed header " + header, header.path("name").isTextual() && header.path("value").isTextual(), is(true));
            assertThat(testCase + " header is enabled", header.path("enabled").asBoolean(), is(true));
            request.headers.add(new String[]{header.get("name").asText(), header.get("value").asText()});
        }
        if (result.has("body")) {
            assertThat(testCase + " one body", result.get("body").size(), is(1));
            request.body = result.get("body").elements().next().asText();
        }
        request.docs = result.has("docs") ? result.get("docs").asText() : null;
        return request;
    }

    private static void assertBrunoRequest(Case testCase, BrunoFileReader.Request read) {
        HttpRequest request = testCase.request();
        String docs = read.docs == null ? "" : read.docs;
        String method = request.getMethod().getValue();
        boolean standard = BRUNO_STANDARD_METHODS.contains(method);
        if (standard) {
            assertThat(testCase + " method", read.method, is(method.toLowerCase()));
        } else if (!read.method.equals(method)) {
            assertThat(testCase + " method", read.method, is("get"));
            assertThat(testCase + " notes the method", docs, containsString("Note: the method is written as GET"));
        }
        String writtenMethod = standard || read.method.equals(method) ? method : "GET";
        if (!read.name.equals(writtenMethod + " " + request.getPath().getValue())) {
            assertThat(testCase + " notes the name", docs, containsString("Note: the request name is written as"));
        }

        assertThat(testCase + " url", read.url.startsWith("{{baseUrl}}"), is(true));
        String target = read.url.substring("{{baseUrl}}".length());
        int query = target.indexOf('?');
        assertThat(testCase + " path", percentDecode(query < 0 ? target : target.substring(0, query)), is(decodeEscapes(request.getPath().getValue())));
        List<String> actualQuery = new ArrayList<>();
        if (query >= 0) {
            for (String pair : target.substring(query + 1).split("&", -1)) {
                int equals = pair.indexOf('=');
                actualQuery.add(percentDecode(pair.substring(0, equals)) + "=" + percentDecode(pair.substring(equals + 1)));
            }
        }
        assertThat(testCase + " query", actualQuery, is(expectedQuery(request)));

        List<String[]> expectedHeaders = expectedHeaderLines(request);
        int written = 0;
        for (int position = 1; position <= expectedHeaders.size(); position++) {
            String[] expected = expectedHeaders.get(position - 1);
            if (written < read.headers.size() && Arrays.equals(read.headers.get(written), expected)) {
                written++;
            } else {
                assertThat(testCase + " header " + position + " is written or noted", docs, containsString("Note: header " + position + " is left out"));
            }
        }
        assertThat(testCase + " no other header", written, is(read.headers.size()));
        for (String[] header : read.headers) {
            assertThat(testCase + " header holds no variable", (header[0] + header[1]).contains("{{"), is(false));
        }

        String body = request.getBodyAsText();
        if (body == null || body.isEmpty()) {
            assertThat(testCase + " no body", read.body == null, is(true));
        } else if (read.body == null) {
            assertThat(testCase + " notes the body", docs, containsString("Note: the request body is left out"));
        } else {
            assertThat(testCase + " body", read.body, is(String.join("\n", body.split("\r\n|\r|\n", -1))));
            assertThat(testCase + " body holds no variable", read.body.contains("{{"), is(false));
            if (body.contains("\r")) {
                assertThat(testCase + " notes the line breaks", docs, containsString("Note: Bruno reads each carriage return in the request body as a line break"));
            }
        }

        String responseBody = testCase.expectation().getHttpResponse().getBodyAsText();
        if (responseBody.contains("{{")) {
            assertThat(testCase + " notes the response body", docs, containsString("Note: the response body is left out"));
        } else if (!responseBody.contains("\n") && !responseBody.contains("\r")) {
            assertThat(testCase + " response body", docs + "\n", containsString("Body: " + responseBody + "\n"));
        } else {
            List<String> indented = new ArrayList<>();
            for (String line : responseBody.split("\r\n|\r|\n", -1)) {
                indented.add("  " + line);
            }
            assertThat(testCase + " response body", docs + "\n", containsString("Body:\n" + String.join("\n", indented) + "\n"));
        }
        assertThat(testCase + " docs hold no variable", docs.contains("{{"), is(false));
    }

    private static List<String> expectedQuery(HttpRequest request) {
        List<String> expected = new ArrayList<>();
        for (org.mockserver.model.Parameter parameter : request.getQueryStringParameterList()) {
            for (NottableString value : parameter.getValues()) {
                expected.add(parameter.getName().getValue() + "=" + value.getValue());
            }
        }
        return expected;
    }

    /**
     * Each value of each request header, then the cookies as one Cookie header.
     */
    private static List<String[]> expectedHeaderLines(HttpRequest request) {
        List<String[]> lines = new ArrayList<>();
        for (Header header : request.getHeaderList()) {
            for (NottableString value : header.getValues()) {
                lines.add(new String[]{header.getName().getValue(), value.getValue()});
            }
        }
        if (!request.getCookieList().isEmpty()) {
            List<String> cookies = new ArrayList<>();
            for (org.mockserver.model.Cookie cookie : request.getCookieList()) {
                cookies.add(cookie.getName().getValue() + "=" + cookie.getValue().getValue());
            }
            lines.add(new String[]{"Cookie", String.join("; ", cookies)});
        }
        return lines;
    }

    // ---- Postman: the url holds no syntax from a value and reads back as the same path and query, and no
    // ---- header or body holds a variable reference Postman would fill in, with a note for each part left out

    private void assertPostmanRequests(List<Case> cases) throws IOException {
        ExpectationExportSerializer exporter = new ExpectationExportSerializer(new MockServerLogger());
        for (Case testCase : cases) {
            HttpRequest request = testCase.request();
            JsonNode item = STRICT_JSON.readTree(exporter.serializeAsPostmanCollection(List.of(testCase.expectation()))).get("item").get(0);
            JsonNode url = item.get("request").get("url");
            String notes = item.get("request").path("description").asText("");
            String method = request.getMethod().getValue();
            String writtenMethod = item.get("request").get("method").asText();
            assertThat(testCase + " method holds no variable", writtenMethod.contains("{{"), is(false));
            if (method.contains("{{")) {
                assertThat(testCase + " method", writtenMethod, is("GET"));
                assertThat(testCase + " notes the method", notes, containsString("The method is written as GET"));
            } else if (!writtenMethod.equals(method)) {
                assertThat(testCase + " method", writtenMethod, is(method.toUpperCase()));
                assertThat(testCase + " notes the method", notes, containsString("The method is written in upper case"));
            }
            assertThat(testCase + " notes hold no variable", notes.contains("{{"), is(false));
            String name = item.get("name").asText();
            assertThat(testCase + " name holds no variable", name.contains("{{"), is(false));
            if (!name.equals(writtenMethod + " " + request.getPath().getValue())) {
                assertThat(testCase + " notes the name", notes, containsString("The item name is written as"));
            }
            String raw = url.get("raw").textValue();
            assertThat(testCase + " raw", raw.startsWith("{{baseUrl}}"), is(true));
            assertThat(testCase + " path", percentDecode(raw.substring("{{baseUrl}}".length())), is(decodeEscapes(request.getPath().getValue())));
            List<String> segments = new ArrayList<>();
            for (JsonNode segment : url.get("path")) {
                segments.add(percentDecode(segment.textValue()));
            }
            assertThat(testCase + " path segments", "/" + String.join("/", segments), is(decodeEscapes(request.getPath().getValue())));
            List<String> actualQuery = new ArrayList<>();
            if (url.has("query")) {
                for (JsonNode pair : url.get("query")) {
                    actualQuery.add(percentDecode(pair.get("key").textValue()) + "=" + percentDecode(pair.get("value").textValue()));
                }
            }
            assertThat(testCase + " query", actualQuery, is(expectedQuery(request)));

            List<String[]> expectedHeaders = expectedHeaderLines(request);
            JsonNode headers = item.get("request").get("header");
            int written = 0;
            for (int position = 1; position <= expectedHeaders.size(); position++) {
                String[] expected = expectedHeaders.get(position - 1);
                JsonNode header = headers.path(written);
                if (!header.isMissingNode() && header.get("key").asText().equals(expected[0]) && header.get("value").asText().equals(expected[1])) {
                    written++;
                } else {
                    assertThat(testCase + " header " + position + " is written or noted", notes, containsString("Header " + position + " is left out"));
                }
            }
            assertThat(testCase + " no other header", written, is(headers.size()));

            String body = request.getBodyAsText();
            JsonNode writtenBody = item.get("request").path("body").path("raw");
            if (body != null && body.contains("{{")) {
                assertThat(testCase + " body left out", writtenBody.isMissingNode(), is(true));
                assertThat(testCase + " notes the body", notes, containsString("The request body is left out"));
            } else if (body != null && !body.isEmpty()) {
                assertThat(testCase + " body", writtenBody.asText(), is(body));
            }

            JsonNode example = item.get("response").get(0);
            HttpResponse response = testCase.expectation().getHttpResponse();
            String status = example.get("status").asText();
            assertThat(testCase + " status holds no variable", status.contains("{{"), is(false));
            if (response.getReasonPhrase() != null && !status.equals(response.getReasonPhrase())) {
                assertThat(testCase + " notes the reason phrase", notes, containsString("The example response reason phrase is written as"));
            }
            String contentType = response.getBody() != null ? response.getBody().getContentType() : null;
            if (contentType != null && !response.containsHeader("Content-Type")) {
                boolean contentTypeWritten = false;
                for (JsonNode header : example.get("header")) {
                    contentTypeWritten |= header.get("key").asText().equals("Content-Type") && header.get("value").asText().equals(contentType);
                }
                if (!contentTypeWritten) {
                    assertThat(testCase + " notes the content type", notes, containsString("The example response Content-Type is left out"));
                }
            }
            String responseBody = testCase.expectation().getHttpResponse().getBodyAsText();
            if (responseBody.contains("{{")) {
                assertThat(testCase + " response body left out", example.has("body"), is(false));
                assertThat(testCase + " notes the response body", notes, containsString("The example response body is left out"));
            } else {
                assertThat(testCase + " response body", example.get("body").asText(), is(responseBody));
            }
            for (JsonNode header : example.get("header")) {
                assertThat(testCase + " response header holds no variable", (header.get("key").asText() + header.get("value").asText()).contains("{{"), is(false));
            }
            for (JsonNode header : headers) {
                assertThat(testCase + " header holds no variable", (header.get("key").asText() + header.get("value").asText()).contains("{{"), is(false));
            }
        }
    }

    /**
     * A request path as it was received, with each valid %XX escape decoded and any other % left as it is.
     */
    private static String decodeEscapes(String path) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '%' && i + 2 < path.length() && path.substring(i + 1, i + 3).matches("[0-9A-Fa-f]{2}")) {
                bytes.write(Integer.parseInt(path.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                int length = Character.charCount(path.codePointAt(i));
                bytes.writeBytes(path.substring(i, i + length).getBytes(StandardCharsets.UTF_8));
                i += length - 1;
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static String percentDecode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            assertThat("percent-encoded " + STRICT_JSON.valueToTree(value), c > ' ' && c < 0x7F && "{}[]#\"\\".indexOf(c) < 0, is(true));
            if (c == '%') {
                bytes.write(Integer.parseInt(value.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                bytes.write(c);
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    // ---- JSON-embedding generators: the language parses back the same expectation JSON

    private void assertEmbeddedJson(List<Case> cases) throws Exception {
        List<Expectation> expectations = new ArrayList<>();
        List<JsonNode> expected = new ArrayList<>();
        for (Case testCase : cases) {
            Expectation expectation = testCase.expectation();
            expectations.add(expectation);
            expected.add(STRICT_JSON.readTree(expectationSerializer.serialize(expectation)));
        }
        Path directory = temporaryFolder.newFolder().toPath();
        String output;
        switch (generator) {
            case "JAVASCRIPT":
                output = runJavaScript(new ExpectationToJavaScriptSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "PYTHON":
                output = runPython(new ExpectationToPythonSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "GO":
                output = runGo(new ExpectationToGoSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "CSHARP":
                output = runCSharp(new ExpectationToCSharpSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "RUBY":
                output = runRuby(new ExpectationToRubySerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "RUST":
                output = runRust(new ExpectationToRustSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            case "PHP":
                output = runPhp(new ExpectationToPhpSerializer(expectationSerializer).serialize(expectations), directory);
                break;
            default:
                throw new IllegalArgumentException(generator);
        }
        List<String> lines = new ArrayList<>();
        for (String line : output.split("\n")) {
            if (!line.isBlank()) {
                lines.add(line);
            }
        }
        assertThat("one expectation printed per upsert", lines.size(), is(cases.size()));
        for (int i = 0; i < cases.size(); i++) {
            JsonNode actual;
            try {
                actual = STRICT_JSON.readTree(lines.get(i));
            } catch (IOException e) {
                throw new AssertionError(cases.get(i) + " printed " + lines.get(i), e);
            }
            assertThat(cases.get(i).toString(), actual, is(expected.get(i)));
        }
    }

    private String runJavaScript(String code, Path directory) throws Exception {
        Optional<String> node = onPath("node");
        assumeTrue("no node on the PATH", node.isPresent());
        Path module = Files.createDirectories(directory.resolve("node_modules").resolve("mockserver-client"));
        write(module.resolve("index.js"), """
            exports.mockServerClient = function () {
                return {
                    mockAnyResponse: function (expectation) {
                        process.stdout.write(JSON.stringify(expectation) + "\\n");
                        return Promise.resolve();
                    }
                };
            };
            """);
        write(directory.resolve("generated.js"), code);
        run(List.of(node.get(), "--check", "generated.js"), directory, Map.of());
        return run(List.of(node.get(), "generated.js"), directory, Map.of());
    }

    private String runPython(String code, Path directory) throws Exception {
        Optional<String> python = onPath("python3");
        assumeTrue("no python3 on the PATH", python.isPresent());
        write(directory.resolve("mockserver.py"), """
            import json
            import sys


            class Expectation:
                @staticmethod
                def from_dict(data):
                    return data


            class MockServerClient:
                def __init__(self, host, port):
                    pass

                def upsert(self, *expectations):
                    for expectation in expectations:
                        sys.stdout.write(json.dumps(expectation) + "\\n")
            """);
        write(directory.resolve("generated.py"), code);
        return run(List.of(python.get(), "-E", "-s", "-B", "generated.py"), directory, Map.of());
    }

    private String runRuby(String code, Path directory) throws Exception {
        Optional<String> ruby = onPath("ruby");
        assumeTrue("no ruby on the PATH", ruby.isPresent());
        write(directory.resolve("mockserver-client.rb"), """
            require 'json'

            module MockServer
              class Expectation
                def self.from_hash(data)
                  data
                end
              end

              class Client
                def initialize(host, port)
                end

                def upsert(*expectations)
                  expectations.each { |expectation| $stdout.write(JSON.generate(expectation) + "\\n") }
                end
              end
            end
            """);
        write(directory.resolve("generated.rb"), code);
        run(List.of(ruby.get(), "-c", "generated.rb"), directory, Map.of());
        return run(List.of(ruby.get(), "-I", ".", "generated.rb"), directory, Map.of());
    }

    private String runGo(String code, Path directory) throws Exception {
        Optional<String> go = onPath("go");
        assumeTrue("no go on the PATH", go.isPresent());
        Matcher module = GO_MODULE.matcher(code);
        assertThat("imports the Go client", module.find(), is(true));
        write(directory.resolve("go.mod"), "module generated\n\ngo 1.21\n\nrequire " + module.group(1) + " v" + module.group(2) + ".0.0\n\nreplace " + module.group(1) + " => ./stub\n");
        Path stub = Files.createDirectories(directory.resolve("stub"));
        write(stub.resolve("go.mod"), "module " + module.group(1) + "\n\ngo 1.21\n");
        write(stub.resolve("stub.go"), """
            package mockserver

            import (
                "bytes"
                "encoding/json"
                "fmt"
            )

            type Expectation struct{ raw []byte }

            func (e *Expectation) UnmarshalJSON(data []byte) error {
                e.raw = append([]byte(nil), data...)
                return nil
            }

            type Client struct{}

            func New(host string, port int) *Client { return &Client{} }

            func (c *Client) Upsert(expectations ...Expectation) ([]Expectation, error) {
                for _, expectation := range expectations {
                    var compact bytes.Buffer
                    if err := json.Compact(&compact, expectation.raw); err != nil {
                        fmt.Println("invalid")
                        continue
                    }
                    fmt.Println(compact.String())
                }
                return expectations, nil
            }
            """);
        write(directory.resolve("main.go"), code);
        Map<String, String> environment = Map.of("GOFLAGS", "-mod=mod", "GOPROXY", "off", "GOWORK", "off", "GOTOOLCHAIN", "local");
        run(List.of(go.get(), "vet", "."), directory, environment);
        return run(List.of(go.get(), "run", "."), directory, environment);
    }

    private String runRust(String code, Path directory) throws Exception {
        Optional<String> rustc = onPath("rustc");
        assumeTrue("no rustc on the PATH", rustc.isPresent());
        write(directory.resolve("main.rs"), code + """

            mod mockserver_client {
                pub struct Expectation(pub String);

                impl From<String> for Expectation {
                    fn from(json: String) -> Self {
                        Expectation(json)
                    }
                }

                pub struct ClientBuilder;

                pub struct MockServerClient;

                impl ClientBuilder {
                    pub fn new(_host: &str, _port: u16) -> ClientBuilder {
                        ClientBuilder
                    }

                    pub fn build(self) -> Result<MockServerClient, std::fmt::Error> {
                        Ok(MockServerClient)
                    }
                }

                impl MockServerClient {
                    pub fn upsert(&self, expectations: &[Expectation]) -> Result<Vec<String>, std::fmt::Error> {
                        for expectation in expectations {
                            println!("{}", expectation.0.replace('\\n', " "));
                        }
                        Ok(Vec::new())
                    }
                }
            }

            mod serde_json {
                pub fn from_str<T: From<String>>(json: &str) -> Result<T, std::fmt::Error> {
                    Ok(T::from(json.to_string()))
                }
            }
            """);
        run(List.of(rustc.get(), "--edition", "2021", "-A", "warnings", "-o", "generated", "main.rs"), directory, Map.of());
        return run(List.of(directory.resolve("generated").toString()), directory, Map.of());
    }

    private String runCSharp(String code, Path directory) throws Exception {
        Optional<String> dotnet = onPath("dotnet");
        assumeTrue("no dotnet on the PATH", dotnet.isPresent());
        Map<String, String> environment = Map.of("DOTNET_CLI_TELEMETRY_OPTOUT", "1", "DOTNET_NOLOGO", "1", "DOTNET_SKIP_FIRST_TIME_EXPERIENCE", "1");
        String version = run(List.of(dotnet.get(), "--version"), directory, environment).trim();
        write(directory.resolve("generated.csproj"), "<Project Sdk=\"Microsoft.NET.Sdk\">\n"
            + "  <PropertyGroup>\n"
            + "    <OutputType>Exe</OutputType>\n"
            + "    <TargetFramework>net" + version.substring(0, version.indexOf('.')) + ".0</TargetFramework>\n"
            + "    <ImplicitUsings>disable</ImplicitUsings>\n"
            + "    <Nullable>disable</Nullable>\n"
            + "  </PropertyGroup>\n"
            + "</Project>\n");
        write(directory.resolve("Stub.cs"), """
            namespace MockServer.Client.Models
            {
                public class Expectation
                {
                    [System.Text.Json.Serialization.JsonExtensionData]
                    public System.Collections.Generic.Dictionary<string, System.Text.Json.JsonElement> Data { get; set; }
                }
            }

            namespace MockServer.Client
            {
                public class MockServerClient
                {
                    public MockServerClient(string host, int port)
                    {
                    }

                    public System.Collections.Generic.List<Models.Expectation> Upsert(params Models.Expectation[] expectations)
                    {
                        foreach (var expectation in expectations)
                        {
                            System.Console.Out.Write(System.Text.Json.JsonSerializer.Serialize(expectation.Data) + "\\n");
                        }
                        return new System.Collections.Generic.List<Models.Expectation>(expectations);
                    }
                }
            }
            """);
        write(directory.resolve("Program.cs"), code);
        Path noPackages = Files.createDirectories(directory.resolve("no-packages"));
        run(List.of(dotnet.get(), "restore", "--source", noPackages.toString()), directory, environment);
        return run(List.of(dotnet.get(), "run", "--nologo", "--no-restore"), directory, environment);
    }

    private String runPhp(String code, Path directory) throws Exception {
        Optional<String> php = onPath("php");
        assumeTrue("no php on the PATH", php.isPresent());
        write(directory.resolve("stub.php"), """
            <?php

            namespace MockServer;

            class Expectation
            {
                public $data;

                public static function fromArray(array $data): self
                {
                    $expectation = new self();
                    $expectation->data = $data;
                    return $expectation;
                }
            }

            class MockServerClient
            {
                public function __construct(string $host, int $port)
                {
                }

                public function upsertExpectation(Expectation $expectation): array
                {
                    echo json_encode($expectation->data, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES), "\\n";
                    return [];
                }
            }
            """);
        write(directory.resolve("generated.php"), code);
        run(List.of(php.get(), "-l", "generated.php"), directory, Map.of());
        return run(List.of(php.get(), "-d", "auto_prepend_file=stub.php", "generated.php"), directory, Map.of());
    }

    // ---- helpers

    private static void write(Path path, String content) throws IOException {
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static Optional<String> onPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null) {
            return Optional.empty();
        }
        for (String directory : path.split(File.pathSeparator)) {
            File candidate = new File(directory, executable);
            if (candidate.isFile() && candidate.canExecute()) {
                return Optional.of(candidate.getAbsolutePath());
            }
        }
        return Optional.empty();
    }

    private String run(List<String> command, Path directory, Map<String, String> environment) throws Exception {
        File errors = temporaryFolder.newFile();
        ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectError(errors);
        Map<String, String> inherited = System.getenv();
        builder.environment().clear();
        for (String name : List.of("PATH", "HOME", "TMPDIR")) {
            if (inherited.get(name) != null) {
                builder.environment().put(name, inherited.get(name));
            }
        }
        builder.environment().putAll(environment);
        Process process = builder.start();
        process.getOutputStream().close();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream input = process.getInputStream()) {
                input.transferTo(output);
            } catch (IOException ignored) {
                // the process exited
            }
        });
        reader.start();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("timed out: " + command);
        }
        reader.join();
        String text = output.toString(StandardCharsets.UTF_8);
        String errorText = new String(Files.readAllBytes(errors.toPath()), StandardCharsets.UTF_8);
        assertThat(command + " exited with:\n" + text + errorText, process.exitValue(), is(0));
        return text;
    }
}
