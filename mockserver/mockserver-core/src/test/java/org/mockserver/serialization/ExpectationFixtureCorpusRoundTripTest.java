package org.mockserver.serialization;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.serialization.ExpectationFixtureRepresentationLedger.Diff;
import org.mockserver.serialization.ExpectationFixtureRepresentationLedger.Entry;
import org.mockserver.serialization.ExpectationFixtureRepresentationLedger.Kind;
import org.mockserver.serialization.ExpectationFixtureRepresentationLedger.Proof;
import org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockserver.validator.jsonschema.JsonSchemaExpectationValidator.jsonSchemaExpectationValidator;

/**
 * Puts every fixture of the cross-client corpus ({@code test-fixtures/expectations}) through the path of
 * {@code PUT /mockserver/expectation} then {@code retrieve}: the JSON schema validator,
 * {@link ExpectationSerializer#deserialize} and {@link ExpectationSerializer#serialize}. The re-serialised JSON must
 * equal the fixture except for the differences {@link ExpectationFixtureRepresentationLedger} lists, each of which
 * must still occur and must leave the Java model unchanged when applied to the fixture on its own.
 */
@RunWith(Parameterized.class)
public class ExpectationFixtureCorpusRoundTripTest {

    private static final Path CORPUS = Paths.get("../../test-fixtures/expectations");
    private static final ObjectMapper PLAIN = new ObjectMapper();
    private static final MockServerLogger LOGGER = new MockServerLogger(ExpectationFixtureCorpusRoundTripTest.class);
    private static final ExpectationSerializer SERIALIZER = new ExpectationSerializer(LOGGER);
    private static final JsonSchemaExpectationValidator VALIDATOR = jsonSchemaExpectationValidator(LOGGER);

    private final String fixture;

    public ExpectationFixtureCorpusRoundTripTest(String fixture) {
        this.fixture = fixture;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> fixtures() throws IOException {
        try (Stream<Path> files = Files.list(CORPUS)) {
            List<Object[]> cases = files
                .map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".json") && !name.equals("known-gaps.json"))
                .sorted()
                .map(name -> new Object[]{name})
                .collect(Collectors.toList());
            if (cases.size() < 60) {
                throw new IllegalStateException("expected the full fixture corpus under " + CORPUS.toAbsolutePath() + " but found " + cases.size());
            }
            Set<String> names = cases.stream().map(row -> (String) row[0]).collect(Collectors.toSet());
            for (String name : ExpectationFixtureRepresentationLedger.fixtureNames()) {
                if (!names.contains(name)) {
                    throw new IllegalStateException("the ledger names " + name + ", which is not in the corpus");
                }
            }
            return cases;
        }
    }

    @Test
    public void fixtureIsSchemaValidAndRoundTripsLosslessly() throws IOException {
        String json = new String(Files.readAllBytes(CORPUS.resolve(fixture)), StandardCharsets.UTF_8);

        String schemaErrors = VALIDATOR.isValid(json);
        String rejectionReason = ExpectationFixtureRepresentationLedger.SCHEMA_INVALID.get(fixture);
        if (rejectionReason != null) {
            assertThat("listed as schema-invalid (" + rejectionReason + ") but the validator now accepts it; remove it from the ledger", schemaErrors, not(emptyString()));
            return;
        }
        assertThat("schema validation errors", schemaErrors, is(""));

        Expectation expectation = SERIALIZER.deserialize(json);
        String reserialised = SERIALIZER.serialize(expectation);
        assertThat("the re-serialised expectation is schema-invalid", VALIDATOR.isValid(reserialised), is(""));
        assertThat("the re-serialised expectation is not a fixed point of deserialise then serialise",
            PLAIN.readTree(SERIALIZER.serialize(SERIALIZER.deserialize(reserialised))), is(PLAIN.readTree(reserialised)));

        JsonNode input = PLAIN.readTree(json);
        JsonNode output = PLAIN.readTree(reserialised);
        List<Entry> entries = ExpectationFixtureRepresentationLedger.entriesFor(fixture);
        List<Entry> renames = entries.stream().filter(ExpectationFixtureCorpusRoundTripTest::isRename).collect(Collectors.toList());
        List<Entry> others = entries.stream().filter(entry -> !isRename(entry)).collect(Collectors.toList());

        JsonNode renamed = input.deepCopy();
        for (Entry rename : renames) {
            for (Diff diff : rename.diffs()) {
                assertThat("stale ledger entry " + diff + ": the fixture has no such field, or the server no longer renames it",
                    !input.at(diff.path()).isMissingNode() && !output.at(siblingPath(diff)).isMissingNode() && output.at(diff.path()).isMissingNode(), is(true));
                renamed = apply(renamed, output, diff);
            }
        }

        Set<Diff> actual = new LinkedHashSet<>();
        diff(renamed, output, "", actual);
        List<Entry> globals = ExpectationFixtureRepresentationLedger.GLOBAL.stream()
            .filter(entry -> actual.containsAll(entry.diffs()))
            .collect(Collectors.toList());
        globals.forEach(entry -> entry.diffs().forEach(actual::remove));

        Set<Diff> ledgered = others.stream().flatMap(entry -> entry.diffs().stream()).collect(Collectors.toCollection(LinkedHashSet::new));
        Set<Diff> unexplained = new LinkedHashSet<>(actual);
        unexplained.removeAll(ledgered);
        Set<Diff> stale = new LinkedHashSet<>(ledgered);
        stale.removeAll(actual);
        assertThat("differences between the fixture and the re-serialised expectation that the ledger does not list; fix the data loss, or ledger a representation-only difference:\n" + reserialised, unexplained, is(Set.of()));
        assertThat("ledger entries that no longer occur; remove them", stale, is(Set.of()));

        for (Entry entry : renames) {
            prove(entry, input, output, expectation);
        }
        for (Entry entry : others) {
            prove(entry, renamed, output, expectation);
        }
        for (Entry entry : globals) {
            prove(entry, renamed, output, expectation);
        }
    }

    private static boolean isRename(Entry entry) {
        return entry.diffs().stream().anyMatch(diff -> diff.kind() == Kind.RENAMED);
    }

    private void prove(Entry entry, JsonNode base, JsonNode output, Expectation expectation) throws IOException {
        JsonNode substituted = base.deepCopy();
        for (Diff diff : entry.diffs()) {
            substituted = apply(substituted, output, diff);
        }
        Expectation substitutedExpectation = SERIALIZER.deserialize(PLAIN.writeValueAsString(substituted));
        String message = fixture + ": ledger entry \"" + entry.reason() + "\" is not representation-only, as applying " + entry.diffs() + " to the fixture changes the Java model";
        if (entry.proof() == Proof.MODEL_EQUAL) {
            assertThat(message, substitutedExpectation, is(expectation));
        } else {
            assertThat(message, substitutedExpectation, not(is(expectation)));
            assertThat(message, PLAIN.readTree(SERIALIZER.serialize(substitutedExpectation.withId(expectation.getId()))), is(output));
        }
    }

    private static void diff(JsonNode input, JsonNode output, String path, Set<Diff> diffs) {
        if (input.isObject() && output.isObject()) {
            for (Iterator<String> names = input.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                String child = path + "/" + escape(name);
                if (output.has(name)) {
                    diff(input.get(name), output.get(name), child, diffs);
                } else {
                    diffs.add(new Diff(Kind.DROPPED, child, null));
                }
            }
            for (Iterator<String> names = output.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                if (!input.has(name)) {
                    diffs.add(new Diff(Kind.ADDED, path + "/" + escape(name), null));
                }
            }
        } else if (input.isArray() && output.isArray() && input.size() == output.size()) {
            for (int i = 0; i < input.size(); i++) {
                diff(input.get(i), output.get(i), path + "/" + i, diffs);
            }
        } else if (!sameValue(input, output)) {
            diffs.add(new Diff(Kind.CHANGED, path, null));
        }
    }

    private static boolean sameValue(JsonNode input, JsonNode output) {
        if (input.isNumber() && output.isNumber()) {
            return input.decimalValue().compareTo(output.decimalValue()) == 0;
        }
        return input.equals(output);
    }

    private static String escape(String name) {
        return name.replace("~", "~0").replace("/", "~1");
    }

    private static String unescape(String token) {
        return token.replace("~1", "/").replace("~0", "~");
    }

    private static String siblingPath(Diff rename) {
        return rename.path().substring(0, rename.path().lastIndexOf('/') + 1) + escape(rename.target());
    }

    /**
     * Applies one difference to {@code document}: a DROPPED field is removed, a RENAMED one moved to its new name,
     * and an ADDED or CHANGED one set to the value the server wrote.
     */
    private static JsonNode apply(JsonNode document, JsonNode output, Diff diff) {
        int lastSlash = diff.path().lastIndexOf('/');
        String parentPath = diff.path().substring(0, lastSlash);
        String name = unescape(diff.path().substring(lastSlash + 1));
        JsonNode parent = document.at(parentPath);
        if (parent instanceof ObjectNode parentObject) {
            switch (diff.kind()) {
                case DROPPED -> parentObject.remove(name);
                case RENAMED -> parentObject.set(diff.target(), parentObject.remove(name));
                default -> parentObject.set(name, output.at(diff.path()).deepCopy());
            }
        } else if (parent instanceof ArrayNode parentArray && diff.kind() == Kind.CHANGED) {
            parentArray.set(Integer.parseInt(name), output.at(diff.path()).deepCopy());
        } else {
            throw new IllegalStateException("cannot apply " + diff + " to " + parentPath);
        }
        return document;
    }
}
