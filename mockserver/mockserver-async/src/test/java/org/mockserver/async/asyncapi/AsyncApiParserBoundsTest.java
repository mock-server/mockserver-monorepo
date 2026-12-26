package org.mockserver.async.asyncapi;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.Assert.assertThrows;

/**
 * Pins how {@link AsyncApiParser} treats references and hostile document shapes: {@code $ref} chains and escaped
 * pointers resolve, a reference loop terminates, YAML aliases are not expanded, deep nesting is refused, and a
 * document with too many channels or messages is refused with an error naming the limit.
 */
public class AsyncApiParserBoundsTest {

    private final AsyncApiParser parser = new AsyncApiParser();

    @Test
    public void shouldFollowARefThatResolvesToAnotherRef() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 3.0.0\n"
            + "channels:\n"
            + "  alerts:\n"
            + "    messages:\n"
            + "      alert: { $ref: '#/components/messages/Alias' }\n"
            + "components:\n"
            + "  messages:\n"
            + "    Alias: { $ref: '#/components/messages/Alert' }\n"
            + "    Alert:\n"
            + "      payload: { type: object, properties: { level: { type: string, const: high } } }\n");
        assertThat(spec.getChannels().get(0).getPayloadSchema(), is(notNullValue()));
        assertThat(spec.getChannels().get(0).getPayloadSchema().get("properties").has("level"), is(true));
    }

    @Test
    public void shouldDecodeEscapedJsonPointerSegments() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 3.0.0\n"
            + "channels:\n"
            + "  sensors:\n"
            + "    messages:\n"
            + "      reading: { $ref: '#/components/messages/sensor~1temp~0c' }\n"
            + "components:\n"
            + "  messages:\n"
            + "    sensor/temp~c:\n"
            + "      payload: { type: integer }\n");
        assertThat(spec.getChannels().get(0).getPayloadSchema().get("type").asText(), is("integer"));
    }

    @Test(timeout = 10_000)
    public void shouldStopAtARefLoopAndLeaveItUnresolved() throws Exception {
        AsyncApiSpec spec = parser.parse("asyncapi: 3.0.0\n"
            + "channels:\n"
            + "  loop:\n"
            + "    messages:\n"
            + "      m: { $ref: '#/components/messages/A' }\n"
            + "components:\n"
            + "  messages:\n"
            + "    A: { $ref: '#/components/messages/B' }\n"
            + "    B: { $ref: '#/components/messages/A' }\n");
        assertThat(spec.getChannels(), hasSize(1));
        assertThat(spec.getChannels().get(0).getPayloadSchema(), is(nullValue()));
    }

    @Test
    public void shouldStopFollowingARefChainLongerThanTheHopLimit() throws Exception {
        StringBuilder components = new StringBuilder("components:\n  messages:\n");
        for (int i = 0; i < AsyncApiParser.MAX_REF_HOPS + 5; i++) {
            components.append("    M").append(i).append(": { $ref: '#/components/messages/M").append(i + 1).append("' }\n");
        }
        components.append("    M").append(AsyncApiParser.MAX_REF_HOPS + 5).append(": { payload: { type: integer } }\n");
        AsyncApiSpec spec = parser.parse("asyncapi: 3.0.0\nchannels:\n  c:\n    messages:\n      m: { $ref: '#/components/messages/M0' }\n" + components);
        assertThat(spec.getChannels().get(0).getPayloadSchema(), is(nullValue()));
    }

    @Test(timeout = 10_000)
    public void shouldNotExpandYamlAliases() throws Exception {
        // a "billion laughs" document: expanding the aliases would build 10^9 strings
        StringBuilder yaml = new StringBuilder("asyncapi: 2.6.0\nx0: &a0 [lol, lol, lol, lol, lol, lol, lol, lol, lol, lol]\n");
        for (int i = 1; i < 10; i++) {
            yaml.append("x").append(i).append(": &a").append(i).append(" [");
            for (int j = 0; j < 10; j++) {
                yaml.append(j == 0 ? "" : ", ").append("*a").append(i - 1);
            }
            yaml.append("]\n");
        }
        yaml.append("channels:\n  c:\n    publish:\n      message:\n        payload:\n          type: object\n          example: *a9\n");
        AsyncApiSpec spec = parser.parse(yaml.toString());
        // the alias reaches the model as its anchor name, not as the aliased tree
        assertThat(spec.getChannels().get(0).getPayloadExamples().get(0).asText(), is("a9"));
    }

    // the document's own object is one level, so 999 nested arrays reach Jackson's default limit of 1,000
    private static String nested(String prefix, int arrays, String suffix) {
        return prefix + "[".repeat(arrays) + "]".repeat(arrays) + suffix;
    }

    @Test
    public void shouldRefuseJsonNestedDeeperThanTheJacksonDefault() throws Exception {
        parser.parse(nested("{\"asyncapi\":\"2.6.0\",\"x\":", 999, "}"));
        Exception e = assertThrows(Exception.class, () -> parser.parse(nested("{\"asyncapi\":\"2.6.0\",\"x\":", 1_000, "}")));
        assertThat(e.getMessage(), containsString("nesting depth (1001) exceeds the maximum allowed (1000"));
    }

    @Test
    public void shouldRefuseYamlNestedDeeperThanTheJacksonDefault() throws Exception {
        parser.parse(nested("asyncapi: 2.6.0\nx: ", 999, "\n"));
        Exception e = assertThrows(Exception.class, () -> parser.parse(nested("asyncapi: 2.6.0\nx: ", 1_000, "\n")));
        assertThat(e.getMessage(), containsString("nesting depth (1001) exceeds the maximum allowed (1000"));
    }

    @Test
    public void shouldRefuseMoreChannelsThanTheLimit() {
        StringBuilder yaml = new StringBuilder("asyncapi: 2.6.0\nchannels:\n");
        for (int i = 0; i <= AsyncApiParser.MAX_CHANNELS; i++) {
            yaml.append("  c").append(i).append(": {}\n");
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parser.parse(yaml.toString()));
        assertThat(e.getMessage(), allOf(containsString("AsyncApiParser.MAX_CHANNELS"),
            containsString((AsyncApiParser.MAX_CHANNELS + 1) + " channels")));
    }

    @Test
    public void shouldAcceptChannelsUpToTheLimit() throws Exception {
        StringBuilder yaml = new StringBuilder("asyncapi: 2.6.0\nchannels:\n");
        for (int i = 0; i < AsyncApiParser.MAX_CHANNELS; i++) {
            yaml.append("  c").append(i).append(": {}\n");
        }
        assertThat(parser.parse(yaml.toString()).getChannels(), hasSize(AsyncApiParser.MAX_CHANNELS));
    }

    @Test
    public void shouldRefuseMoreMessagesThanTheLimit() {
        StringBuilder yaml = new StringBuilder("asyncapi: 3.0.0\nchannels:\n  c:\n    messages:\n");
        for (int i = 0; i <= AsyncApiParser.MAX_MESSAGES; i++) {
            yaml.append("      m").append(i).append(": { payload: { type: integer } }\n");
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parser.parse(yaml.toString()));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_MESSAGES"));
    }

    @Test(timeout = 30_000)
    public void shouldParseALargeButLegitimateDocumentQuickly() throws Exception {
        long start = System.nanoTime();
        StringBuilder yaml = new StringBuilder("asyncapi: 3.0.0\nchannels:\n");
        for (int i = 0; i < AsyncApiParser.MAX_CHANNELS; i++) {
            yaml.append("  c").append(i).append(":\n    messages:\n      m: { payload: { $ref: '#/components/schemas/S' } }\n");
        }
        yaml.append("components:\n  schemas:\n    S: { type: object, properties: { id: { type: string } } }\n");
        assertThat(parser.parse(yaml.toString()).getChannels(), hasSize(AsyncApiParser.MAX_CHANNELS));
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start), is(lessThan(10L)));
    }

    /** A v3 spec whose payload refers to a definition {@code segments} path segments deep. */
    private static String specWithRefOf(int segments) {
        StringBuilder pointer = new StringBuilder("#/components");
        StringBuilder definition = new StringBuilder();
        for (int i = 1; i < segments; i++) {
            pointer.append("/a");
            definition.append("{\"a\":");
        }
        definition.append("{\"type\":\"boolean\"}").append("}".repeat(segments - 1));
        return "{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{\"c\":{\"address\":\"c\","
            + "\"messages\":{\"m\":{\"payload\":{\"type\":\"object\",\"properties\":{\"w\":{\"$ref\":\"" + pointer + "\"}}}}}}},"
            + "\"components\":" + definition + "}";
    }

    @Test
    public void shouldFollowARefOfTheMostPathSegments() throws Exception {
        AsyncApiSpec spec = parser.parse(specWithRefOf(AsyncApiParser.MAX_REF_POINTER_SEGMENTS));
        assertThat(spec.getChannels().get(0).getPayloadSchema().has("components"), is(true));
    }

    @Test
    public void shouldRefuseARefOfMoreThanTheMostPathSegments() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> parser.parse(specWithRefOf(AsyncApiParser.MAX_REF_POINTER_SEGMENTS + 1)));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_REF_POINTER_SEGMENTS"));
    }

    /**
     * {@code messages} messages, 100 to a channel, each with a payload of its own that refers to one definition
     * {@code depth} objects below {@code components/x}: making each payload self-contained creates its copy plus
     * {@code depth + 2} containers on the way to the definition.
     */
    private static String specGraftingContainers(int messages, int depth) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        String pointer = "#/components/x" + "/a".repeat(depth) + "/z";
        for (int m = 0; m < messages; m++) {
            if (m % 100 == 0) {
                spec.append(m > 0 ? "}}," : "").append("\"c").append(m / 100).append("\":{\"address\":\"c").append(m / 100).append("\",\"messages\":{");
            } else {
                spec.append(',');
            }
            spec.append("\"m").append(m).append("\":{\"payload\":{\"type\":\"object\",\"properties\":{\"w\":{\"$ref\":\"")
                .append(pointer).append("\"}}}}");
        }
        spec.append("}}},\"components\":{\"x\":").append("{\"a\":".repeat(depth)).append("{\"z\":{\"type\":\"boolean\"}}")
            .append("}".repeat(depth)).append("}}");
        return spec.toString();
    }

    // per payload: the copy and its 2 entries, 2 for each of the 23 containers on the way (it and the entry holding
    // it), and the entry holding the definition
    private static final int GRAFTED_PER_PAYLOAD = 3 + 2 * (21 + 2) + 1;

    @Test
    public void shouldGraftUpToTheMostContainers() throws Exception {
        assertThat(AsyncApiParser.MAX_GRAFTED_CONTAINERS % GRAFTED_PER_PAYLOAD, is(0));
        AsyncApiSpec spec = parser.parse(specGraftingContainers(AsyncApiParser.MAX_GRAFTED_CONTAINERS / GRAFTED_PER_PAYLOAD, 21));
        assertThat(spec.getChannels().get(0).getMessages().get(0).getPayloadSchema().at("/components/x" + "/a".repeat(21) + "/z/type").asText(),
            is("boolean"));
    }

    @Test
    public void shouldRefuseOnePayloadPastTheMostContainers() {
        String document = specGraftingContainers(AsyncApiParser.MAX_GRAFTED_CONTAINERS / GRAFTED_PER_PAYLOAD + 1, 21);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parser.parse(document));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_GRAFTED_CONTAINERS"));
    }

    /** Messages whose payloads each reach one definition that refers to {@code width} definitions of one section. */
    private static String specGraftingEntries(int messages, int width) {
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{");
        for (int m = 0; m < messages; m++) {
            if (m % 100 == 0) {
                spec.append(m > 0 ? "}}," : "").append("\"c").append(m / 100).append("\":{\"address\":\"c").append(m / 100).append("\",\"messages\":{");
            } else {
                spec.append(',');
            }
            spec.append("\"m").append(m).append("\":{\"payload\":{\"type\":\"object\",\"properties\":{\"w\":{\"$ref\":\"#/components/schemas/D\"}}}}");
        }
        spec.append("}}},\"components\":{\"schemas\":{\"D\":{\"type\":\"object\",\"properties\":{");
        for (int k = 0; k < width; k++) {
            spec.append(k > 0 ? "," : "").append("\"p").append(k).append("\":{\"$ref\":\"#/components/s/s").append(k).append("\"}");
        }
        spec.append("}}},\"s\":{");
        for (int k = 0; k < width; k++) {
            spec.append(k > 0 ? "," : "").append("\"s").append(k).append("\":{\"type\":\"boolean\"}");
        }
        return spec.append("}}}").toString();
    }

    // per payload: the copy and its 2 entries, components, schemas and s (2 each), and the entry holding each definition
    private static final int ENTRIES_PER_PAYLOAD = 3 + 3 * 2 + 1 + 990;

    @Test
    public void shouldGraftUpToTheMostEntries() throws Exception {
        assertThat(AsyncApiParser.MAX_GRAFTED_CONTAINERS % ENTRIES_PER_PAYLOAD, is(0));
        AsyncApiSpec spec = parser.parse(specGraftingEntries(AsyncApiParser.MAX_GRAFTED_CONTAINERS / ENTRIES_PER_PAYLOAD, 990));
        assertThat(spec.getChannels().get(0).getMessages().get(0).getPayloadSchema().at("/components/s/s989/type").asText(), is("boolean"));
    }

    @Test
    public void shouldRefuseOnePayloadPastTheMostEntries() {
        String document = specGraftingEntries(AsyncApiParser.MAX_GRAFTED_CONTAINERS / ENTRIES_PER_PAYLOAD + 1, 990);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parser.parse(document));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_GRAFTED_CONTAINERS"));
    }

    private static String specWithCorrelationLocationOf(int segments) {
        return "{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},\"channels\":{\"c\":{\"address\":\"c\","
            + "\"messages\":{\"m\":{\"correlationId\":{\"$ref\":\"#/components/correlationIds/id\"},\"payload\":{\"type\":\"object\"}}}}},"
            + "\"components\":{\"correlationIds\":{\"id\":{\"location\":\"$message.payload#" + "/a".repeat(segments) + "\"}}}}";
    }

    private static String specWithCorrelationLocationOfLength(int length) {
        String prefix = "$message.payload#/";
        return specWithCorrelationLocationOf(0).replace("\"$message.payload#\"", "\"" + prefix + "a".repeat(length - prefix.length()) + "\"");
    }

    @Test
    public void shouldKeepTheLongestCorrelationIdLocation() throws Exception {
        AsyncApiSpec spec = parser.parse(specWithCorrelationLocationOfLength(AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH));
        assertThat(spec.getChannels().get(0).getMessages().get(0).getCorrelationIdLocation().length(),
            is(AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH));
    }

    @Test
    public void shouldRefuseACorrelationIdLocationLongerThanTheLongest() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> parser.parse(specWithCorrelationLocationOfLength(AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH + 1)));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_CORRELATION_ID_LOCATION_LENGTH"));
    }

    @Test
    public void shouldKeepACorrelationIdLocationOfTheMostPathSegments() throws Exception {
        AsyncApiSpec spec = parser.parse(specWithCorrelationLocationOf(AsyncApiParser.MAX_REF_POINTER_SEGMENTS));
        assertThat(spec.getChannels().get(0).getMessages().get(0).getCorrelationIdLocation(), endsWith("/a"));
    }

    @Test
    public void shouldRefuseACorrelationIdLocationOfMoreThanTheMostPathSegments() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> parser.parse(specWithCorrelationLocationOf(AsyncApiParser.MAX_REF_POINTER_SEGMENTS + 1)));
        assertThat(e.getMessage(), containsString("correlationId location"));
        assertThat(e.getMessage(), containsString("AsyncApiParser.MAX_REF_POINTER_SEGMENTS"));
    }

    @Test
    public void shouldReportEachUnresolvableRefOnceAndCutIt() throws Exception {
        // 1,000 messages refer to one missing 10,000-character $ref, and 50 more to distinct missing ones
        String missing = "#/components/schemas/" + "q".repeat(10_000);
        StringBuilder spec = new StringBuilder("{\"asyncapi\":\"3.0.0\",\"info\":{\"title\":\"t\",\"version\":\"1\"},"
            + "\"channels\":{\"c0\":{\"address\":\"c0\",\"messages\":{");
        for (int j = 0; j < 1_050; j++) {
            String ref = j < 1_000 ? missing : "#/components/schemas/missing" + j;
            spec.append(j > 0 ? "," : "").append("\"m").append(j).append("\":{\"payload\":{\"$ref\":\"").append(ref).append("\"}}");
        }
        spec.append("}}}}");
        java.util.List<String> warnings = new java.util.ArrayList<>();

        new AsyncApiParser(warnings::add).parse(spec.toString());

        assertThat(warnings.size(), is(AsyncApiParser.MAX_LOGGED_REF_WARNINGS + 1));
        assertThat(warnings.get(0), containsString("...(10021 chars)"));
        assertThat(warnings.get(warnings.size() - 1), containsString("41 more $refs"));
        for (String warning : warnings) {
            assertThat(warning.length(), lessThan(300));
        }
    }
}
