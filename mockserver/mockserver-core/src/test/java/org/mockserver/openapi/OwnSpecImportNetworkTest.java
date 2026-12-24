package org.mockserver.openapi;

import io.swagger.v3.oas.models.media.Schema;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockserver.cache.LRUCache;
import org.mockserver.file.FileReader;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.HttpRequest;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CacheRequest;
import java.net.CacheResponse;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ResponseCache;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.mockserver.model.HttpRequest.request;

/**
 * Importing MockServer's own OpenAPI spec must open no network connection: its {@code $ref}s to the JSON Schema
 * draft-04 meta-schema are served from the bundled copy. Every connection an {@code HttpURLConnection} or a
 * {@code Socket} opens asks the default {@link ProxySelector} first, so a selector that records and refuses each one
 * catches any fetch without a request leaving the machine. The selector is JVM-wide, so this class runs in the
 * sequential surefire phase.
 */
public class OwnSpecImportNetworkTest {

    private static final String WEBSITE_SPEC = "jekyll-www.mock-server.com/mockserver-openapi.yaml";

    private final MockServerLogger mockServerLogger = new MockServerLogger(OwnSpecImportNetworkTest.class);
    private final List<URI> connections = new CopyOnWriteArrayList<>();
    private ProxySelector originalProxySelector;
    private ResponseCache originalResponseCache;

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Before
    public void refuseAndRecordConnections() {
        // a cached parse would make no fetch whatever the fix does
        LRUCache.clearAllCaches();
        originalProxySelector = ProxySelector.getDefault();
        originalResponseCache = ResponseCache.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                connections.add(uri);
                throw new IllegalArgumentException("connection to " + uri + " refused by " + OwnSpecImportNetworkTest.class.getSimpleName());
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {
            }
        });
    }

    @After
    public void restoreProxySelector() {
        ProxySelector.setDefault(originalProxySelector);
        ResponseCache.setDefault(originalResponseCache);
        LRUCache.clearAllCaches();
    }

    @Test
    public void shouldImportOwnSpecPayloadWithoutAnyConnection() {
        // given
        String spec = FileReader.readFileFromClassPathOrPath(MockServerOwnSpec.EMBEDDED_SPEC);

        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(spec, null);

        // then
        assertThat(connections, is(empty()));
        assertThat(expectations.size(), is(MockServerOwnSpec.operationCount(spec)));
    }

    @Test
    public void shouldResolveOwnSpecMetaSchemaRefsFromTheBundledCopy() {
        // given
        String spec = FileReader.readFileFromClassPathOrPath(MockServerOwnSpec.EMBEDDED_SPEC);

        // when
        OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, null);

        // then - resolved as when json-schema.org is fetched: the meta-schema becomes the "schema" component
        assertThat(connections, is(empty()));
        assertThat(componentProperties(loaded, "schema"), hasItems("multipleOf", "exclusiveMinimum", "items"));
        assertThat(loaded.problems().toString(), not(containsString("Unable to load URL ref")));
    }

    @Test
    public void shouldResolveHttpsMetaSchemaRefFromTheBundledCopy() {
        // given
        String spec = "{ \"openapi\": \"3.0.0\", \"info\": { \"title\": \"meta\", \"version\": \"1\" }, \"paths\": {}," +
            " \"components\": { \"schemas\": { \"Holder\": { \"type\": \"object\", \"properties\": { \"schema\": { \"$ref\": \"https://json-schema.org/draft-04/schema\" } } } } } }";

        // when
        OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, null);

        // then
        assertThat(connections, is(empty()));
        assertThat(componentProperties(loaded, "schema"), hasItems("multipleOf", "exclusiveMinimum", "items"));
    }

    @Test
    public void shouldLeaveTheDefaultResponseCacheUnchangedForAnInlineSpecWithoutJsonSchemaOrg() {
        // given
        ResponseCache applicationCache = new ResponseCache() {
            @Override
            public CacheResponse get(URI uri, String requestMethod, Map<String, List<String>> requestHeaders) {
                return null;
            }

            @Override
            public CacheRequest put(URI uri, URLConnection connection) {
                return null;
            }
        };
        ResponseCache.setDefault(applicationCache);
        String spec = "{ \"openapi\": \"3.0.0\", \"info\": { \"title\": \"plain\", \"version\": \"1\" }, \"paths\": {}," +
            " \"components\": { \"schemas\": { \"Holder\": { \"type\": \"object\" } } } }";

        // when
        OpenAPIParser.buildOpenAPI(spec, mockServerLogger, null);

        // then
        assertThat(ResponseCache.getDefault(), is(sameInstance(applicationCache)));

        // when - a spec that names json-schema.org
        OpenAPIParser.buildOpenAPI(spec.replace("\"type\": \"object\"", "\"type\": \"object\", \"description\": \"see https://json-schema.org\""), mockServerLogger, null);

        // then
        assertThat(ResponseCache.getDefault(), is(instanceOf(BundledMetaSchemas.class)));
    }

    @Test
    public void shouldServeAnInlineSpecThatEscapesTheHostWhenNothingIsInstalledYet() {
        // given - the wrapper is not the default cache, and the spec's text never spells json-schema.org
        ResponseCache.setDefault(null);
        String spec = "{ \"openapi\": \"3.0.0\", \"info\": { \"title\": \"escaped\", \"version\": \"1\" }, \"paths\": {}," +
            " \"components\": { \"schemas\": { \"Holder\": { \"type\": \"object\", \"properties\": { \"schema\": { \"$ref\": \"http://json\\u002dschema\\u002eorg/draft-04/schema\" } } } } } }";
        assertThat(spec, not(containsString("json-schema.org")));

        // when
        OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, null);

        // then
        assertThat(connections, is(empty()));
        assertThat(ResponseCache.getDefault(), is(instanceOf(BundledMetaSchemas.class)));
        assertThat(componentProperties(loaded, "schema"), hasItems("multipleOf", "exclusiveMinimum", "items"));
    }

    @Test
    public void shouldServeAnInlineSpecParsedAfterInstallationFromTheBundledCopy() throws IOException {
        // given - installed by a location-loaded spec, then an inline spec that reaches the meta-schema only through a file
        OpenAPIParser.buildOpenAPI(MockServerOwnSpec.EMBEDDED_SPEC, mockServerLogger, null);
        assertThat(ResponseCache.getDefault(), is(instanceOf(BundledMetaSchemas.class)));
        connections.clear();
        File holder = temporaryFolder.newFile("holder.json");
        Files.write(holder.toPath(), "{ \"type\": \"object\", \"properties\": { \"schema\": { \"$ref\": \"http://json-schema.org/draft-04/schema\" } } }".getBytes(StandardCharsets.UTF_8));
        String spec = "{ \"openapi\": \"3.0.0\", \"info\": { \"title\": \"indirect\", \"version\": \"1\" }, \"paths\": {}," +
            " \"components\": { \"schemas\": { \"Holder\": { \"$ref\": \"" + holder.getAbsolutePath().replace('\\', '/') + "\" } } } }";
        assertThat(BundledMetaSchemas.mayReferToMetaSchema(spec), is(false));

        // when
        OpenAPIParser.LoadedSpec loaded = OpenAPIParser.loadOpenAPI(spec, mockServerLogger, null);

        // then
        assertThat(connections, is(empty()));
        assertThat(componentProperties(loaded, "schema"), hasItems("multipleOf", "exclusiveMinimum", "items"));
    }

    @Test
    public void shouldServeTheBundledCopyOnlyWhileParsingASpec() throws Exception {
        // given - a parse installs the cache
        OpenAPIParser.buildOpenAPI(MockServerOwnSpec.EMBEDDED_SPEC, mockServerLogger, null);
        URI draft04 = URI.create("http://json-schema.org/draft-04/schema");

        // then
        assertThat(ResponseCache.getDefault().get(draft04, "GET", Map.of()), is(nullValue()));
        assertThat(BundledMetaSchemas.whileParsing(MockServerOwnSpec.EMBEDDED_SPEC, () -> {
            try {
                return ResponseCache.getDefault().get(draft04, "GET", Map.of()) != null;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }), is(true));
    }

    @Test
    public void shouldImportOwnSpecFromClasspathWithoutAnyConnection() {
        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(MockServerOwnSpec.EMBEDDED_SPEC, null);

        // then
        assertThat(connections, is(empty()));
        assertThat(expectations.isEmpty(), is(false));
    }

    @Test
    public void shouldImportPublishedSpecFromFileWithoutAnyConnection() {
        // when
        List<Expectation> expectations = new OpenAPIConverter(mockServerLogger).buildExpectations(websiteSpec().getAbsolutePath(), null);

        // then
        assertThat(connections, is(empty()));
        assertThat(expectations.isEmpty(), is(false));
    }

    @Test
    public void shouldValidateARequestAgainstOwnSpecWithoutAnyConnection() {
        // given - the body matcher's jsonSchema property is a $ref to the draft-04 meta-schema
        String spec = FileReader.readFileFromClassPathOrPath(MockServerOwnSpec.EMBEDDED_SPEC);
        HttpRequest putExpectation = request()
            .withMethod("PUT")
            .withPath("/mockserver/expectation")
            .withHeader("Content-Type", "application/json")
            .withBody("{ \"httpRequest\": { \"body\": { \"type\": \"JSON_SCHEMA\", \"jsonSchema\": { \"type\": \"object\", \"required\": [ \"id\" ] } } }, \"httpResponse\": { \"statusCode\": 200 } }");

        // when
        OpenAPIRequestValidator.validate(spec, putExpectation, mockServerLogger);

        // then
        assertThat(connections, is(empty()));
    }

    private static Set<String> componentProperties(OpenAPIParser.LoadedSpec loaded, String name) {
        Map<String, Schema> properties = loaded.openAPI().getComponents().getSchemas().get(name).getProperties();
        return properties.keySet();
    }

    private static File websiteSpec() {
        File current = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (current != null) {
            File website = new File(current, WEBSITE_SPEC);
            if (website.isFile()) {
                return website;
            }
            current = current.getParentFile();
        }
        throw new IllegalStateException("could not find " + WEBSITE_SPEC + " above user.dir=" + System.getProperty("user.dir"));
    }
}
