package org.mockserver.error;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.fixture.SensitiveValueMatcher;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblems;

import java.util.*;
import java.util.function.UnaryOperator;

/**
 * The credentials in a document a caller sent, found by name: the value of a credential header, query parameter or
 * body field (such as {@code Authorization}, {@code api_key} or a {@code fixtureBodyRedactFields} field), in the
 * object form ({@code {"Authorization": [...]}}) or the list form ({@code [{"name": "Authorization", "values": [...]}]}),
 * and every cookie value. Give them to {@link MockServerError.Builder#credentials(Credentials)} so no text of the error
 * shows them, whatever its position or type. Immutable, so it may be shared.
 */
public final class Credentials {

    private static final Credentials NONE = new Credentials(Collections.emptySet(), Collections.emptySet(), true);
    private static final int MAX_NODES = 100_000;
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // a matcher's own words, which a credential matcher may use, such as {"schema": {"type": "string"}}
    private static final Set<String> SCHEMA_WORDS = Set.of("array", "boolean", "integer", "null", "number", "object", "string");

    private final Set<String> pointers;
    private final Set<String> values;
    private final boolean complete;

    private Credentials(Set<String> pointers, Set<String> values, boolean complete) {
        this.pointers = pointers;
        this.values = values;
        this.complete = complete;
    }

    public static Credentials none() {
        return NONE;
    }

    /**
     * The credentials in {@code json}, with the {@code fixtureBodyRedactFields} of the static configuration; none when
     * it is not JSON, as then no value of it is shown.
     */
    public static Credentials in(String json) {
        return in(json, null);
    }

    /**
     * As {@link #in(String)}, with the {@code fixtureBodyRedactFields} of {@code configuration} when it is not null.
     */
    public static Credentials in(String json, Configuration configuration) {
        if (json == null || json.isBlank()) {
            return NONE;
        }
        try {
            return in(OBJECT_MAPPER.readTree(json), configuration);
        } catch (Exception notJson) {
            return NONE;
        }
    }

    public static Credentials in(JsonNode document) {
        return in(document, null);
    }

    /**
     * The credentials in {@code document}. One too large to search in full, past {@value #MAX_NODES} nodes, hides every
     * value a problem shows, as a credential could be anywhere in what was not searched.
     */
    public static Credentials in(JsonNode document, Configuration configuration) {
        if (document == null) {
            return NONE;
        }
        Walk walk = new Walk(bodyFields(configuration));
        walk.visit(document, "", false);
        boolean complete = walk.nodes <= MAX_NODES;
        return complete && walk.pointers.isEmpty() && walk.values.isEmpty() ? NONE : new Credentials(walk.pointers, walk.values, complete);
    }

    /**
     * Values known to be secret, such as a credential setting's value.
     */
    public static Credentials of(Collection<String> secretValues) {
        Set<String> values = new HashSet<>();
        for (String value : secretValues) {
            if (value != null && !value.isEmpty()) {
                values.add(value);
            }
        }
        return values.isEmpty() ? NONE : new Credentials(Collections.emptySet(), values, true);
    }

    boolean isEmpty() {
        return complete && pointers.isEmpty() && values.isEmpty();
    }

    /**
     * The JSON pointers of the credentials found by name, each the root of a value to hide.
     */
    Set<String> pointers() {
        return Collections.unmodifiableSet(pointers);
    }

    /**
     * Whether {@code name}, a header, parameter, cookie or body field name, names a credential: a default credential
     * name, or one of {@code bodyFields}, a case-insensitive set from {@link #bodyFields}.
     */
    static boolean isCredentialName(String name, Set<String> bodyFields) {
        return name != null && (SchemaProblems.redactorFor(name) == SchemaProblems.HIDE_VALUES || bodyFields.contains(name));
    }

    /**
     * The {@code fixtureBodyRedactFields} of {@code configuration}, or of the static configuration when it is null.
     */
    static Set<String> bodyFields(Configuration configuration) {
        Set<String> bodyFields = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        bodyFields.addAll(FixtureRedactor.parseBodyRedactFields(configuration != null ? configuration.fixtureBodyRedactFields() : ConfigurationProperties.fixtureBodyRedactFields()));
        return bodyFields;
    }

    /**
     * False when the document was too large to search in full, so no value from it may be shown.
     */
    public boolean isComplete() {
        return complete;
    }

    Credentials and(Credentials other) {
        if (other.isEmpty()) {
            return this;
        }
        if (isEmpty()) {
            return other;
        }
        Set<String> allPointers = new HashSet<>(pointers);
        allPointers.addAll(other.pointers);
        Set<String> allValues = new HashSet<>(values);
        allValues.addAll(other.values);
        return new Credentials(allPointers, allValues, complete && other.complete);
    }

    /**
     * Whether the value at JSON pointer {@code pointer}, or {@code found} as a problem shows it, must be hidden: it is
     * a credential, or the search for credentials did not finish.
     */
    boolean covers(String pointer, String found) {
        if (!complete) {
            return true;
        }
        if (pointer != null) {
            for (String credential : pointers) {
                if (pointer.equals(credential) || pointer.startsWith(credential + "/")) {
                    return true;
                }
            }
        }
        if (found != null) {
            String unquoted = found.length() >= 2 && found.startsWith("\"") && found.endsWith("\"") ? found.substring(1, found.length() - 1) : found;
            return values.contains(unquoted) || values.contains(found);
        }
        return false;
    }

    /**
     * A new scrubber for one error's texts, which replaces each credential value of at least
     * {@value FixtureRedactor#MIN_SCRUBBED_VALUE_LENGTH} characters; a shorter one is hidden only where a problem found
     * it, as searching free text for it would mask ordinary words. Each call makes its own, so one {@code Credentials}
     * may be shared.
     */
    UnaryOperator<String> scrubber() {
        if (values.isEmpty()) {
            return UnaryOperator.identity();
        }
        List<String> searched = new ArrayList<>();
        for (String value : values) {
            if (value.length() >= FixtureRedactor.MIN_SCRUBBED_VALUE_LENGTH && value.length() <= SensitiveValueMatcher.MAX_VALUE_LENGTH) {
                searched.add(value);
                String escaped = new String(JsonStringEncoder.getInstance().quoteAsString(value));
                if (!escaped.equals(value)) {
                    searched.add(escaped);
                }
            }
        }
        SensitiveValueMatcher matcher = SensitiveValueMatcher.of(searched);
        return text -> text == null ? null : matcher.scrub(text);
    }

    private static final class Walk {
        private final Set<String> bodyFields;
        private final Set<String> pointers = new HashSet<>();
        private final Set<String> values = new HashSet<>();
        private int nodes;

        private Walk(Set<String> bodyFields) {
            this.bodyFields = bodyFields;
        }

        private boolean isCredentialName(String name) {
            return Credentials.isCredentialName(name, bodyFields);
        }

        private void visit(JsonNode node, String pointer, boolean credential) {
            if (++nodes > MAX_NODES) {
                return;
            }
            if (credential) {
                pointers.add(pointer);
                collect(node, false);
                return;
            }
            if (node.isObject()) {
                JsonNode name = node.get("name");
                boolean namedCredential = name != null && name.isTextual() && isCredentialName(name.asText());
                Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String key = field.getKey();
                    String child = pointer + "/" + escape(key);
                    if ("cookies".equalsIgnoreCase(key)) {
                        visitCookies(field.getValue(), child);
                    } else {
                        visit(field.getValue(), child, isCredentialName(key) || namedCredential && !"name".equals(key));
                    }
                }
            } else if (node.isArray()) {
                for (int i = 0; i < node.size(); i++) {
                    visit(node.get(i), pointer + "/" + i, false);
                }
            }
        }

        // every cookie value is a credential; a cookie's name is not
        private void visitCookies(JsonNode cookies, String pointer) {
            if (cookies.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = cookies.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    visit(field.getValue(), pointer + "/" + escape(field.getKey()), true);
                }
            } else if (cookies.isArray()) {
                for (int i = 0; i < cookies.size() && nodes <= MAX_NODES; i++) {
                    JsonNode cookie = cookies.get(i);
                    String entry = pointer + "/" + i;
                    if (cookie.isObject()) {
                        nodes++;
                        Iterator<Map.Entry<String, JsonNode>> fields = cookie.fields();
                        while (fields.hasNext()) {
                            Map.Entry<String, JsonNode> field = fields.next();
                            visit(field.getValue(), entry + "/" + escape(field.getKey()), !"name".equals(field.getKey()));
                        }
                    } else {
                        visit(cookie, entry, true);
                    }
                }
            } else {
                visit(cookies, pointer, true);
            }
        }

        // the value of a credential, less the words a matcher uses around it, which are searched for in no text
        private void collect(JsonNode node, boolean matcherWords) {
            if (++nodes > MAX_NODES) {
                return;
            }
            if (node.isValueNode()) {
                if (node.isBoolean() || node.isNull() || matcherWords || node.isTextual() && SCHEMA_WORDS.contains(node.asText())) {
                    return;
                }
                String text = node.asText();
                if (!text.isEmpty()) {
                    values.add(text);
                }
            } else if (node.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    collect(field.getValue(), matcherWords || "schema".equals(field.getKey()));
                }
            } else {
                for (JsonNode child : node) {
                    collect(child, matcherWords);
                }
            }
        }

        private static String escape(String key) {
            return key.replace("~", "~0").replace("/", "~1");
        }
    }
}
