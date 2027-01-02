package org.mockserver.error;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.mockserver.configuration.Configuration;
import org.mockserver.configuration.ConfigurationProperties;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.validator.SchemaProblemJson;
import org.mockserver.validator.SchemaProblemReport;
import org.mockserver.validator.SchemaProblems;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.mockserver.character.Character.NEW_LINE;
import static org.mockserver.formatting.StringFormatter.escapeControlCharactersForLog;
import static org.mockserver.formatting.StringFormatter.prefixWithoutSplittingSurrogatePair;
import static org.mockserver.model.HttpResponse.response;

/**
 * One MockServer error, the same object whichever form it is written in: a {@link ErrorKind kind}, a one-line
 * {@code message}, the {@code problems} behind it, and what to do next. Build one with {@link #error} (or
 * {@link #verificationFailed} for a verification report), on the failure path only; every text it holds has been
 * masked, then shortened, then had its control and bidirectional characters escaped, so it is safe to write as it is.
 * <p>
 * Write it with {@link #toResponse(HttpRequest, ErrorForm)}, which chooses {@link #text()} or {@link #json()} from
 * the request's {@code Accept} header; or throw it as a {@link MockServerErrorException}, which the control plane's
 * failure handler writes the same way.
 */
public final class MockServerError {

    public static final int MAX_MESSAGE_CHARACTERS = 500;
    public static final int MAX_VALUE_CHARACTERS = 80;
    public static final int MAX_LOCATION_CHARACTERS = 200;
    public static final int MAX_PROBLEMS = 25;
    public static final int MAX_EXAMPLE_CHARACTERS = 2048;
    /**
     * The longest {@link #text()}, except a verification report's, which keeps its own limits.
     */
    public static final int MAX_TEXT_CHARACTERS = 32 * 1024;

    // a credential after an HTTP authentication scheme; a word or a short value is not taken for one
    private static final Pattern SCHEME_CREDENTIAL = Pattern.compile("(?i)\\b(Bearer|Basic|Digest|Negotiate|Token)(\\s+)([A-Za-z0-9._~+/=-]{8,})");
    private static final String REDACTED_VALUE = "a redacted value";
    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    private static final ObjectWriter PRETTY = ObjectMapperFactory.createObjectMapper(true, false);

    private final ErrorKind kind;
    private final int status;
    private final String message;
    private final List<SchemaProblem> problems;
    private final long problemsNotShown;
    private final boolean problemInMessage;
    private final String fix;
    private final String example;
    private final String excerpt;
    private final String settingName;
    private final String settingValue;
    private final String correlationId;
    private final Map<String, String> fields;
    private final String report;
    private String text;

    private MockServerError(Safe safe, String message, List<SchemaProblem> problems, long problemsNotShown, boolean problemInMessage) {
        this.kind = safe.kind;
        this.status = safe.status;
        this.message = message;
        this.problems = problems;
        this.problemsNotShown = problemsNotShown;
        this.problemInMessage = problemInMessage;
        this.fix = safe.fix;
        this.example = safe.example;
        this.excerpt = safe.excerpt;
        this.settingName = safe.settingName;
        this.settingValue = safe.settingValue;
        this.correlationId = safe.correlationId;
        this.fields = safe.fields;
        this.report = safe.report;
    }

    // the builder's fields once masked, shortened and escaped; build() never changes the builder
    private static final class Safe {
        private ErrorKind kind;
        private int status;
        private String fix;
        private String example;
        private String excerpt;
        private String settingName;
        private String settingValue;
        private String correlationId;
        private Map<String, String> fields = Collections.emptyMap();
        private String report;
    }

    /**
     * Starts an error of {@code kind} whose message begins with {@code summary}; a single problem is added to the
     * message ({@code <summary>: <location>: <problem>}), several are counted ({@code <summary>: N errors}).
     */
    public static Builder error(ErrorKind kind, String summary) {
        return new Builder(kind, summary);
    }

    /**
     * A failed verification: its text is {@code report}, exactly as the verification wrote it apart from escaped control
     * characters, so its first line is unchanged; its message is that line's count sentence.
     */
    public static MockServerError verificationFailed(String report) {
        String escaped = escapeLines(report == null ? "" : report);
        int lineEnd = escaped.indexOf('\n');
        String firstLine = lineEnd < 0 ? escaped : escaped.substring(0, lineEnd);
        int expected = firstLine.indexOf(", expected:<");
        Builder builder = new Builder(ErrorKind.VERIFICATION_FAILED, expected > 0 ? firstLine.substring(0, expected) : firstLine);
        builder.report = escaped;
        return builder.build();
    }

    /**
     * The error for {@code document}, which a schema check rejected: {@code kind} with each problem of {@code report},
     * or {@link ErrorKind#MALFORMED_JSON} when the document is not JSON at all. No credential {@code document} holds
     * (see {@link Credentials#in(String)}) is shown.
     */
    public static MockServerError rejected(ErrorKind kind, String summary, SchemaProblemReport report, String document) {
        List<SchemaProblem> reported = report.getProblems();
        if (reported.size() == 1 && report.getErrorCount() == 1 && reported.get(0).getKind() == SchemaProblem.Kind.NOT_JSON) {
            return new Builder(ErrorKind.MALFORMED_JSON, reported.get(0).getMessage()).build();
        }
        Builder builder = new Builder(kind, summary).credentials(Credentials.in(document));
        if (reported.isEmpty()) {
            builder.problem(SchemaProblem.problem(SchemaProblem.Kind.OTHER, report.text()).build());
        } else {
            builder.problems(reported).problemsNotShown(report.getErrorCount() - reported.size());
        }
        if (report.isStoppedEarly()) {
            builder.fix(kind.fix(report.getErrorCount()) + "; checking stopped early, so there may be more");
        }
        return builder.build();
    }

    /**
     * The error for a body that is not valid JSON: where the parser stopped and why, without its class name.
     */
    public static MockServerError malformedJson(JsonProcessingException exception) {
        return new Builder(ErrorKind.MALFORMED_JSON, SchemaProblems.notJson(exception, SchemaProblems.SHOW_VALUES).getMessage()).build();
    }

    /**
     * This error with {@code correlationId}, the id a fault in MockServer is logged under.
     */
    public MockServerError withCorrelationId(String correlationId) {
        Safe safe = copy();
        safe.correlationId = correlationId == null ? null : escapeControlCharactersForLog(shorten(correlationId, MAX_VALUE_CHARACTERS));
        return new MockServerError(safe, message, problems, problemsNotShown, problemInMessage);
    }

    /**
     * This error with {@code name} in its JSON form only, for a field an earlier release sent with this error, so a
     * caller that reads it still finds it; a field the house format already writes keeps its own value. The value is
     * shortened and escaped, and a credential after an authentication scheme is masked.
     */
    public MockServerError withField(String name, String value) {
        Safe safe = copy();
        Map<String, String> more = new LinkedHashMap<>(fields);
        more.put(Objects.requireNonNull(name, "name"), value == null ? null : escapeControlCharactersForLog(shorten(maskSchemeCredentials(value), MAX_MESSAGE_CHARACTERS)));
        safe.fields = Collections.unmodifiableMap(more);
        return new MockServerError(safe, message, problems, problemsNotShown, problemInMessage);
    }

    private Safe copy() {
        Safe safe = new Safe();
        safe.kind = kind;
        safe.status = status;
        safe.fix = fix;
        safe.example = example;
        safe.excerpt = excerpt;
        safe.settingName = settingName;
        safe.settingValue = settingValue;
        safe.correlationId = correlationId;
        safe.fields = fields;
        safe.report = report;
        return safe;
    }

    public ErrorKind getKind() {
        return kind;
    }

    public int getStatus() {
        return status;
    }

    /**
     * One line: what is wrong, and where when there is one problem.
     */
    public String getMessage() {
        return message;
    }

    public List<SchemaProblem> getProblems() {
        return problems;
    }

    /**
     * How many more problems were found than {@link #getProblems()} lists.
     */
    public long getProblemsNotShown() {
        return problemsNotShown;
    }

    public String getFix() {
        return fix;
    }

    public String getExample() {
        return example;
    }

    /**
     * The line of an inline document where reading it stopped, then a caret under the position on a second line, with
     * credentials masked; null when there is none.
     */
    public String getExcerpt() {
        return excerpt;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    /**
     * The plain-text form: {@link #getMessage()} on the first line, then each problem, the fix, the kind and the docs
     * link; a verification's text is its report.
     */
    public String text() {
        if (text == null) {
            text = report != null ? report : houseText(problems, problemsNotShown);
        }
        return text;
    }

    /**
     * The JSON form: every field this error has, and its {@link #text()} as {@code text}.
     */
    public String json() {
        ObjectNode node = OBJECT_MAPPER.createObjectNode();
        node.put("error", message);
        node.put("message", message);
        node.put("kind", kind.name());
        if (!problems.isEmpty()) {
            node.set("problems", SchemaProblemJson.toJson(OBJECT_MAPPER, problems, UnaryOperator.identity()));
        }
        if (problemsNotShown > 0) {
            node.put("problemsNotShown", problemsNotShown);
        }
        putIfNotNull(node, "fix", fix);
        putIfNotNull(node, "example", example);
        putIfNotNull(node, "excerpt", excerpt);
        if (settingName != null) {
            ObjectNode setting = node.putObject("setting");
            setting.put("name", settingName);
            putIfNotNull(setting, "value", settingValue);
        }
        node.put("docs", kind.docs());
        putIfNotNull(node, "correlationId", correlationId);
        fields.forEach((name, value) -> {
            if (!node.has(name) && !"text".equals(name)) {
                putIfNotNull(node, name, value);
            }
        });
        node.put("text", text());
        try {
            return PRETTY.writeValueAsString(node);
        } catch (Exception serialisationFailure) {
            // a tree of strings and numbers always serialises; the message alone is still valid JSON
            return "{\"error\":\"" + message.replace("\\", "\\\\").replace("\"", "\\\"") + "\",\"kind\":\"" + kind.name() + "\"}";
        }
    }

    /**
     * This error as the response to {@code request}: its status, and the form the request's {@code Accept} header
     * asks for, or {@code endpointForm} when it asks for neither.
     */
    public HttpResponse toResponse(HttpRequest request, ErrorForm endpointForm) {
        ErrorForm form = ErrorForm.negotiate(request, endpointForm);
        return response()
            .withStatusCode(status)
            .withReasonPhrase(HttpResponseStatus.valueOf(status).reasonPhrase())
            .withHeader("content-type", form.contentType())
            .withBody(form == ErrorForm.JSON ? json() : text());
    }

    @Override
    public String toString() {
        return text();
    }

    private String houseText(List<SchemaProblem> shown, long notShown) {
        StringBuilder out = new StringBuilder(message);
        if (problemInMessage) {
            appendHint(out, shown.get(0), "  ");
        } else {
            for (SchemaProblem problem : shown) {
                out.append(NEW_LINE).append(" - ").append(headline(problem));
                appendHint(out, problem, "   ");
            }
            if (notShown > 0) {
                out.append(NEW_LINE).append(" - and ").append(notShown).append(" more not shown");
            }
        }
        if (excerpt != null) {
            out.append(NEW_LINE).append("excerpt:");
            for (String line : excerpt.split("\n", -1)) {
                out.append(NEW_LINE).append("    ").append(line);
            }
        }
        if (fix != null) {
            out.append(NEW_LINE).append("fix: ").append(fix);
        }
        if (example != null) {
            out.append(NEW_LINE).append("example:");
            for (String line : example.split("\n", -1)) {
                out.append(NEW_LINE).append("  ").append(line);
            }
        }
        if (settingName != null) {
            out.append(NEW_LINE).append("setting: ").append(settingName);
            if (settingValue != null) {
                out.append('=').append(settingValue);
            }
        }
        if (correlationId != null) {
            out.append(NEW_LINE).append("correlation id: ").append(correlationId);
        }
        out.append(NEW_LINE).append("kind: ").append(kind.name());
        out.append(NEW_LINE).append("docs: ").append(kind.docs());
        return out.toString();
    }

    private static void appendHint(StringBuilder out, SchemaProblem problem, String indent) {
        if (problem.getHint() != null) {
            out.append(NEW_LINE).append(indent).append("hint: ").append(problem.getHint());
        }
    }

    private static String headline(SchemaProblem problem) {
        StringBuilder line = new StringBuilder();
        if (problem.getLocation() != null) {
            line.append(problem.getLocation()).append(": ");
        }
        line.append(problem.getMessage());
        if (problem.getBranch() != null) {
            line.append(" (").append(problem.getBranch()).append(')');
        }
        return line.toString();
    }

    private static void putIfNotNull(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    // each line escaped on its own, so the report keeps its line breaks and tabs
    private static String escapeLines(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int start = 0;
        while (start <= text.length()) {
            int end = text.indexOf('\n', start);
            String line = end < 0 ? text.substring(start) : text.substring(start, end);
            int tab;
            int from = 0;
            while ((tab = line.indexOf('\t', from)) >= 0) {
                out.append(escapeControlCharactersForLog(line.substring(from, tab))).append('\t');
                from = tab + 1;
            }
            out.append(escapeControlCharactersForLog(line.substring(from)));
            if (end < 0) {
                break;
            }
            out.append('\n');
            start = end + 1;
        }
        return out.toString();
    }

    public static final class Builder {
        private final ErrorKind kind;
        private final String summary;
        private int status;
        private final List<SchemaProblem> problems = new ArrayList<>();
        private long problemsNotShown;
        private String fix;
        private String example;
        private String excerpt;
        private String settingName;
        private String settingValue;
        private String correlationId;
        private String report;
        private UnaryOperator<String> mask = UnaryOperator.identity();
        private Credentials credentials = Credentials.none();
        private UnaryOperator<String> scrubber = UnaryOperator.identity();

        private Builder(ErrorKind kind, String summary) {
            this.kind = Objects.requireNonNull(kind, "kind");
            this.summary = Objects.requireNonNull(summary, "summary");
            this.status = kind.status();
        }

        /**
         * Answers with {@code status}, a 4xx or 5xx, instead of the kind's own.
         */
        public Builder status(int status) {
            if (status < 400 || status > 599) {
                throw new IllegalArgumentException("an error status must be 4xx or 5xx, not " + status);
            }
            this.status = status;
            return this;
        }

        public Builder problem(SchemaProblem problem) {
            problems.add(Objects.requireNonNull(problem, "problem"));
            return this;
        }

        public Builder problems(List<SchemaProblem> problems) {
            for (SchemaProblem problem : problems) {
                problem(problem);
            }
            return this;
        }

        /**
         * Counts problems that were found but are not given, such as those a schema check left out of its report.
         */
        public Builder problemsNotShown(long count) {
            this.problemsNotShown += Math.max(0, count);
            return this;
        }

        /**
         * What to do next; without one, the kind's fix is given unless a problem has a hint.
         */
        public Builder fix(String fix) {
            this.fix = fix;
            return this;
        }

        /**
         * A corrected call that would succeed.
         */
        public Builder example(String example) {
            this.example = example;
            return this;
        }

        /**
         * Quotes line {@code line} of {@code document} with a caret under {@code column} (both from 1), for a document
         * the caller sent inline that could not be parsed; never for one MockServer read from a file or fetched. A long
         * line is cut to the part around the caret. Nothing in the line is masked: when it, or the stretch of the
         * document before it, shows any sign of a credential (with the {@code fixtureBodyRedactFields} of
         * {@code configuration}, or of the static configuration when it is null), no line is quoted at all.
         */
        public Builder excerpt(String document, int line, int column, Configuration configuration) {
            DocumentExcerpt.Result shown = DocumentExcerpt.quietly(document, line, column, Credentials.bodyFields(configuration));
            return shownExcerpt(shown == null ? null : shown.text);
        }

        // an excerpt DocumentExcerpt has already built, or null for none
        Builder shownExcerpt(String excerpt) {
            this.excerpt = excerpt;
            return this;
        }

        /**
         * The setting that governs this error and its current value; a credential setting's value is never shown.
         */
        public Builder setting(String name, String value) {
            this.settingName = Objects.requireNonNull(name, "name");
            this.settingValue = value;
            return this;
        }

        public Builder correlationId(String correlationId) {
            this.correlationId = correlationId;
            return this;
        }

        /**
         * Hides {@code credentials}, such as those {@link Credentials#in(String, org.mockserver.configuration.Configuration)}
         * finds in the document the caller sent: a problem that found one shows {@code a redacted value}, and no text
         * shows one. Give them whenever the error is about a document; several calls add up.
         */
        public Builder credentials(Credentials credentials) {
            this.credentials = this.credentials.and(Objects.requireNonNull(credentials, "credentials"));
            return this;
        }

        /**
         * Also masks with {@code mask}, applied first to every text, for values the producer knows are secret and
         * {@link #credentials} cannot find by name; a {@code null} result hides the whole text. Credentials after an
         * authentication scheme are always masked.
         */
        public Builder mask(UnaryOperator<String> mask) {
            UnaryOperator<String> previous = this.mask;
            this.mask = value -> mask.apply(previous.apply(value));
            return this;
        }

        /**
         * {@code problems} as this builder would show them, each masked, shortened and escaped, with none left out: for
         * a field that lists problems beside the error, such as MCP's {@code validationErrors}, so it never shows what
         * the error hides.
         */
        public List<SchemaProblem> maskedProblems(List<SchemaProblem> problems) {
            scrubber = credentials.scrubber();
            List<SchemaProblem> masked = new ArrayList<>(problems.size());
            for (SchemaProblem problem : problems) {
                masked.add(safe(problem));
            }
            return masked;
        }

        public MockServerError build() {
            scrubber = credentials.scrubber();
            List<SchemaProblem> safeProblems = new ArrayList<>(Math.min(problems.size(), MAX_PROBLEMS));
            long notShown = problemsNotShown;
            for (SchemaProblem problem : problems) {
                if (safeProblems.size() < MAX_PROBLEMS) {
                    safeProblems.add(safe(problem));
                } else {
                    notShown++;
                }
            }
            String safeSummary = line(summary, MAX_MESSAGE_CHARACTERS);
            Safe safe = new Safe();
            safe.kind = kind;
            safe.status = status;
            safe.fix = line(fix, MAX_MESSAGE_CHARACTERS);
            if (safe.fix == null && safeProblems.stream().noneMatch(problem -> problem.getHint() != null)) {
                safe.fix = kind.fix(safeProblems.size() + notShown);
            }
            if (!credentials.isComplete()) {
                String hidden = "the values found are not shown, as the document is too large to check for credentials";
                // the note follows a fix, never stands as one
                String fix = safe.fix != null ? safe.fix : kind.fix(safeProblems.size() + notShown);
                safe.fix = shorten(fix + "; " + hidden, MAX_MESSAGE_CHARACTERS);
            }
            // an example can quote the document, so none is shown when its credentials could not all be found
            safe.example = example == null || !credentials.isComplete() ? null : escapeLines(shorten(maskText(example), MAX_EXAMPLE_CHARACTERS));
            // an excerpt is never masked: one the error's own mask would change is left out
            safe.excerpt = excerpt != null && credentials.isComplete() && maskText(excerpt).equals(excerpt) ? excerpt : null;
            if (settingName != null) {
                safe.settingName = line(settingName, MAX_VALUE_CHARACTERS);
                safe.settingValue = settingValue == null ? null : ConfigurationProperties.isSensitivePropertyName(settingName) ? FixtureRedactor.REDACTED_PLACEHOLDER : value(settingValue);
            }
            safe.correlationId = line(correlationId, MAX_VALUE_CHARACTERS);
            safe.report = report;
            if (report != null) {
                return new MockServerError(safe, safeSummary, Collections.emptyList(), 0, false);
            }
            // drops problems from the end until the text fits
            while (true) {
                boolean single = safeProblems.size() == 1 && notShown == 0;
                long count = safeProblems.size() + notShown;
                String counted = ": " + count + " errors";
                String message = single ? shorten(safeSummary + ": " + headline(safeProblems.get(0)), MAX_MESSAGE_CHARACTERS)
                    : count > 1 ? shorten(safeSummary, MAX_MESSAGE_CHARACTERS - counted.length()) + counted : safeSummary;
                MockServerError error = new MockServerError(safe, message, Collections.unmodifiableList(new ArrayList<>(safeProblems)), notShown, single);
                if (safeProblems.size() <= 1 || error.text().length() <= MAX_TEXT_CHARACTERS) {
                    return error;
                }
                safeProblems.remove(safeProblems.size() - 1);
                notShown++;
            }
        }

        private SchemaProblem safe(SchemaProblem problem) {
            String location = line(problem.getLocation(), MAX_LOCATION_CHARACTERS);
            // a field that is not allowed found its own name, which its location already shows, not the field's value
            boolean fieldName = problem.getKind() == SchemaProblem.Kind.NOT_ALLOWED && problem.getFound() != null && problem.getPointer() != null
                && problem.getPointer().endsWith("/" + problem.getFound().replace("~", "~0").replace("/", "~1"));
            boolean credential = problem.getFound() != null && credentials.covers(fieldName ? null : problem.getPointer(), problem.getFound());
            String message = problem.getMessage();
            if (credential && message != null) {
                // the problem's own wording shows the value it found, perhaps more than once; that is the credential
                message = withEveryOccurrenceHidden(message, problem.getFound());
            }
            return problem.toBuilder()
                .location(location)
                .pointer(line(problem.getPointer(), MAX_LOCATION_CHARACTERS))
                .keyword(line(problem.getKeyword(), MAX_VALUE_CHARACTERS))
                .expected(line(problem.getExpected(), MAX_MESSAGE_CHARACTERS))
                .found(problem.getFound() == null ? null : credential ? REDACTED_VALUE : value(problem.getFound()))
                .branch(line(problem.getBranch(), MAX_VALUE_CHARACTERS), 0)
                .message(Objects.requireNonNullElse(line(message, MAX_MESSAGE_CHARACTERS), ""))
                .hint(line(problem.getHint(), MAX_MESSAGE_CHARACTERS))
                .build();
        }

        // mask, then shorten, then escape: masking first means a cut can never expose part of a secret
        private String line(String text, int maxCharacters) {
            // escaping can lengthen a text, so what is escaped is shortened again, never past the limit
            return text == null ? null : shorten(escapeControlCharactersForLog(shorten(maskText(text), maxCharacters)), maxCharacters);
        }

        // a value longer than the limit is described, so its start, which may be the start of a secret, is not shown
        private String value(String text) {
            String masked = maskText(text);
            return masked.length() > MAX_VALUE_CHARACTERS ? "a value of " + masked.length() + " characters" : escapeControlCharactersForLog(masked);
        }

        // a match inside a longer word or number is a different value, so it is left
        private static String withEveryOccurrenceHidden(String message, String found) {
            if (found.isEmpty()) {
                return message;
            }
            StringBuilder hidden = new StringBuilder(message.length());
            int from = 0;
            for (int at = message.indexOf(found); at >= 0; at = message.indexOf(found, at + 1)) {
                int end = at + found.length();
                boolean bounded = (at == 0 || !Character.isLetterOrDigit(message.charAt(at - 1)) || !Character.isLetterOrDigit(found.charAt(0)))
                    && (end == message.length() || !Character.isLetterOrDigit(message.charAt(end)) || !Character.isLetterOrDigit(found.charAt(found.length() - 1)));
                if (bounded && at >= from) {
                    hidden.append(message, from, at).append(REDACTED_VALUE);
                    from = end;
                }
            }
            return hidden.append(message.substring(from)).toString();
        }

        private String maskText(String text) {
            String masked = mask.apply(text);
            return masked == null ? FixtureRedactor.REDACTED_PLACEHOLDER : maskSchemeCredentials(scrubber.apply(masked));
        }
    }

    static String maskSchemeCredentials(String text) {
        Matcher matcher = SCHEME_CREDENTIAL.matcher(text);
        StringBuilder out = null;
        int last = 0;
        while (matcher.find()) {
            String credential = matcher.group(3);
            if (!looksLikeCredential(credential)) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length());
            }
            out.append(text, last, matcher.start(3)).append(FixtureRedactor.REDACTED_PLACEHOLDER);
            last = matcher.end(3);
        }
        return out == null ? text : out.append(text, last, text.length()).toString();
    }

    // a token carries a digit or punctuation; a run of letters is more likely a word, such as "Basic authentication"
    private static boolean looksLikeCredential(String candidate) {
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (!Character.isLetter(c)) {
                return true;
            }
        }
        return false;
    }

    static String shorten(String text, int maxCharacters) {
        if (text == null || text.length() <= maxCharacters) {
            return text;
        }
        return prefixWithoutSplittingSurrogatePair(text, maxCharacters - 3) + "...";
    }
}
