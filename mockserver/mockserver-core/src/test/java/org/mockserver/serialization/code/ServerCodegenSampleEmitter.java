package org.mockserver.serialization.code;

import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.curl.HttpRequestToCurlSerializer;
import org.mockserver.serialization.java.ExpectationToJavaSerializer;
import org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.OpenAPIDefinition.openAPI;
import static org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator.jsonSchemaExpectationValidator;

/**
 * Writes the code each server-side generator produces for a corpus of expectations, one file per case, for
 * {@code .buildkite/scripts/steps/server-codegen-compile.sh} to compile or syntax-check in each language's
 * toolchain. The corpus is {@link GeneratedCodeGoldenTest#expectations()} and every schema-valid fixture in
 * {@code test-fixtures/expectations}, each expectation on its own and each set all together, which is what
 * {@code retrieve?format=...} returns for several expectations.
 * <p>
 * Usage: {@code ServerCodegenSampleEmitter <output dir> <fixtures dir>}. It writes {@code manifest.txt}, one
 * {@code <language> <files>} line per language, which the check phase compares with what it finds.
 */
public final class ServerCodegenSampleEmitter {

    private static final MockServerLogger LOGGER = new MockServerLogger(ServerCodegenSampleEmitter.class);
    // fixtures the server refuses as schema-invalid; any other refused fixture fails the run
    private static final Set<String> SCHEMA_INVALID_FIXTURES = Set.of("action_dns_response.json");
    // what a recorded request carries and an expectation's matcher may not
    private static final String HOST = "localhost:1080";
    // the types and factory methods the Java generator's statements name, as an IDE would import them
    private static final String JAVA_IMPORTS = String.join("\n",
        "import com.google.common.collect.ImmutableList;",
        "import org.mockserver.client.MockServerClient;",
        "import org.mockserver.matchers.MatchType;",
        "import org.mockserver.matchers.Times;",
        "import org.mockserver.matchers.TimeToLive;",
        "import org.mockserver.model.*;",
        "import org.mockserver.serialization.Base64Converter;",
        "import java.util.Arrays;",
        "import java.util.concurrent.TimeUnit;",
        "import static org.mockserver.model.ConnectionOptions.connectionOptions;",
        "import static org.mockserver.model.Cookies.cookies;",
        "import static org.mockserver.model.Headers.headers;",
        "import static org.mockserver.model.HttpClassCallback.callback;",
        "import static org.mockserver.model.HttpError.error;",
        "import static org.mockserver.model.HttpForward.forward;",
        "import static org.mockserver.model.HttpOverrideForwardedRequest.forwardOverriddenRequest;",
        "import static org.mockserver.model.HttpRequest.request;",
        "import static org.mockserver.model.HttpRequestModifier.requestModifier;",
        "import static org.mockserver.model.HttpResponse.response;",
        "import static org.mockserver.model.HttpResponseModifier.responseModifier;",
        "import static org.mockserver.model.HttpResponseModifierCondition.responseModifierCondition;",
        "import static org.mockserver.model.HttpTemplate.template;",
        "import static org.mockserver.model.NottableOptionalString.optional;",
        "import static org.mockserver.model.OpenAPIDefinition.openAPI;",
        "import static org.mockserver.model.NottableString.not;",
        "import static org.mockserver.model.NottableString.string;",
        "import static org.mockserver.model.Parameters.parameters;",
        "", "");

    private ServerCodegenSampleEmitter() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: ServerCodegenSampleEmitter <output dir> <fixtures dir>");
        }
        Path out = Paths.get(args[0]);
        Map<String, List<Expectation>> cases = new LinkedHashMap<>();
        List<Expectation> golden = GeneratedCodeGoldenTest.expectations();
        addCase(cases, "golden_all", golden);
        golden.forEach(expectation -> addCase(cases, "golden_" + expectation.getId(), List.of(expectation)));
        List<Expectation> fixtures = new ArrayList<>();
        fixtures(Paths.get(args[1])).forEach((name, expectation) -> {
            addCase(cases, "fixture_" + name, List.of(expectation));
            fixtures.add(expectation);
        });
        addCase(cases, "fixture_all", fixtures);
        // an OpenAPI matcher with only a plain spec URL, so the matcher call is checked on its own
        addCase(cases, "variant_openapi_spec_url",
            List.of(new Expectation(openAPI("https://example.com/pets.json")).thenRespond(response().withStatusCode(404))));

        ExpectationSerializer json = new ExpectationSerializer(LOGGER);
        Map<String, Integer> manifest = new LinkedHashMap<>();
        emit(out, manifest, cases, "javascript", "%s.js", new ExpectationToJavaScriptSerializer(json)::serialize);
        emit(out, manifest, cases, "python", "%s.py", new ExpectationToPythonSerializer(json)::serialize);
        emit(out, manifest, cases, "ruby", "%s.rb", new ExpectationToRubySerializer(json)::serialize);
        emit(out, manifest, cases, "php", "%s.php", new ExpectationToPhpSerializer(json)::serialize);
        emit(out, manifest, cases, "go", "%s/main.go", new ExpectationToGoSerializer(json)::serialize);
        emit(out, manifest, cases, "rust", "src/bin/%s.rs", new ExpectationToRustSerializer(json)::serialize);
        emit(out, manifest, cases, "csharp", "%s/Program.cs", new ExpectationToCSharpSerializer(json)::serialize);
        emitJava(out, manifest, cases);
        emitCurl(out, manifest, cases);

        StringBuilder lines = new StringBuilder();
        manifest.forEach((language, files) -> lines.append(language).append(' ').append(files).append('\n'));
        Files.write(out.resolve("manifest.txt"), lines.toString().getBytes(StandardCharsets.UTF_8));
        System.out.print(lines);
    }

    private static Map<String, Expectation> fixtures(Path directory) throws IOException {
        JsonSchemaExpectationValidator validator = jsonSchemaExpectationValidator(LOGGER);
        ExpectationSerializer serializer = new ExpectationSerializer(LOGGER);
        Map<String, Expectation> fixtures = new LinkedHashMap<>();
        List<Path> files;
        try (Stream<Path> list = Files.list(directory)) {
            files = list.filter(path -> path.toString().endsWith(".json") && !path.getFileName().toString().equals("known-gaps.json"))
                .sorted()
                .collect(Collectors.toList());
        }
        for (Path file : files) {
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String fileName = file.getFileName().toString();
            String name = fileName.replaceAll("\\.json$", "").replaceAll("[^A-Za-z0-9_]", "_");
            // the server refuses a schema-invalid expectation, so it never generates code for one
            boolean valid = validator.isValid(text).isEmpty();
            if (valid == SCHEMA_INVALID_FIXTURES.contains(fileName)) {
                throw new IllegalStateException(valid
                    ? "fixture " + fileName + " is now schema-valid; remove it from SCHEMA_INVALID_FIXTURES"
                    : "fixture " + fileName + " is schema-invalid and is not in SCHEMA_INVALID_FIXTURES");
            }
            if (!valid) {
                System.out.println("skipped schema-invalid fixture " + fileName);
                continue;
            }
            if (fixtures.put(name, serializer.deserialize(text)) != null) {
                throw new IllegalStateException("fixture " + fileName + " has the same case name as another fixture: " + name);
            }
        }
        return fixtures;
    }

    private static void addCase(Map<String, List<Expectation>> cases, String name, List<Expectation> expectations) {
        if (cases.put(name, expectations) != null) {
            throw new IllegalStateException("two cases are both named " + name);
        }
    }

    private static void emit(Path out, Map<String, Integer> manifest, Map<String, List<Expectation>> cases, String language, String file, BiConsumer<List<Expectation>, Writer> generator) throws IOException {
        for (Map.Entry<String, List<Expectation>> entry : cases.entrySet()) {
            try (Writer writer = writer(out.resolve(language).resolve(String.format(file, entry.getKey())))) {
                generator.accept(entry.getValue(), writer);
            }
        }
        manifest.put(language, cases.size());
    }

    /**
     * The Java generator writes statements, not a program, so each one is wrapped in a class with the imports
     * its output uses. A case per expectation only: every expectation in one method would exceed the JVM's
     * 64 KB method limit, which says nothing about the generated code.
     */
    private static void emitJava(Path out, Map<String, Integer> manifest, Map<String, List<Expectation>> cases) throws IOException {
        ExpectationToJavaSerializer generator = new ExpectationToJavaSerializer();
        int files = 0;
        for (Map.Entry<String, List<Expectation>> entry : cases.entrySet()) {
            if (entry.getValue().size() != 1) {
                continue;
            }
            String className = "Sample_" + entry.getKey();
            try (Writer writer = writer(out.resolve("java").resolve(className + ".java"))) {
                writer.write(JAVA_IMPORTS);
                writer.write("public class " + className + " {\n"
                    + "    public static void main(String[] args) {\n");
                generator.serialize(entry.getValue(), writer);
                writer.write("    }\n}\n");
            }
            files++;
        }
        manifest.put("java", files);
    }

    /**
     * cURL is generated from recorded requests, which always carry a Host header, so one is added to a matcher
     * that has none. A case whose expectations match no HTTP request has no cURL.
     */
    private static void emitCurl(Path out, Map<String, Integer> manifest, Map<String, List<Expectation>> cases) throws IOException {
        HttpRequestToCurlSerializer generator = new HttpRequestToCurlSerializer(LOGGER);
        int files = 0;
        for (Map.Entry<String, List<Expectation>> entry : cases.entrySet()) {
            List<String> commands = new ArrayList<>();
            for (Expectation expectation : entry.getValue()) {
                if (expectation.getHttpRequest() instanceof HttpRequest) {
                    HttpRequest request = ((HttpRequest) expectation.getHttpRequest()).clone();
                    if (isBlank(request.getFirstHeader("Host"))) {
                        request.withHeader("Host", HOST);
                    }
                    commands.add(generator.toCurl(request));
                }
            }
            if (!commands.isEmpty()) {
                try (Writer writer = writer(out.resolve("curl").resolve(entry.getKey() + ".sh"))) {
                    writer.write(String.join("\n\n", commands) + "\n");
                }
                files++;
            }
        }
        manifest.put("curl", files);
    }

    private static Writer writer(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        // replaces an unpaired surrogate as the server's UTF-8 response does, rather than failing on it
        return new OutputStreamWriter(new BufferedOutputStream(Files.newOutputStream(file)), StandardCharsets.UTF_8);
    }
}
