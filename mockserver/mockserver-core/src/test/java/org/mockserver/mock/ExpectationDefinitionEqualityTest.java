package org.mockserver.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.Test;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.BinaryRequestDefinition;
import org.mockserver.model.DnsRecordClass;
import org.mockserver.model.DnsRecordType;
import org.mockserver.model.Headers;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.KeyMatchStyle;
import org.mockserver.model.ParameterStyle;
import org.mockserver.model.Parameters;
import org.mockserver.model.RequestDefinition;
import org.mockserver.model.SocketAddress;
import org.mockserver.serialization.ExpectationSerializer;
import org.mockserver.serialization.model.ExpectationDTO;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThan;
import static org.mockserver.model.BinaryRequestDefinition.binaryRequest;
import static org.mockserver.model.DnsRequestDefinition.dnsRequest;
import static org.mockserver.model.Header.header;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;
import static org.mockserver.model.JsonSchemaBody.jsonSchema;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.model.OpenAPIDefinition.openAPI;
import static org.mockserver.model.Parameter.param;
import static org.mockserver.model.RateLimit.rateLimit;
import static org.mockserver.testing.AllocationMeasurement.allocatedBytes;

/**
 * The equality an upsert by id uses: two expectations are the same definition only when they are equal and write
 * the same JSON. Every leaf of every fixture in the cross-client corpus ({@code test-fixtures/expectations}), plus an
 * expectation that sets each parameter style and key match style, is changed and removed in turn: whenever the
 * result is a valid expectation that writes different JSON, the comparison must report a change, and must report a
 * request change exactly when the leaf is under {@code httpRequest}.
 */
public class ExpectationDefinitionEqualityTest {

    private static final String END_DATE = "/timeToLive/endDate";
    private static final Path CORPUS = Paths.get("../../test-fixtures/expectations");
    private static final ObjectMapper PLAIN = new ObjectMapper();
    private static final ExpectationSerializer SERIALIZER = new ExpectationSerializer(new MockServerLogger(ExpectationDefinitionEqualityTest.class));

    @Test
    public void shouldReportAChangeWhenOnlyAParameterStyleChanges() {
        assertRequestChange(
            new Expectation(request("/q").withQueryStringParameters(param(string("ids").withStyle(ParameterStyle.FORM), "1"))),
            new Expectation(request("/q").withQueryStringParameters(param(string("ids").withStyle(ParameterStyle.PIPE_DELIMITED), "1"))));
        assertRequestChange(
            new Expectation(request("/p/{id}").withPathParameters(param(string("id").withStyle(ParameterStyle.SIMPLE), "1"))),
            new Expectation(request("/p/{id}").withPathParameters(param(string("id").withStyle(ParameterStyle.LABEL), "1"))));
        assertRequestChange(
            new Expectation(request("/h").withHeaders(header(string("x-id").withStyle(ParameterStyle.SIMPLE), string("1")))),
            new Expectation(request("/h").withHeaders(header(string("x-id"), string("1")))));
    }

    @Test
    public void shouldReportAChangeWhenOnlyAKeyMatchStyleChanges() {
        assertRequestChange(
            new Expectation(request("/q").withQueryStringParameters(parameters(KeyMatchStyle.SUB_SET))),
            new Expectation(request("/q").withQueryStringParameters(parameters(KeyMatchStyle.MATCHING_KEY))));
        assertRequestChange(
            new Expectation(request("/p/{id}").withPathParameters(parameters(KeyMatchStyle.MATCHING_KEY))),
            new Expectation(request("/p/{id}").withPathParameters(parameters(KeyMatchStyle.SUB_SET))));
        assertRequestChange(
            new Expectation(request("/h").withHeaders(headers(KeyMatchStyle.SUB_SET))),
            new Expectation(request("/h").withHeaders(headers(KeyMatchStyle.MATCHING_KEY))));
    }

    @Test
    public void shouldReportAChangeOutsideTheRequestWithoutARequestChange() {
        ExpectationDefinitionEquality.Comparison comparison = ExpectationDefinitionEquality.compare(
            new Expectation(request("/r")).thenRespond(response("a")).withRateLimit(rateLimit().withName("r").withLimit(1).withWindowMillis(1_000L)),
            new Expectation(request("/r")).thenRespond(response("a")).withRateLimit(rateLimit().withName("r").withLimit(2).withWindowMillis(1_000L)));

        assertThat(comparison.unchanged(), is(false));
        assertThat(comparison.requestChanged(), is(false));
    }

    @Test
    public void shouldReportAChangeWhenOnlyJsonSchemaParameterStylesChange() {
        assertRequestChange(
            new Expectation(request("/b").withBody(jsonSchema("{\"type\":\"object\"}").withParameterStyles(Collections.singletonMap("ids", ParameterStyle.FORM)))),
            new Expectation(request("/b").withBody(jsonSchema("{\"type\":\"object\"}").withParameterStyles(Collections.singletonMap("ids", ParameterStyle.PIPE_DELIMITED)))));
    }

    @Test
    public void shouldReportNoChangeForSeparatelyBuiltIdenticalExpectations() {
        ExpectationDefinitionEquality.Comparison comparison = ExpectationDefinitionEquality.compare(styled(), styled());

        assertThat(comparison.unchanged(), is(true));
        assertThat(comparison.requestChanged(), is(false));
    }

    @Test
    public void shouldKeepTheStoredExpiryOnlyWhenTheUpdateGivesNoEndDate() {
        Expectation stored = SERIALIZER.deserialize(ttlExpectation(", \"endDate\": 4102444800000"));

        assertThat(ExpectationDefinitionEquality.compare(stored, SERIALIZER.deserialize(ttlExpectation(""))).unchanged(), is(true));
        assertThat(ExpectationDefinitionEquality.compare(stored, SERIALIZER.deserialize(ttlExpectation(", \"endDate\": 4102444800000"))).unchanged(), is(true));
        ExpectationDefinitionEquality.Comparison newEndDate = ExpectationDefinitionEquality.compare(stored, SERIALIZER.deserialize(ttlExpectation(", \"endDate\": 4102444800001")));
        assertThat(newEndDate.unchanged(), is(false));
        assertThat(newEndDate.requestChanged(), is(false));
    }

    private static String ttlExpectation(String endDate) {
        return "{\"id\": \"ttl\", \"httpRequest\": {\"path\": \"/ttl\"}, \"httpResponse\": {\"statusCode\": 200}, " +
            "\"timeToLive\": {\"timeUnit\": \"HOURS\", \"timeToLive\": 1" + endDate + "}}";
    }

    @Test
    public void shouldDetectEveryChangeToEveryFieldOfTheCorpusAndOfTheStyles() throws IOException {
        List<String> failures = new ArrayList<>();
        Set<String> changedTopLevelFields = new TreeSet<>();
        int fixtures = 0;
        int checked = 0;
        for (String fixture : fixtureNames()) {
            String json = new String(Files.readAllBytes(CORPUS.resolve(fixture)), StandardCharsets.UTF_8);
            if (deserialiseOrNull(json) == null) {
                continue; // a fixture the schema rejects, which ExpectationFixtureCorpusRoundTripTest accounts for
            }
            fixtures++;
            checked += checkEveryLeaf(fixture, json, failures, changedTopLevelFields);
        }
        checked += checkEveryLeaf("styles", SERIALIZER.serialize(styled()), failures, changedTopLevelFields);

        assertThat(String.join("\n", failures), failures, is(empty()));
        assertThat(fixtures, greaterThan(60));
        assertThat(checked, greaterThan(1_000));
        assertThat("every field an expectation writes is changed by some fixture", missingTopLevelFields(changedTopLevelFields), is(empty()));
    }

    @Test
    public void shouldCompareOpenAPIExpectationsSharingALargeSpecWithoutWritingTheSpec() {
        int operations = 200;
        String spec = largeSpec(1_000);
        List<Expectation> stored = openAPIExpectations(new String(spec.toCharArray()), operations);
        List<Expectation> updated = openAPIExpectations(new String(spec.toCharArray()), operations);
        compareAll(stored, updated);

        long before = allocatedBytes();
        int unchanged = compareAll(stored, updated);
        long bytesPerComparison = (allocatedBytes() - before) / operations;

        assertThat(unchanged, is(operations));
        // writing the request would parse the whole spec twice per comparison, allocating several times its size
        assertThat("bytes allocated per comparison of a " + spec.length() + " character spec", bytesPerComparison, lessThan((long) spec.length() / 10));
    }

    @Test
    public void shouldSkipWritingOnlyRequestsWhoseEqualsCoversEveryFieldTheyWrite() throws IOException {
        Map<Class<? extends RequestDefinition>, SkippedRequestSample> samples = Map.of(
            org.mockserver.model.OpenAPIDefinition.class, new SkippedRequestSample(
                openAPI("{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{}}", "op").withContextPathPrefix("/prefix"),
                org.mockserver.serialization.model.OpenAPIDefinitionDTO.class),
            BinaryRequestDefinition.class, new SkippedRequestSample(
                binaryRequest(new byte[]{1, 2, 3}).withSocketAddress(SocketAddress.socketAddress().withHost("localhost").withPort(1080)),
                org.mockserver.serialization.model.BinaryRequestDefinitionDTO.class),
            org.mockserver.model.DnsRequestDefinition.class, new SkippedRequestSample(
                org.mockserver.model.Not.not(dnsRequest("example.com", DnsRecordType.A).withDnsClass(DnsRecordClass.IN)),
                org.mockserver.serialization.model.DnsRequestDefinitionDTO.class)
        );
        assertThat(samples.keySet(), is(ExpectationDefinitionEquality.EQUALS_COVERS_WRITTEN_REQUEST));
        List<String> failures = new ArrayList<>();
        Set<String> notChangedByAnySample = new TreeSet<>(List.of("not"));
        for (SkippedRequestSample sample : samples.values()) {
            String type = sample.request().getClass().getSimpleName();
            Set<String> unchangedFields = new TreeSet<>();
            for (Field field : sample.dto().getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    unchangedFields.add(field.getName());
                }
            }
            Expectation original = SERIALIZER.deserialize(SERIALIZER.serialize(new Expectation(sample.request()).withId("sample").thenRespond(response("x"))));
            JsonNode written = PLAIN.readTree(SERIALIZER.serialize(original));
            List<String> leaves = new ArrayList<>();
            collectLeaves(written.get("httpRequest"), "/httpRequest", leaves);
            for (String leaf : leaves) {
                for (boolean remove : new boolean[]{false, true}) {
                    JsonNode mutatedTree = mutate(written, leaf, remove);
                    Expectation mutated = mutatedTree == null ? null : deserialiseOrNull(mutatedTree.toString());
                    if (mutated == null || PLAIN.readTree(SERIALIZER.serialize(mutated)).equals(written)) {
                        continue;
                    }
                    if (original.getHttpRequest().equals(mutated.getHttpRequest())) {
                        failures.add(type + " " + (remove ? "removed " : "changed ") + leaf + ": writes differently but is equal");
                    } else {
                        String field = leaf.substring("/httpRequest/".length()).split("/")[0];
                        unchangedFields.remove(field);
                        notChangedByAnySample.remove(field);
                    }
                }
            }
            if (!unchangedFields.isEmpty()) {
                failures.add(type + ": no written change to " + unchangedFields + " was checked against equals");
            }
        }
        if (!notChangedByAnySample.isEmpty()) {
            failures.add("no sample checked a written change to " + notChangedByAnySample);
        }
        assertThat(String.join("\n", failures), failures, is(empty()));
    }

    private record SkippedRequestSample(RequestDefinition request, Class<?> dto) {
    }

    private static int compareAll(List<Expectation> stored, List<Expectation> updated) {
        int unchanged = 0;
        for (int i = 0; i < stored.size(); i++) {
            if (ExpectationDefinitionEquality.compare(stored.get(i), updated.get(i)).unchanged()) {
                unchanged++;
            }
        }
        return unchanged;
    }

    private static List<Expectation> openAPIExpectations(String spec, int operations) {
        List<Expectation> expectations = new ArrayList<>();
        for (int i = 0; i < operations; i++) {
            expectations.add(new Expectation(openAPI(spec, "op" + i)).withId("openapi:op" + i).thenRespond(response("{\"a\":\"x\"}")));
        }
        return expectations;
    }

    private static String largeSpec(int operations) {
        StringBuilder spec = new StringBuilder("{\"openapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"paths\":{");
        for (int i = 0; i < operations; i++) {
            spec.append(i == 0 ? "" : ",").append("\"/p").append(i).append("/{id}\":{\"get\":{\"operationId\":\"op").append(i)
                .append("\",\"parameters\":[{\"name\":\"id\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"string\"}}],")
                .append("\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",")
                .append("\"properties\":{\"a\":{\"type\":\"string\"},\"b\":{\"type\":\"integer\"}}},\"example\":{\"a\":\"x\",\"b\":1}}}}}}}");
        }
        return spec.append("}}").toString();
    }

    private static int checkEveryLeaf(String name, String json, List<String> failures, Set<String> changedTopLevelFields) throws IOException {
        // written once first, so both copies carry the id the server gives an expectation that has none
        String canonical = SERIALIZER.serialize(SERIALIZER.deserialize(json));
        Expectation original = SERIALIZER.deserialize(canonical);
        Expectation again = SERIALIZER.deserialize(canonical);
        if (!ExpectationDefinitionEquality.compare(original, again).unchanged()) {
            failures.add(name + ": two deserialisations of the same JSON were reported as changed");
        }
        JsonNode written = PLAIN.readTree(SERIALIZER.serialize(original));
        List<String> mutations = new ArrayList<>();
        collectLeaves(written, "", mutations);
        int checked = 0;
        for (String leaf : mutations) {
            for (boolean remove : new boolean[]{false, true}) {
                JsonNode mutatedTree = mutate(written, leaf, remove);
                if (mutatedTree == null) {
                    continue;
                }
                Expectation mutated = deserialiseOrNull(mutatedTree.toString());
                if (mutated == null || PLAIN.readTree(SERIALIZER.serialize(mutated)).equals(written)) {
                    continue; // not a valid expectation, or one that writes the same JSON
                }
                checked++;
                String description = name + " " + (remove ? "removed " : "changed ") + leaf;
                ExpectationDefinitionEquality.Comparison comparison = ExpectationDefinitionEquality.compare(original, mutated);
                boolean underRequest = leaf.startsWith("/httpRequest/");
                if (comparison.unchanged() && remove && leaf.equals(END_DATE)) {
                    continue; // an update without endDate keeps the stored expiry, by design
                } else if (comparison.unchanged()) {
                    failures.add(description + ": reported unchanged");
                } else if (comparison.requestChanged() != underRequest) {
                    failures.add(description + ": requestChanged was " + comparison.requestChanged());
                } else {
                    changedTopLevelFields.add(leaf.substring(1).split("/")[0]);
                }
            }
        }
        return checked;
    }

    private static Set<String> missingTopLevelFields(Set<String> changedTopLevelFields) {
        Set<String> missing = new TreeSet<>();
        for (Field field : ExpectationDTO.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                // metadataJson is the written form of metadata, under the same name
                String written = field.getName().equals("metadataJson") ? "metadata" : field.getName();
                if (!changedTopLevelFields.contains(written)) {
                    missing.add(written);
                }
            }
        }
        return missing;
    }

    private static void collectLeaves(JsonNode node, String pointer, List<String> leaves) {
        if (node.isObject()) {
            Iterator<String> names = node.fieldNames();
            while (names.hasNext()) {
                String fieldName = names.next();
                collectLeaves(node.get(fieldName), pointer + "/" + fieldName.replace("~", "~0").replace("/", "~1"), leaves);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectLeaves(node.get(i), pointer + "/" + i, leaves);
            }
        } else if (!pointer.isEmpty()) {
            leaves.add(pointer);
        }
    }

    // a copy of root with the leaf at pointer changed or removed, or null when the leaf has no changed form
    private static JsonNode mutate(JsonNode root, String pointer, boolean remove) {
        JsonNode copy = root.deepCopy();
        int slash = pointer.lastIndexOf('/');
        JsonNode parent = slash == 0 ? copy : copy.at(pointer.substring(0, slash));
        String last = pointer.substring(slash + 1).replace("~1", "/").replace("~0", "~");
        JsonNode leaf = copy.at(pointer);
        JsonNode changed = remove ? null : changedValue(leaf);
        if (!remove && changed == null) {
            return null;
        }
        if (parent instanceof ObjectNode object) {
            if (remove) {
                object.remove(last);
            } else {
                object.set(last, changed);
            }
        } else if (parent instanceof ArrayNode array) {
            if (remove) {
                array.remove(Integer.parseInt(last));
            } else {
                array.set(Integer.parseInt(last), changed);
            }
        }
        return copy;
    }

    private static JsonNode changedValue(JsonNode leaf) {
        if (leaf.isTextual()) {
            return TextNode.valueOf(leaf.textValue() + "x");
        } else if (leaf.isIntegralNumber()) {
            return LongNode.valueOf(leaf.longValue() + 1);
        } else if (leaf.isNumber()) {
            return DoubleNode.valueOf(leaf.doubleValue() + 1);
        } else if (leaf.isBoolean()) {
            return BooleanNode.valueOf(!leaf.booleanValue());
        }
        return null;
    }

    private static Expectation deserialiseOrNull(String json) {
        try {
            return SERIALIZER.deserialize(json);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static List<String> fixtureNames() throws IOException {
        try (Stream<Path> files = Files.list(CORPUS)) {
            return files
                .map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".json") && !name.equals("known-gaps.json"))
                .sorted()
                .collect(Collectors.toList());
        }
    }

    private static void assertRequestChange(Expectation stored, Expectation updated) {
        ExpectationDefinitionEquality.Comparison comparison = ExpectationDefinitionEquality.compare(stored, updated);
        assertThat(comparison.unchanged(), is(false));
        assertThat(comparison.requestChanged(), is(true));
    }

    // sets every parameter style and key match style a request can carry, none of which the corpus sets
    private static Expectation styled() {
        HttpRequest request = request("/styled/{id}")
            .withPathParameters(parameters(KeyMatchStyle.MATCHING_KEY, ParameterStyle.LABEL_EXPLODED))
            .withQueryStringParameters(parameters(KeyMatchStyle.MATCHING_KEY, ParameterStyle.PIPE_DELIMITED))
            .withHeaders(headers(KeyMatchStyle.MATCHING_KEY));
        return new Expectation(request).withId("styled").thenRespond(response("styled"));
    }

    private static Parameters parameters(KeyMatchStyle keyMatchStyle) {
        return parameters(keyMatchStyle, null);
    }

    private static Parameters parameters(KeyMatchStyle keyMatchStyle, ParameterStyle style) {
        Parameters parameters = new Parameters(param(string("id").withStyle(style), "1", "2"));
        parameters.withKeyMatchStyle(keyMatchStyle);
        return parameters;
    }

    private static Headers headers(KeyMatchStyle keyMatchStyle) {
        Headers headers = new Headers(header(string("x-id").withStyle(ParameterStyle.SIMPLE_EXPLODED), string("a")));
        headers.withKeyMatchStyle(keyMatchStyle);
        return headers;
    }
}
