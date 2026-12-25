package org.mockserver.serialization;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The differences between a corpus fixture and its re-serialised form that are representation-only: the Java model
 * holds the same value but writes it another way, or omits a default. {@link ExpectationFixtureCorpusRoundTripTest}
 * fails when an entry stops occurring, and proves each one by applying it alone to the fixture and checking the
 * deserialised {@link org.mockserver.mock.Expectation} is unchanged. Data loss must be fixed, never listed here.
 */
final class ExpectationFixtureRepresentationLedger {

    enum Kind {DROPPED, ADDED, CHANGED, RENAMED}

    enum Proof {
        /** the fixture with the entry applied deserialises to an equal Expectation */
        MODEL_EQUAL,
        /** the two Expectations differ only in text the model keeps as given, so both write the same JSON */
        SAME_WRITTEN_FORM
    }

    /**
     * @param path   a JSON pointer into the fixture
     * @param target for {@link Kind#RENAMED}, the name the server writes the field under; otherwise {@code null}
     */
    record Diff(Kind kind, String path, String target) {
        @Override
        public String toString() {
            return kind + " " + path + (target != null ? " -> " + target : "");
        }
    }

    record Entry(String fixture, String reason, Proof proof, List<Diff> diffs) {
    }

    /** fixtures the schema rejects, with the reason; the test fails once the schema accepts one */
    static final Map<String, String> SCHEMA_INVALID = Map.of(
        "action_dns_response.json", "its NS authority record is not in the dnsRecord type enum, as test-fixtures/README.md says"
    );

    /** differences any fixture may show; each is still proven for every fixture it occurs in */
    static final List<Entry> GLOBAL = List.of(
        new Entry("*", "the server gives every expectation an id when it is added", Proof.MODEL_EQUAL, List.of(added("/id"))),
        new Entry("*", "the default priority 0 is always written", Proof.MODEL_EQUAL, List.of(added("/priority"))),
        new Entry("*", "the default times {unlimited:true} is always written", Proof.MODEL_EQUAL, List.of(added("/times"))),
        new Entry("*", "the default timeToLive {unlimited:true} is always written", Proof.MODEL_EQUAL, List.of(added("/timeToLive")))
    );

    private static final String PRIMARY_FALSE = "primary:false is the default for an action and is not written";
    private static final String RAW_BYTES = "a text body with a known charset is also written as its rawBytes, which re-encode the same text";

    private static final List<Entry> ENTRIES = List.of(
        entry("action_binary_response.json", PRIMARY_FALSE, dropped("/binaryResponse/primary")),
        entry("action_dns_response_secondary.json", PRIMARY_FALSE, dropped("/dnsResponse/primary")),
        entry("action_error_stream_reset.json", PRIMARY_FALSE, dropped("/httpError/primary")),
        entry("action_forward_class_callback_secondary.json", PRIMARY_FALSE, dropped("/httpForwardClassCallback/primary")),
        entry("action_forward_fallback_status_only.json", PRIMARY_FALSE, dropped("/httpForwardWithFallback/primary")),
        entry("action_forward_object_callback_secondary.json", PRIMARY_FALSE, dropped("/httpForwardObjectCallback/primary")),
        entry("action_forward_override_modifiers.json", PRIMARY_FALSE, dropped("/httpOverrideForwardedRequest/primary")),
        entry("action_forward_secondary.json", PRIMARY_FALSE, dropped("/httpForward/primary")),
        entry("action_forward_template_file.json", PRIMARY_FALSE, dropped("/httpForwardTemplate/primary")),
        entry("action_forward_validate_response_only.json", PRIMARY_FALSE, dropped("/httpForwardValidateAction/primary")),
        entry("action_grpc_bidi_keep_open.json", PRIMARY_FALSE, dropped("/grpcBidiResponse/primary")),
        entry("action_grpc_stream.json", PRIMARY_FALSE, dropped("/grpcStreamResponse/primary")),
        entry("action_llm_embedding_rerank.json", PRIMARY_FALSE, dropped("/httpLlmResponse/primary")),
        entry("action_response_class_callback_secondary.json", PRIMARY_FALSE, dropped("/httpResponseClassCallback/primary")),
        entry("action_response_generated.json", PRIMARY_FALSE, dropped("/httpResponse/primary")),
        entry("action_response_object_callback_secondary.json", PRIMARY_FALSE, dropped("/httpResponseObjectCallback/primary")),
        entry("action_response_template_mustache.json", PRIMARY_FALSE, dropped("/httpResponseTemplate/primary")),
        entry("action_sse.json", PRIMARY_FALSE, dropped("/httpSseResponse/primary")),
        entry("action_websocket.json", PRIMARY_FALSE, dropped("/httpWebSocketResponse/primary")),
        entry("action_forward_override.json", "httpRequest and httpResponse are the legacy names of an override's requestOverride "
                + "and responseOverride; the schema accepts one pair or the other, so they are renamed together",
            renamed("/httpOverrideForwardedRequest/httpRequest", "requestOverride"),
            renamed("/httpOverrideForwardedRequest/httpResponse", "responseOverride")),
        entry("action_forward_override.json", "a socketAddress with scheme HTTPS makes the request secure, which is then written",
            added("/httpOverrideForwardedRequest/requestOverride/secure")),
        entry("matcher_body_allof.json", RAW_BYTES, added("/httpRequest/body/bodyAllOf/0/rawBytes")),
        entry("matcher_body_xml.json", RAW_BYTES, added("/httpRequest/body/rawBytes")),
        entry("response_static_full.json", RAW_BYTES, added("/httpRequest/body/rawBytes")),
        entry("response_static_full.json", "times unlimited:false is the default once remainingTimes is given", dropped("/times/unlimited")),
        entry("response_static_full.json", "timeToLive unlimited:false is the default once timeToLive is given", dropped("/timeToLive/unlimited")),
        new Entry("matcher_body_json_strict.json", "a JSON body given as a JSON string is written as the JSON value; "
            + "the model keeps the text as given, so only its whitespace differs", Proof.SAME_WRITTEN_FORM, List.of(changed("/httpRequest/body/json"))),
        entry("matcher_request_jwt.json", "Bearer is the default JWT scheme and is not written", dropped("/httpRequest/jwt/scheme")),
        entry("matcher_request_key_match_style.json", "SUB_SET is the default keyMatchStyle and is not written",
            dropped("/httpRequest/queryStringParameters/keyMatchStyle")),
        entry("matcher_request_literal_not.json", "the nottable object form {not:true,value:X} is written as its string form !X",
            changed("/httpRequest/method"), changed("/httpRequest/headers/X-Negated/0")),
        entry("top_scenario.json", "the schema accepts timestamp so log output can be loaded as an expectation; the model ignores it",
            dropped("/timestamp"))
    );

    private ExpectationFixtureRepresentationLedger() {
    }

    static List<Entry> entriesFor(String fixture) {
        return ENTRIES.stream().filter(entry -> entry.fixture().equals(fixture)).collect(Collectors.toList());
    }

    static Set<String> fixtureNames() {
        Set<String> names = new TreeSet<>(SCHEMA_INVALID.keySet());
        ENTRIES.forEach(entry -> names.add(entry.fixture()));
        return names;
    }

    private static Entry entry(String fixture, String reason, Diff... diffs) {
        return new Entry(fixture, reason, Proof.MODEL_EQUAL, Arrays.asList(diffs));
    }

    private static Diff dropped(String path) {
        return new Diff(Kind.DROPPED, path, null);
    }

    private static Diff added(String path) {
        return new Diff(Kind.ADDED, path, null);
    }

    private static Diff changed(String path) {
        return new Diff(Kind.CHANGED, path, null);
    }

    private static Diff renamed(String path, String target) {
        return new Diff(Kind.RENAMED, path, target);
    }
}
