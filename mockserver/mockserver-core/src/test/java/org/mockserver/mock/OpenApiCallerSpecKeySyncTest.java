package org.mockserver.mock;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockserver.configuration.Configuration;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.openapi.OpenApiSyncPlanner;
import org.mockserver.scheduler.Scheduler;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.server.initialize.ExpectationInitializerLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockserver.configuration.Configuration.configuration;
import static org.mockserver.mock.OpenAPIExpectation.openAPIExpectation;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * HttpState-level tests for a caller-supplied spec key: an inline spec re-imported under the same key, whatever its
 * text, replaces the previous version's expectations, and caller keys never touch derived namespaces or each other.
 */
public class OpenApiCallerSpecKeySyncTest {

    private Configuration configuration;
    private HttpState httpState;

    private static String spec(String title, String version, String... operations) {
        StringBuilder spec = new StringBuilder("openapi: 3.0.0\n" +
            "info:\n" +
            "  title: " + title + "\n" +
            "  version: " + version + "\n" +
            "paths:\n");
        for (String operation : operations) {
            String[] parts = operation.split("=");
            spec.append("  /").append(parts[0]).append(":\n")
                .append("    get:\n")
                .append("      operationId: ").append(parts[0]).append("\n")
                .append("      responses:\n")
                .append("        '200':\n")
                .append("          description: OK\n")
                .append("          content:\n")
                .append("            text/plain:\n")
                .append("              example: ").append(parts[1]).append("\n");
        }
        return spec.toString();
    }

    @Before
    public void setUp() {
        configuration = configuration();
        httpState = new HttpState(configuration, new MockServerLogger(configuration, MockServerLogger.class), mock(Scheduler.class));
    }

    @After
    public void stopHttpState() {
        if (httpState != null) {
            httpState.stop();
        }
    }

    private Set<String> activeIds() {
        return httpState.getRequestMatchers().retrieveActiveExpectations(null).stream()
            .map(Expectation::getId)
            .collect(Collectors.toSet());
    }

    private String responseBodyFor(String path) {
        Expectation expectation = httpState.firstMatchingExpectation(request("/" + path).withMethod("GET"));
        return expectation == null ? null : expectation.getHttpResponse().getBodyAsString();
    }

    @Test
    public void shouldReplaceTheOldVersionWhenAnEditedInlineSpecIsReimportedUnderTheSameKey() {
        httpState.add(openAPIExpectation(spec("Evolving API", "1.0.0", "one=v1-one", "two=v1-two")).withSpecKey("evolving"));
        assertThat(activeIds(), is(Set.of("openapi:key=evolving:one", "openapi:key=evolving:two")));
        assertThat(responseBodyFor("one"), is("v1-one"));

        httpState.add(openAPIExpectation(spec("Evolving API Renamed", "2.0.0", "one=v2-one", "three=v2-three")).withSpecKey("evolving"));

        assertThat(activeIds(), is(Set.of("openapi:key=evolving:one", "openapi:key=evolving:three")));
        assertThat("the edited version answers", responseBodyFor("one"), is("v2-one"));
        assertThat("an operation removed from the spec is pruned", responseBodyFor("two"), is(nullValue()));
        assertThat(responseBodyFor("three"), is("v2-three"));
    }

    @Test
    public void shouldPruneEveryOldOperationWhenTheNewVersionUnderTheKeyHasNone() {
        httpState.add(openAPIExpectation(spec("Evolving API", "1.0.0", "one=v1-one")).withSpecKey("evolving"));

        httpState.add(openAPIExpectation("openapi: 3.0.0\ninfo:\n  title: Evolving API\n  version: 2.0.0\npaths: {}\n").withSpecKey("evolving"));

        assertThat(activeIds(), is(empty()));
    }

    @Test
    public void shouldKeepSpecsUnderDifferentKeysApart() {
        httpState.add(openAPIExpectation(spec("Shared Title", "1.0.0", "one=a-one", "alpha=a-alpha")).withSpecKey("spec-a"));
        httpState.add(openAPIExpectation(spec("Shared Title", "1.0.0", "beta=b-beta")).withSpecKey("spec-b"));

        httpState.add(openAPIExpectation(spec("Shared Title", "2.0.0", "one=a2-one")).withSpecKey("spec-a"));
        httpState.add(openAPIExpectation(spec("Shared Title", "2.0.0", "beta=b2-beta")).withSpecKey("spec-b"));

        assertThat(activeIds(), is(Set.of("openapi:key=spec-a:one", "openapi:key=spec-b:beta")));
        assertThat(responseBodyFor("one"), is("a2-one"));
        assertThat(responseBodyFor("beta"), is("b2-beta"));
    }

    @Test
    public void shouldNotTouchDerivedNamespacesOrManualExpectations() {
        String text = spec("Petstore", "1.0.0", "pets=derived");
        httpState.add(new Expectation(request().withPath("/manual")).withId("manual-id").thenRespond(response().withBody("manual")));
        httpState.add(openAPIExpectation(text));
        String derivedId = activeIds().stream().filter(id -> id.endsWith(":pets")).findFirst().orElseThrow();
        assertThat(derivedId, matchesPattern("openapi:petstore_[0-9a-f]{16}:pets"));

        // the same text under a key, then a different version under that key
        httpState.add(openAPIExpectation(text).withSpecKey("petstore"));
        httpState.add(openAPIExpectation(spec("Petstore", "2.0.0", "owners=keyed")).withSpecKey("petstore"));

        assertThat(activeIds(), is(Set.of("manual-id", derivedId, "openapi:key=petstore:owners")));

        // and re-importing without a key leaves the keyed namespace alone
        httpState.add(openAPIExpectation(text));
        assertThat(activeIds(), is(Set.of("manual-id", derivedId, "openapi:key=petstore:owners")));
    }

    @Test
    public void shouldRejectAnInvalidKeyAndImportNothing() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
            () -> httpState.add(openAPIExpectation(spec("Petstore", "1.0.0", "pets=x")).withSpecKey("pet store")));

        assertThat(thrown.getMessage(), is("invalid specKey \"pet store\", a specKey must be 1 to 64 characters, each a letter, digit, '.', '_' or '-', starting with a letter or digit"));
        assertThat(activeIds(), is(empty()));
    }

    @Test
    public void shouldNotPruneADerivedNamespaceWhoseTokenLooksLikeTheCallerKey() {
        String text = spec("Petstore", "1.0.0", "pets=derived");
        httpState.add(openAPIExpectation(text));
        String derivedId = activeIds().iterator().next();
        String derivedToken = derivedId.substring("openapi:".length(), derivedId.lastIndexOf(':'));
        assertThat(derivedToken, matchesPattern("petstore_[0-9a-f]{16}"));

        // a caller key spelled exactly like the derived token is a different namespace
        httpState.add(openAPIExpectation(spec("Petstore", "2.0.0", "owners=keyed")).withSpecKey(derivedToken));
        httpState.add(openAPIExpectation(spec("Petstore", "3.0.0", "vets=keyed")).withSpecKey(derivedToken));

        assertThat(activeIds(), is(Set.of(derivedId, "openapi:key=" + derivedToken + ":vets")));
        assertThat(responseBodyFor("pets"), is("derived"));
    }

    private static String expectationArray(String... specKeysAndSpecs) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ArrayNode array = objectMapper.createArrayNode();
        for (int i = 0; i < specKeysAndSpecs.length; i += 2) {
            com.fasterxml.jackson.databind.node.ObjectNode entry = array.addObject().put("specUrlOrPayload", specKeysAndSpecs[i + 1]);
            if (specKeysAndSpecs[i] != null) {
                entry.put("specKey", specKeysAndSpecs[i]);
            }
        }
        return objectMapper.writeValueAsString(array);
    }

    @Test
    public void shouldReportTheNamespacesOfKeyedEntriesOnly() throws Exception {
        ExpectationSerializer.DeserializedExpectations deserialized = new ExpectationSerializer(new MockServerLogger())
            .deserializeArrayWithCallerNamespaces(expectationArray("spec-a", spec("A", "1", "one=a"), null, spec("B", "1", "two=b")), false);

        assertThat(deserialized.expectations().length, is(2));
        assertThat(deserialized.callerNamespacePrefixes(), is(Set.of(OpenApiSyncPlanner.callerNamespacePrefix("spec-a"))));
    }

    @Test
    public void shouldRejectTheSameKeyOnTwoEntriesOfOneArray() throws Exception {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new ExpectationSerializer(new MockServerLogger())
            .deserializeArrayWithCallerNamespaces(expectationArray("spec-a", spec("A", "1", "one=a"), "spec-a", spec("A", "2", "two=b")), false));

        assertThat(thrown.getMessage(), is("\"specKey\" \"spec-a\" is given to more than one spec in the request, give each spec its own \"specKey\""));
    }

    @Test
    public void shouldPruneAKeyedNamespaceFromAnInitializerFileWhicheverRouteAddedIt() throws Exception {
        httpState.add(openAPIExpectation(spec("Inventory", "1", "one=v1-one", "two=v1-two")).withSpecKey("inventory"));
        Path initializer = Files.createTempFile("openapi-spec-key-initializer-", ".json");
        try {
            Files.write(initializer, expectationArray("inventory", spec("Inventory", "2", "one=v2-one")).getBytes(StandardCharsets.UTF_8));

            new ExpectationInitializerLoader(configuration.initializationJsonPath(initializer.toAbsolutePath().toString()), new MockServerLogger(configuration, OpenApiCallerSpecKeySyncTest.class), httpState.getRequestMatchers()).loadExpectations();

            assertThat(activeIds(), is(Set.of("openapi:key=inventory:one")));
            assertThat(responseBodyFor("one"), is("v2-one"));
        } finally {
            Files.deleteIfExists(initializer);
        }
    }

    private static class RecordingResponseWriter extends org.mockserver.responsewriter.ResponseWriter {
        private final java.util.List<org.mockserver.model.HttpResponse> responses = new java.util.ArrayList<>();

        RecordingResponseWriter() {
            super(configuration(), new MockServerLogger());
        }

        @Override
        public void sendResponse(org.mockserver.model.HttpRequest request, org.mockserver.model.HttpResponse response) {
            responses.add(response);
        }
    }

    @Test
    public void shouldPruneTheKeyedNamespaceWhenAWarDeploymentSkipsAnUnsupportedManualEntry() throws Exception {
        httpState.add(openAPIExpectation(spec("Inventory", "1", "one=v1-one", "two=v1-two")).withSpecKey("inventory"));
        String body = expectationArray("inventory", spec("Inventory", "2", "one=v2-one"));
        body = body.substring(0, body.length() - 1) + ",{\"id\":\"manual-error\",\"httpRequest\":{\"path\":\"/error\"},\"httpError\":{\"dropConnection\":true}}]";
        RecordingResponseWriter responseWriter = new RecordingResponseWriter();

        assertThat(httpState.handle(request("/mockserver/expectation").withMethod("PUT").withBody(body), responseWriter, true), is(true));

        assertThat(responseWriter.responses.get(0).getBodyAsString(), containsString("HttpError is not supported by MockServer deployed as a WAR"));
        assertThat("the operation only v1 had is pruned", activeIds(), is(Set.of("openapi:key=inventory:one")));
        assertThat(responseBodyFor("one"), is("v2-one"));
    }

    @Test
    public void shouldKeepTheNamespaceOfAKeyWhoseOwnEntryWasSkipped() throws Exception {
        httpState.add(openAPIExpectation(spec("A", "1", "aOne=a1", "aTwo=a1")).withSpecKey("spec-a"));
        httpState.add(openAPIExpectation(spec("B", "1", "bOne=b1", "bTwo=b1")).withSpecKey("spec-b"));
        ExpectationSerializer.DeserializedExpectations deserialized = new ExpectationSerializer(new MockServerLogger())
            .deserializeArrayWithCallerNamespaces(expectationArray("spec-a", spec("A", "2", "aOne=a2"), "spec-b", spec("B", "2", "bOne=b2")), false);

        httpState.pruneCallerNamespaces(deserialized, Set.of("openapi:key=spec-a:aOne"));

        assertThat(activeIds(), is(Set.of("openapi:key=spec-a:aOne", "openapi:key=spec-a:aTwo", "openapi:key=spec-b:bOne")));
    }
}
