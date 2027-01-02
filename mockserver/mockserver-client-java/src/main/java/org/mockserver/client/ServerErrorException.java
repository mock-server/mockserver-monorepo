package org.mockserver.client;

import com.fasterxml.jackson.databind.JsonNode;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.ObjectMapperFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * An error response from MockServer: the request reached the server and was refused, or failed inside it. The message
 * is the server's own text, unchanged; with a body that is not MockServer's error JSON (an older server, or a proxy in
 * between) the message is the body as it was sent, or an older server's JSON {@code message} or {@code error}. Match on {@link #getKind()} and {@link #getStatus()}, not on the
 * wording, which may improve.
 * <p>
 * It is an {@link IllegalArgumentException}, so code that caught a 400 as one still does; a local argument check
 * throws a plain {@code IllegalArgumentException}, and a failure to reach the server a
 * {@link org.mockserver.httpclient.SocketConnectionException}.
 */
public class ServerErrorException extends ClientException {

    private static final long serialVersionUID = 1L;

    /**
     * The most characters of the message, and of the body, an error keeps; a longer value keeps its start and ends
     * with {@link #TRUNCATED}. A 10.x server bounds its own text far below this; an older server or a proxy may not.
     */
    public static final int MAX_ERROR_BODY = 1024 * 1024;
    static final String TRUNCATED = "\n[truncated by the client]";

    private final int status;
    private final String kind;
    private final transient List<Problem> problems;
    private final String fix;
    private final String body;

    private ServerErrorException(int status, String kind, List<Problem> problems, String fix, String body, String message) {
        super(message);
        this.status = status;
        this.kind = kind;
        this.problems = problems;
        this.fix = fix;
        this.body = body;
    }

    /**
     * The error {@code response} describes. Its message is the JSON body's {@code text} (or, from an older server's
     * JSON, its {@code message} or {@code error}), else the body unchanged, else {@code "HTTP <status>"} for no body.
     */
    public static ServerErrorException from(HttpResponse response) {
        int status = response.getStatusCode() == null ? 0 : response.getStatusCode();
        String body = response.getBodyAsString() == null ? "" : response.getBodyAsString();
        JsonNode json = parse(body);
        String text = json == null ? null : firstString(json, "text", "message", "error");
        String message = text != null ? text : body.isEmpty() ? "HTTP " + status : body;
        List<Problem> problems = new ArrayList<>();
        if (json != null && json.path("problems").isArray()) {
            for (JsonNode problem : json.path("problems")) {
                if (problem.isObject()) {
                    problems.add(new Problem(problem));
                }
            }
        }
        return new ServerErrorException(
            status,
            json == null ? null : string(json, "kind"),
            Collections.unmodifiableList(problems),
            json == null ? null : string(json, "fix"),
            capped(body),
            capped(message)
        );
    }

    /**
     * The server's text for {@code response}: the same as {@code from(response).getMessage()}. A verification report
     * (406) is read this way, so it is the same whether the server answered in text or JSON.
     */
    public static String serverText(HttpResponse response) {
        return from(response).getMessage();
    }

    private static String capped(String value) {
        if (value.length() <= MAX_ERROR_BODY) {
            return value;
        }
        // never keep half of a surrogate pair
        int end = Character.isHighSurrogate(value.charAt(MAX_ERROR_BODY - 1)) ? MAX_ERROR_BODY - 1 : MAX_ERROR_BODY;
        return value.substring(0, end) + TRUNCATED;
    }

    private static JsonNode parse(String body) {
        String trimmed = body.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = ObjectMapperFactory.createObjectMapper().readTree(trimmed);
            return node != null && node.isObject() ? node : null;
        } catch (Exception notJson) {
            return null;
        }
    }

    private static String firstString(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = string(node, field);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String string(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    /**
     * The HTTP status code of the response.
     */
    public int getStatus() {
        return status;
    }

    /**
     * The error's {@code kind}, such as {@code INVALID_EXPECTATION}, or null when the body was not MockServer's error
     * JSON. A newer server may send a kind this client does not know, so treat an unknown kind by its status.
     */
    public String getKind() {
        return kind;
    }

    /**
     * Each problem the server listed, in its order; empty when it listed none.
     */
    public List<Problem> getProblems() {
        return problems == null ? Collections.emptyList() : problems;
    }

    /**
     * What to do about the error, as the server said it, or null.
     */
    public String getFix() {
        return fix;
    }

    /**
     * The response body exactly as the server sent it.
     */
    public String getBody() {
        return body;
    }

    /**
     * One problem in an error: where it is and what is wrong there. Any field may be null.
     */
    public static final class Problem {
        private final String kind;
        private final String schemaType;
        private final String keyword;
        private final String location;
        private final String pointer;
        private final String message;
        private final String hint;
        private final String expected;
        private final String found;

        private Problem(JsonNode node) {
            this.kind = string(node, "kind");
            this.schemaType = string(node, "schemaType");
            this.keyword = string(node, "keyword");
            this.location = string(node, "location");
            this.pointer = string(node, "pointer");
            this.message = string(node, "message");
            this.hint = string(node, "hint");
            this.expected = string(node, "expected");
            this.found = string(node, "found");
        }

        public String getKind() {
            return kind;
        }

        /**
         * The kind of schema the problem was found by, such as {@code JSON_SCHEMA}, or null.
         */
        public String getSchemaType() {
            return schemaType;
        }

        /**
         * The schema keyword that failed, such as {@code required}, or null.
         */
        public String getKeyword() {
            return keyword;
        }

        public String getLocation() {
            return location;
        }

        public String getPointer() {
            return pointer;
        }

        public String getMessage() {
            return message;
        }

        public String getHint() {
            return hint;
        }

        public String getExpected() {
            return expected;
        }

        public String getFound() {
            return found;
        }

        @Override
        public String toString() {
            return (location == null ? "" : location + ": ") + (message == null ? "" : message);
        }
    }
}
