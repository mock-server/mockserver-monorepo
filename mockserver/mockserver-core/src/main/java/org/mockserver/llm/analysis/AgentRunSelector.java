package org.mockserver.llm.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.model.Cookie;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.KeyToMultiValue;
import org.mockserver.model.NottableString;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Names one agent run: the recorded requests whose header, query parameter or cookie {@code name} carries exactly
 * {@code value}. The value is compared literally, never as a regex; a header name is compared ignoring case, as HTTP
 * does, and a query parameter or cookie name exactly.
 */
public final class AgentRunSelector {

    public enum Source {
        HEADER("header"),
        QUERY_PARAMETER("queryParameter"),
        COOKIE("cookie");

        private final String jsonName;

        Source(String jsonName) {
            this.jsonName = jsonName;
        }

        public String jsonName() {
            return jsonName;
        }

        static Source fromJson(String text) {
            for (Source source : values()) {
                if (source.jsonName.equalsIgnoreCase(text)) {
                    return source;
                }
            }
            return null;
        }
    }

    private final Source source;
    private final String name;
    private final String value;

    public AgentRunSelector(Source source, String name, String value) {
        this.source = Objects.requireNonNull(source, "source");
        this.name = requireText(name, "name");
        this.value = requireText(value, "value");
    }

    private static String requireText(String text, String field) {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("run." + field + " is required and must not be blank");
        }
        return text;
    }

    /**
     * Reads {@code {"source": "header|queryParameter|cookie", "name": ..., "value": ...}}.
     *
     * @param location where the object is in the request, such as {@code $.run}, for the error message
     * @throws IllegalArgumentException when a field is missing, blank, of the wrong type or unknown
     */
    public static AgentRunSelector fromJson(JsonNode node, String location) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException(location + " must be an object with source, name and value");
        }
        for (Iterator<String> fields = node.fieldNames(); fields.hasNext(); ) {
            String field = fields.next();
            if (!"source".equals(field) && !"name".equals(field) && !"value".equals(field)) {
                throw new IllegalArgumentException(location + " has unknown field '" + field + "'; it takes source, name and value");
            }
        }
        String sourceText = text(node, "source", location);
        Source source = Source.fromJson(sourceText);
        if (source == null) {
            throw new IllegalArgumentException(location + ".source must be one of: header, queryParameter, cookie");
        }
        return new AgentRunSelector(source, text(node, "name", location), text(node, "value", location));
    }

    private static String text(JsonNode node, String field, String location) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().trim().isEmpty()) {
            throw new IllegalArgumentException(location + "." + field + " is required and must be a non-blank string");
        }
        return value.asText();
    }

    public Source getSource() {
        return source;
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    /**
     * Whether the request carries this run's value, exactly, under this run's name.
     */
    public boolean matches(HttpRequest request) {
        if (request == null) {
            return false;
        }
        switch (source) {
            case HEADER:
                return anyMultiValue(request.getHeaderList(), true);
            case QUERY_PARAMETER:
                return anyMultiValue(request.getQueryStringParameterList(), false);
            case COOKIE:
                List<Cookie> cookies = request.getCookieList();
                if (cookies != null) {
                    for (Cookie cookie : cookies) {
                        if (literal(cookie.getName(), name, false) && literal(cookie.getValue(), value, false)) {
                            return true;
                        }
                    }
                }
                return false;
            default:
                return false;
        }
    }

    private boolean anyMultiValue(List<? extends KeyToMultiValue> entries, boolean ignoreNameCase) {
        if (entries == null) {
            return false;
        }
        for (KeyToMultiValue entry : entries) {
            if (!literal(entry.getName(), name, ignoreNameCase)) {
                continue;
            }
            List<NottableString> values = entry.getValues();
            if (values != null) {
                for (NottableString candidate : values) {
                    if (literal(candidate, value, false)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean literal(NottableString recorded, String expected, boolean ignoreCase) {
        if (recorded == null || recorded.isNot() || recorded.getValue() == null) {
            return false;
        }
        return ignoreCase ? recorded.getValue().equalsIgnoreCase(expected) : recorded.getValue().equals(expected);
    }

    /**
     * Whether the value is a credential, so it is never shown: a cookie, or a header or query parameter that
     * {@link FixtureRedactor} masks by default, such as {@code Authorization} or {@code x-api-key}.
     */
    public boolean isCredential() {
        switch (source) {
            case HEADER:
                return containsIgnoringCase(FixtureRedactor.defaultSensitiveHeaders(), name);
            case QUERY_PARAMETER:
                return containsIgnoringCase(FixtureRedactor.defaultSensitiveQueryParams(), name);
            default:
                return true;
        }
    }

    private static boolean containsIgnoringCase(Iterable<String> names, String candidate) {
        String lower = candidate.toLowerCase(Locale.ROOT);
        for (String known : names) {
            if (known.toLowerCase(Locale.ROOT).equals(lower)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The run as JSON for a result: a credential's value is replaced by {@value FixtureRedactor#REDACTED_PLACEHOLDER},
     * and every other text passed through {@code scrub}.
     */
    public ObjectNode toJson(ObjectMapper objectMapper, UnaryOperator<String> scrub) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("source", source.jsonName());
        node.put("name", scrub.apply(name));
        node.put("value", isCredential() ? FixtureRedactor.REDACTED_PLACEHOLDER : scrub.apply(value));
        return node;
    }

    @Override
    public String toString() {
        return source.jsonName() + " " + name;
    }
}
