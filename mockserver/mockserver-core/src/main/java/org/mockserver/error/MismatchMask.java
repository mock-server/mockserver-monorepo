package org.mockserver.error;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.mockserver.configuration.Configuration;
import org.mockserver.fixture.FixtureRedactor;
import org.mockserver.fixture.SensitiveValueMatcher;
import org.mockserver.log.model.LogEntry;
import org.mockserver.matchers.MatchDifference;
import org.mockserver.mock.Expectation;
import org.mockserver.model.*;
import org.mockserver.serialization.ObjectMapperFactory;
import org.mockserver.validator.SchemaProblem;
import org.mockserver.xml.StringToXmlDocumentParser;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

/**
 * How a mismatch report (the verification failure, the opt-in 404 diagnostic) shows the differences of the real match:
 * each reason, schema problem and count stays the match's, and only where a value is printed is a credential hidden.
 * Credentials are found by name in the documents the match compared, as {@link Credentials} finds them: the credential
 * headers, query and path parameters, every cookie, and the {@code fixtureBodyRedactFields} body fields of JSON, form
 * and XML bodies. A schema problem at or under one of them, or whose value holds one, reads {@value #MASKED_PROBLEM},
 * with no count, format or value. One per report: not thread-safe.
 */
public final class MismatchMask implements MatchDifference.ShownValues {

    public static final String MASKED_PROBLEM = "differs (value masked)";
    public static final String VALUES_MASKED = "differs (values masked)";
    public static final String BODY_NOT_CHECKED = "differs (not shown, as it could not be checked for credentials)";
    public static final String MASKED_TEXT = "(value masked)";

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // the problems whose text comes from the schema or the document's structure, never from a value
    private static final Set<SchemaProblem.Kind> STRUCTURAL_KINDS = EnumSet.of(SchemaProblem.Kind.REQUIRED, SchemaProblem.Kind.UNDECIDED, SchemaProblem.Kind.SCHEMA_INVALID, SchemaProblem.Kind.NOT_JSON, SchemaProblem.Kind.NOT_XML);
    private static final Pattern XML_POSITION = Pattern.compile("^line \\d+, column \\d+");
    private static final Pattern XML_NAME = Pattern.compile("(?:<([^<>]+)>|attribute (\\S+))");
    private static final Pattern WORD = Pattern.compile("[^\\w-]+");
    // text longer than this is not searched for the values it shows, and is masked whole
    private static final int MAX_SCANNED_LENGTH = 262_144;
    private static final int MAX_NAME_LENGTH = 256;
    private static final int MAX_DECODINGS = 2;

    private final Configuration configuration;
    private final Set<String> bodyFields;
    // at least FixtureRedactor.MIN_SCRUBBED_VALUE_LENGTH characters: hidden wherever they appear
    private final Set<String> scrubbedValues = new LinkedHashSet<>();
    // shorter, or a short cookie value: hidden only in the field they come from, as free text holds them by chance
    private final Map<MatchDifference.Field, Set<String>> fieldValues = new EnumMap<>(MatchDifference.Field.class);
    // a regex, JSON path or XPath body that names a credential field compares it with values this cannot pick out
    private final Set<String> maskedExpressions = new LinkedHashSet<>();
    private final JsonNode receivedBody;
    private final Credentials receivedBodyCredentials;
    private final boolean bodyUnchecked;
    private boolean xmlHoldsCredential;
    // the form content type of a document compared, so a body given as text, such as a string matcher's, is read as a form too
    private final String formType;
    private SensitiveValueMatcher matcher;

    private MismatchMask(Configuration configuration, List<Object> documents, Object received) {
        this.configuration = configuration;
        this.bodyFields = Credentials.bodyFields(configuration);
        FixtureRedactor redactor = LogEntry.errorBodyRedactor(configuration);
        this.formType = formType(documents);
        boolean unchecked = false;
        for (Object document : documents) {
            if (document instanceof HttpRequest) {
                HttpRequest request = (HttpRequest) document;
                addHeaders(request.getHeaderList());
                addCookies(request.getCookieList());
                addParameters(MatchDifference.Field.QUERY_PARAMETERS, request.getQueryStringParameterList());
                addParameters(MatchDifference.Field.PATH_PARAMETERS, request.getPathParameterList());
                if (request.getMaskedCredentialValues() != null) {
                    request.getMaskedCredentialValues().forEach(value -> add(MatchDifference.Field.BODY, value));
                }
                unchecked |= addBody(redactor, request.getBody(), request.getFirstHeader("Content-Type"), true);
            } else if (document instanceof HttpResponse) {
                HttpResponse response = (HttpResponse) document;
                addHeaders(response.getHeaderList());
                addCookies(response.getCookieList());
                Body<?> body = response.getBody() instanceof ResponseMatchingBody ? ((ResponseMatchingBody) response.getBody()).getValue() : response.getBody();
                unchecked |= addBody(redactor, body, response.getFirstHeader("Content-Type"), false);
            }
        }
        if (documents.size() >= 2 && documents.get(0) instanceof HttpRequest && documents.get(1) instanceof HttpRequest) {
            addPathTemplateValues((HttpRequest) documents.get(0), (HttpRequest) documents.get(1));
        }
        this.bodyUnchecked = unchecked;
        Body<?> body = received instanceof HttpRequest ? ((HttpRequest) received).getBody() : received instanceof HttpResponse ? ((HttpResponse) received).getBody() : null;
        String contentType = received instanceof HttpRequest ? ((HttpRequest) received).getFirstHeader("Content-Type") : received instanceof HttpResponse ? ((HttpResponse) received).getFirstHeader("Content-Type") : null;
        this.receivedBody = document(body, contentType);
        this.receivedBodyCredentials = receivedBody == null ? Credentials.none() : Credentials.in(receivedBody, configuration);
    }

    /**
     * {@code path} as a summary of a mismatch shows it with {@code redactSecretsInLog} on: each segment that one of
     * {@code expectations} names as a credential path parameter, such as {@code {api_key}}, hidden; as it is when off.
     */
    public static String pathForLog(Configuration configuration, Iterable<Expectation> expectations, String path) {
        if (path == null || path.isEmpty() || !LogEntry.redactsSecrets(configuration)) {
            return path;
        }
        Set<String> bodyFields = null;
        String[] segments = null;
        for (Expectation expectation : expectations) {
            RequestDefinition expected = expectation == null ? null : expectation.getHttpRequest();
            String template = expected instanceof HttpRequest && ((HttpRequest) expected).getPath() != null ? ((HttpRequest) expected).getPath().getValue() : null;
            if (template == null || template.indexOf('{') < 0) {
                continue;
            }
            if (segments == null) {
                bodyFields = Credentials.bodyFields(configuration);
                segments = path.split("/", -1);
            }
            String[] templateSegments = template.split("/", -1);
            for (int i = 0; i < templateSegments.length && i < segments.length; i++) {
                int open = templateSegments[i].indexOf('{');
                int close = templateSegments[i].indexOf('}', open + 1);
                if (open >= 0 && close > open && !segments[i].isEmpty()) {
                    String name = templateSegments[i].substring(open + 1, close);
                    if (Credentials.isCredentialName(name, bodyFields) || FixtureRedactor.defaultSensitiveHeaders().contains(name)) {
                        segments[i] = FixtureRedactor.REDACTED_PLACEHOLDER;
                    }
                }
            }
        }
        return segments == null ? path : String.join("/", segments);
    }

    // the received value of each credential path parameter the expected path names, such as /users/{api_key}
    private void addPathTemplateValues(HttpRequest expected, HttpRequest received) {
        String template = expected.getPath() == null ? null : expected.getPath().getValue();
        String path = received.getPath() == null ? null : received.getPath().getValue();
        if (template == null || path == null || template.indexOf('{') < 0) {
            return;
        }
        String[] templateSegments = template.split("/", -1);
        String[] segments = path.split("/", -1);
        for (int i = 0; i < templateSegments.length && i < segments.length; i++) {
            String segment = templateSegments[i];
            int open = segment.indexOf('{');
            int close = segment.indexOf('}', open + 1);
            if (open >= 0 && close > open && isEncodedCredentialName(segment.substring(open + 1, close))) {
                addEncoded(MatchDifference.Field.PATH_PARAMETERS, segments[i], decoded(segments[i]));
            }
        }
    }

    private static String formType(List<Object> documents) {
        for (Object document : documents) {
            String contentType = document instanceof HttpRequest ? ((HttpRequest) document).getFirstHeader("Content-Type")
                : document instanceof HttpResponse ? ((HttpResponse) document).getFirstHeader("Content-Type") : null;
            if (isForm(contentType)) {
                return contentType;
            }
        }
        return null;
    }

    /**
     * The mask for the differences between {@code expected}, a verification's or an expectation's request, and
     * {@code received}, the request it was matched with.
     */
    public static MismatchMask forRequests(Configuration configuration, RequestDefinition expected, RequestDefinition received) {
        return new MismatchMask(configuration, Arrays.asList(expected, received), received);
    }

    /**
     * The mask for the differences between {@code expected}, a verification's response, and {@code received}, the
     * recorded response it was matched with; {@code request} is the verification's request, if any.
     */
    public static MismatchMask forResponses(Configuration configuration, HttpResponse expected, HttpResponse received, RequestDefinition request) {
        return new MismatchMask(configuration, Arrays.asList(expected, received, request), received);
    }

    /**
     * The mask through which the event log's explanations of a mismatch (explain, explainUnmatched, debugMismatch and
     * the did-not-match entry) show the differences of the real match between {@code expected} and {@code received}
     * when {@code redactSecretsInLog} is on; null when it is off, as they then show every value.
     */
    public static MismatchMask forLog(Configuration configuration, RequestDefinition expected, RequestDefinition received) {
        return LogEntry.redactsSecrets(configuration) ? forRequests(configuration, expected, received) : null;
    }

    /**
     * True when a body holds a configured field name this cannot read around, so none of its text may be shown; its
     * schema problems can still be, masked.
     */
    public boolean bodyUnchecked() {
        return bodyUnchecked;
    }

    /**
     * {@code differences}, as the real match recorded them, with their values shown through this mask: a body this
     * cannot check reads {@value #BODY_NOT_CHECKED}, and a field with no line left reads {@value #VALUES_MASKED}. The
     * schema problems of each field stay readable from its lines.
     */
    public Map<MatchDifference.Field, List<String>> lines(Map<MatchDifference.Field, List<String>> differences) {
        Map<MatchDifference.Field, List<String>> lines = new EnumMap<>(MatchDifference.Field.class);
        for (Map.Entry<MatchDifference.Field, List<String>> entry : differences.entrySet()) {
            lines.put(entry.getKey(), lines(entry.getKey(), entry.getValue()));
        }
        return lines;
    }

    /**
     * As {@link #lines(Map)}, for one field's differences, which may be null.
     */
    public List<String> lines(MatchDifference.Field field, List<String> differences) {
        if ((field == MatchDifference.Field.BODY || field == MatchDifference.Field.BINARY_BODY) && bodyUnchecked) {
            return Collections.singletonList(BODY_NOT_CHECKED);
        }
        List<String> shown = differences == null || differences.isEmpty() ? null : MatchDifference.shown(field, differences, this);
        return shown == null || shown.isEmpty() ? Collections.singletonList(VALUES_MASKED) : shown;
    }

    /**
     * Every credential value this mask hides, whatever its length, for a caller that must not copy one anywhere.
     */
    public Set<String> values() {
        Set<String> values = new LinkedHashSet<>(scrubbedValues);
        fieldValues.values().forEach(values::addAll);
        return values;
    }

    @Override
    public String text(MatchDifference.Field field, String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        if (field == MatchDifference.Field.BODY) {
            for (String expression : maskedExpressions) {
                if (expression.length() <= text.length() && replaceLinear(text, expression) != text) {
                    return MASKED_TEXT;
                }
            }
        }
        String shown = withoutNamedValues(field, text);
        if (shown == null) {
            return MASKED_TEXT;
        }
        shown = scrub(shown);
        return holdsFieldValue(field, shown) ? MASKED_TEXT : shown;
    }

    @Override
    public String schema(MatchDifference.Field field, String schema) {
        if (schema == null || schema.isEmpty()) {
            return schema;
        }
        String shown = scrub(schema);
        return holdsFieldValue(field, shown) ? MASKED_TEXT : shown;
    }

    @Override
    public List<SchemaProblem> problems(MatchDifference.Field field, List<SchemaProblem> problems) {
        boolean[] covered = new boolean[problems.size()];
        Set<String> coveredPositions = new HashSet<>();
        for (int i = 0; i < problems.size(); i++) {
            covered[i] = covers(field, problems.get(i));
            String position = xmlPosition(problems.get(i));
            if (covered[i] && position != null) {
                coveredPositions.add(position);
            }
        }
        List<SchemaProblem> shown = new ArrayList<>(problems.size());
        for (int i = 0; i < problems.size(); i++) {
            SchemaProblem problem = problems.get(i);
            // Xerces reports a facet failure and the element it failed in as two errors at one position
            boolean atCoveredPosition = !covered[i] && coveredPositions.contains(xmlPosition(problem));
            shown.add(covered[i] || atCoveredPosition ? masked(field, problem) : problem);
        }
        return shown;
    }

    private SchemaProblem masked(MatchDifference.Field field, SchemaProblem problem) {
        SchemaProblem.Builder masked = problem.toBuilder().found(null).expected(null).hint(null);
        if (STRUCTURAL_KINDS.contains(problem.getKind())) {
            String message = text(field, problem.getMessage());
            return masked.message(MASKED_TEXT.equals(message) ? MASKED_PROBLEM : message).build();
        }
        return masked.message(MASKED_PROBLEM).build();
    }

    private boolean covers(MatchDifference.Field field, SchemaProblem problem) {
        if (field == MatchDifference.Field.COOKIES) {
            return true;
        }
        if (namesCredential(field, problem)) {
            return true;
        }
        for (String text : new String[]{problem.getFound(), problem.getExpected(), problem.getMessage(), problem.getHint()}) {
            if (holdsValue(field, text)) {
                return true;
            }
        }
        if (field == MatchDifference.Field.BODY && receivedBody != null && problem.getPointer() != null) {
            try {
                JsonNode value = receivedBody.at(JsonPointer.compile(problem.getPointer()));
                return !value.isMissingNode() && holdsValue(field, value.isValueNode() ? value.asText() : value.toString());
            } catch (IllegalArgumentException notAPointer) {
                return false;
            }
        }
        return false;
    }

    private boolean namesCredential(MatchDifference.Field field, SchemaProblem problem) {
        String pointer = problem.getPointer();
        if (pointer != null) {
            if (field == MatchDifference.Field.BODY && receivedBodyCredentials.covers(pointer, null)) {
                return true;
            }
            for (String segment : pointer.split("/")) {
                if (isCredentialName(segment.replace("~1", "/").replace("~0", "~"))) {
                    return true;
                }
            }
        }
        String location = problem.getLocation();
        if (location == null) {
            return false;
        }
        if (problem.getSchemaType() == SchemaProblem.SchemaType.XML_SCHEMA) {
            Matcher names = XML_NAME.matcher(location);
            boolean named = false;
            while (names.find()) {
                named = true;
                String name = names.group(1) != null ? names.group(1) : names.group(2);
                if (isCredentialName(name.substring(name.indexOf(':') + 1))) {
                    return true;
                }
            }
            // a problem given only by line and column may be about a credential element, as the first error often is
            return !named && xmlHoldsCredential;
        }
        if (!location.startsWith("$")) {
            // a header, parameter, cookie or form field problem is located under its name, such as X-Api-Key or X-Api-Key.a
            int end = location.length();
            for (int i = 0; i < location.length(); i++) {
                if (location.charAt(i) == '.' || location.charAt(i) == '[') {
                    end = i;
                    break;
                }
            }
            return isCredentialName(location.substring(0, end));
        }
        return false;
    }

    private static String xmlPosition(SchemaProblem problem) {
        if (problem.getSchemaType() != SchemaProblem.SchemaType.XML_SCHEMA || problem.getLocation() == null) {
            return null;
        }
        Matcher position = XML_POSITION.matcher(problem.getLocation());
        return position.find() ? position.group() : null;
    }

    private boolean isCredentialName(String name) {
        return Credentials.isCredentialName(name, bodyFields) || FixtureRedactor.defaultSensitiveHeaders().contains(name);
    }

    private boolean holdsValue(MatchDifference.Field field, String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String unquoted = text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"") ? text.substring(1, text.length() - 1) : text;
        if (scrubbedValues.contains(unquoted) || valuesOf(field).contains(unquoted)) {
            return true;
        }
        return !scrub(text).equals(text) || holdsFieldValue(field, text);
    }

    // a credential as a whole word, not a part of a longer word or number
    private boolean holdsFieldValue(MatchDifference.Field field, String text) {
        for (String value : valuesOf(field)) {
            for (int at = text.indexOf(value); at >= 0; at = text.indexOf(value, at + 1)) {
                int end = at + value.length();
                if ((at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1))) && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Set<String> valuesOf(MatchDifference.Field field) {
        Set<String> values = fieldValues.get(field);
        return values == null ? Collections.emptySet() : values;
    }

    private String scrub(String text) {
        if (scrubbedValues.isEmpty()) {
            return text;
        }
        if (matcher == null) {
            List<String> searched = new ArrayList<>();
            for (String value : scrubbedValues) {
                if (value.length() <= SensitiveValueMatcher.MAX_VALUE_LENGTH) {
                    searched.add(value);
                }
            }
            matcher = SensitiveValueMatcher.of(searched);
        }
        String scrubbed = matcher.scrub(text);
        for (String value : scrubbedValues) {
            if (value.length() > SensitiveValueMatcher.MAX_VALUE_LENGTH && value.length() <= scrubbed.length()) {
                scrubbed = replaceLinear(scrubbed, value);
            }
        }
        return scrubbed;
    }

    /**
     * {@code text} with each occurrence of {@code value} replaced, found by Knuth-Morris-Pratt, so text that nearly
     * repeats a long value costs time linear in both, where a naive search rescans it at every position.
     */
    private static String replaceLinear(String text, String value) {
        int[] fallback = new int[value.length()];
        for (int i = 1, matched = 0; i < value.length(); i++) {
            while (matched > 0 && value.charAt(i) != value.charAt(matched)) {
                matched = fallback[matched - 1];
            }
            if (value.charAt(i) == value.charAt(matched)) {
                matched++;
            }
            fallback[i] = matched;
        }
        StringBuilder replaced = null;
        int copied = 0;
        for (int i = 0, matched = 0; i < text.length(); i++) {
            while (matched > 0 && text.charAt(i) != value.charAt(matched)) {
                matched = fallback[matched - 1];
            }
            if (text.charAt(i) == value.charAt(matched)) {
                matched++;
            }
            if (matched == value.length()) {
                int start = i - value.length() + 1;
                replaced = replaced == null ? new StringBuilder(text.length()) : replaced;
                replaced.append(text, copied, start).append(FixtureRedactor.REDACTED_PLACEHOLDER);
                copied = i + 1;
                matched = 0;
            }
        }
        return replaced == null ? text : replaced.append(text, copied, text.length()).toString();
    }

    /**
     * {@code text} with the credentials it holds by name hidden when it is a JSON object or array, such as a body or
     * a header map: for cookies every value; the same text when it is not JSON; null when it is too large to search.
     */
    private String withoutNamedValues(MatchDifference.Field field, String text) {
        String trimmed = text.trim();
        if (field == MatchDifference.Field.BODY && xmlHoldsCredential) {
            if (trimmed.startsWith("<") && trimmed.endsWith(">")) {
                return withoutXmlValues(text);
            }
            if (text.contains(" - comparing ")) {
                return withoutXmlComparisonValues(text);
            }
        }
        if (!(trimmed.startsWith("{") && trimmed.endsWith("}")) && !(trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return text;
        }
        JsonNode node;
        try {
            node = OBJECT_MAPPER.readTree(trimmed);
        } catch (Exception notJson) {
            return text;
        }
        if (node == null || !node.isContainerNode()) {
            return text;
        }
        boolean changed;
        if (field == MatchDifference.Field.COOKIES) {
            changed = maskLeaves(node);
        } else {
            Credentials credentials = Credentials.in(node, configuration);
            if (!credentials.isComplete()) {
                return null;
            }
            changed = false;
            List<String> pointers = new ArrayList<>(credentials.pointers());
            pointers.sort(Comparator.comparingInt(String::length));
            for (String pointer : pointers) {
                changed |= replace(node, pointer);
            }
        }
        if (!changed) {
            return text;
        }
        try {
            return trimmed.indexOf('\n') >= 0 ? OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) : OBJECT_MAPPER.writeValueAsString(node);
        } catch (Exception unwritable) {
            return null;
        }
    }

    /**
     * An XML document with the content and attribute values of each credential element, and the value of each
     * credential attribute, hidden, so the rest of it still shows what differed; null when it is too large to search.
     * One pass: each character is read a fixed number of times, whatever the text holds.
     */
    private String withoutXmlValues(String text) {
        if (text.length() > MAX_SCANNED_LENGTH) {
            return null;
        }
        StringBuilder shown = new StringBuilder(text.length());
        int at = 0;
        while (at < text.length()) {
            int open = text.indexOf('<', at);
            if (open < 0) {
                shown.append(text, at, text.length());
                break;
            }
            shown.append(text, at, open);
            int end = markupEnd(text, open);
            if (!isTag(text, open)) {
                shown.append(text, open, end);
                at = end;
                continue;
            }
            String name = tagName(text, open);
            boolean credential = isCredentialName(localName(name));
            boolean closing = text.charAt(open + 1) == '/';
            boolean selfClosing = end - open >= 2 && text.charAt(end - 1) == '>' && text.charAt(end - 2) == '/';
            appendTag(shown, text, open, end, credential && !closing);
            at = end;
            if (credential && !closing && !selfClosing) {
                shown.append(FixtureRedactor.REDACTED_PLACEHOLDER);
                at = closingTagStart(text, at, name);
            }
        }
        return shown.toString();
    }

    // the end of the markup that starts at open: a tag (with quoted attribute values), comment, CDATA section,
    // processing instruction or declaration, or the end of the text
    private static int markupEnd(String text, int open) {
        String[][] delimited = {{"<!--", "-->"}, {"<![CDATA[", "]]>"}, {"<?", "?>"}};
        for (String[] markup : delimited) {
            if (text.startsWith(markup[0], open)) {
                int close = text.indexOf(markup[1], open + markup[0].length());
                return close < 0 ? text.length() : close + markup[1].length();
            }
        }
        char quote = 0;
        for (int i = open + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i + 1;
            }
        }
        return text.length();
    }

    private static boolean isTag(String text, int open) {
        if (open + 1 >= text.length()) {
            return false;
        }
        char next = text.charAt(open + 1);
        return next == '/' || (next != '!' && next != '?' && !Character.isWhitespace(next));
    }

    private static String tagName(String text, int open) {
        int start = text.charAt(open + 1) == '/' ? open + 2 : open + 1;
        int end = start;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && text.charAt(end) != '>' && text.charAt(end) != '/') {
            end++;
        }
        return text.substring(start, end);
    }

    private static String localName(String name) {
        return name.substring(name.indexOf(':') + 1);
    }

    // a tag with the value of each credential attribute hidden, or of every attribute when maskAll
    private void appendTag(StringBuilder shown, String text, int open, int end, boolean maskAll) {
        int i = open;
        while (i < end) {
            char c = text.charAt(i);
            if (c != '"' && c != '\'') {
                shown.append(c);
                i++;
                continue;
            }
            int close = text.indexOf(c, i + 1);
            int valueEnd = close < 0 || close >= end ? end : close;
            if (maskAll || isCredentialName(localName(attributeNameBefore(text, open, i)))) {
                shown.append(c).append(FixtureRedactor.REDACTED_PLACEHOLDER);
                if (valueEnd < end) {
                    shown.append(c);
                }
            } else {
                shown.append(text, i, Math.min(valueEnd + 1, end));
            }
            i = valueEnd + 1;
        }
    }

    // the attribute name before the '=' that precedes a quoted value at quote, read back over at most a name's length
    private static String attributeNameBefore(String text, int open, int quote) {
        int i = quote - 1;
        while (i > open && Character.isWhitespace(text.charAt(i))) {
            i--;
        }
        if (i <= open || text.charAt(i) != '=') {
            return "";
        }
        i--;
        while (i > open && Character.isWhitespace(text.charAt(i))) {
            i--;
        }
        int end = i + 1;
        int limit = Math.max(open, end - MAX_NAME_LENGTH);
        while (i > limit && !Character.isWhitespace(text.charAt(i)) && text.charAt(i) != '<') {
            i--;
        }
        return text.substring(i + 1, end);
    }

    // where the element named name, whose content starts at from, closes: after any nested elements of that name
    private static int closingTagStart(String text, int from, String name) {
        int depth = 0;
        int at = from;
        while (at < text.length()) {
            int open = text.indexOf('<', at);
            if (open < 0) {
                return text.length();
            }
            int end = markupEnd(text, open);
            if (isTag(text, open) && tagName(text, open).equals(name)) {
                boolean selfClosing = text.charAt(end - 1) == '>' && end - open >= 2 && text.charAt(end - 2) == '/';
                if (text.charAt(open + 1) == '/') {
                    if (depth == 0) {
                        return open;
                    }
                    depth--;
                } else if (!selfClosing) {
                    depth++;
                }
            }
            at = end;
        }
        return text.length();
    }

    /**
     * An XML comparison ("Expected <what> '<value>' but was '<value>' - comparing <node> at <xpath> to <node> at
     * <xpath>") that reads a credential element or attribute, or quotes a credential value, with its values and the
     * content of the nodes it compared hidden, so it still says what differed and where. Read from its fixed words, in
     * one pass; text of any other shape, or too large to search, is null.
     */
    private String withoutXmlComparisonValues(String text) {
        if (text.length() > MAX_SCANNED_LENGTH) {
            return null;
        }
        int start = 0;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        int end = text.length();
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        String comparison = text.substring(start, end);
        int comparing = comparison.lastIndexOf(" - comparing ");
        int quote = comparison.indexOf(" '");
        if (!comparison.startsWith("Expected ") || comparing < 0 || quote < 0 || quote > comparing) {
            return null;
        }
        String what = comparison.substring("Expected ".length(), quote);
        for (int i = 0; i < what.length(); i++) {
            if (!Character.isLetter(what.charAt(i)) && what.charAt(i) != ' ') {
                return null;
            }
        }
        String values = comparison.substring(quote + 1, comparing);
        String nodes = comparison.substring(comparing + " - comparing ".length());
        int secondAt = nodes.lastIndexOf(" at ");
        int to = secondAt < 0 ? -1 : nodes.lastIndexOf(" to ", secondAt);
        int firstAt = to < 0 ? -1 : nodes.lastIndexOf(" at ", to);
        if (firstAt < 0) {
            return null;
        }
        String firstXpath = nodes.substring(firstAt + " at ".length(), to);
        String secondXpath = nodes.substring(secondAt + " at ".length());
        if (!isXpath(firstXpath) || !isXpath(secondXpath)) {
            return null;
        }
        if (!xpathNamesCredential(firstXpath) && !xpathNamesCredential(secondXpath) && !quotesCredential(values)) {
            return text;
        }
        return text.substring(0, start) + "Expected " + what + " " + MASKED_TEXT + " but was " + MASKED_TEXT
            + " - comparing " + withoutNodeContent(nodes.substring(0, firstAt)) + " at " + firstXpath
            + " to " + withoutNodeContent(nodes.substring(to + " to ".length(), secondAt)) + " at " + secondXpath + text.substring(end);
    }

    // the "'<value>' but was '<value>'" of a comparison holds a credential; when it cannot be split into two values, it may
    private boolean quotesCredential(String values) {
        String separator = "' but was '";
        int first = values.indexOf(separator);
        if (first < 0 || first != values.lastIndexOf(separator) || values.length() < 2 || values.charAt(0) != '\'' || values.charAt(values.length() - 1) != '\'') {
            return true;
        }
        return holdsValue(MatchDifference.Field.BODY, values.substring(1, first))
            || holdsValue(MatchDifference.Field.BODY, values.substring(first + separator.length(), values.length() - 1));
    }

    private static boolean isXpath(String xpath) {
        if (!xpath.startsWith("/")) {
            return false;
        }
        for (int i = 0; i < xpath.length(); i++) {
            if (Character.isWhitespace(xpath.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean xpathNamesCredential(String xpath) {
        for (String step : xpath.split("/")) {
            int predicate = step.indexOf('[');
            String name = predicate < 0 ? step : step.substring(0, predicate);
            if (isCredentialName(localName(name.startsWith("@") ? name.substring(1) : name))) {
                return true;
            }
        }
        return false;
    }

    // a node as XMLUnit describes it, such as <password ...>secret</password>, with its text and attribute values hidden
    private static String withoutNodeContent(String node) {
        if (!node.startsWith("<")) {
            return MASKED_TEXT;
        }
        StringBuilder shown = new StringBuilder(node.length());
        int at = 0;
        while (at < node.length()) {
            int open = node.indexOf('<', at);
            if (open != at) {
                shown.append(FixtureRedactor.REDACTED_PLACEHOLDER);
                if (open < 0) {
                    break;
                }
            }
            int end = markupEnd(node, open);
            if (!isTag(node, open)) {
                // a comment or CDATA section holds text too
                shown.append(FixtureRedactor.REDACTED_PLACEHOLDER);
                at = end;
                continue;
            }
            char quote = 0;
            for (int i = open; i < end; i++) {
                char c = node.charAt(i);
                if (quote != 0) {
                    if (c == quote) {
                        shown.append(FixtureRedactor.REDACTED_PLACEHOLDER).append(c);
                        quote = 0;
                    }
                } else {
                    shown.append(c);
                    if (c == '"' || c == '\'') {
                        quote = c;
                    }
                }
            }
            if (quote != 0) {
                shown.append(FixtureRedactor.REDACTED_PLACEHOLDER);
            }
            at = end;
        }
        return shown.toString();
    }

    private static boolean replace(JsonNode root, String pointer) {
        if (pointer.isEmpty()) {
            return false;
        }
        JsonPointer at = JsonPointer.compile(pointer);
        JsonNode parent = root.at(at.head());
        if (parent.isObject() && parent.has(at.last().getMatchingProperty())) {
            ((ObjectNode) parent).set(at.last().getMatchingProperty(), TextNode.valueOf(FixtureRedactor.REDACTED_PLACEHOLDER));
            return true;
        }
        if (parent.isArray() && at.last().mayMatchElement() && at.last().getMatchingIndex() < parent.size()) {
            ((ArrayNode) parent).set(at.last().getMatchingIndex(), TextNode.valueOf(FixtureRedactor.REDACTED_PLACEHOLDER));
            return true;
        }
        return false;
    }

    // every value of a cookie map or list, leaving the cookie names
    private static boolean maskLeaves(JsonNode node) {
        boolean changed = false;
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (field.getValue().isContainerNode()) {
                    changed |= maskLeaves(field.getValue());
                } else if (!"name".equals(field.getKey())) {
                    field.setValue(TextNode.valueOf(FixtureRedactor.REDACTED_PLACEHOLDER));
                    changed = true;
                }
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                if (node.get(i).isContainerNode()) {
                    changed |= maskLeaves(node.get(i));
                } else {
                    ((ArrayNode) node).set(i, TextNode.valueOf(FixtureRedactor.REDACTED_PLACEHOLDER));
                    changed = true;
                }
            }
        }
        return changed;
    }

    private void add(MatchDifference.Field field, String value) {
        add(field, value, FixtureRedactor.MIN_SCRUBBED_VALUE_LENGTH);
    }

    private void add(MatchDifference.Field field, String value, int minimumScrubbedLength) {
        if (value == null || value.isEmpty() || value.equals(FixtureRedactor.REDACTED_PLACEHOLDER) || value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false") || value.equalsIgnoreCase("null")) {
            return;
        }
        if (value.length() >= minimumScrubbedLength) {
            scrubbedValues.add(value);
            String escaped = new String(JsonStringEncoder.getInstance().quoteAsString(value));
            if (!escaped.equals(value)) {
                scrubbedValues.add(escaped);
            }
        } else {
            fieldValues.computeIfAbsent(field, key -> new LinkedHashSet<>()).add(value);
        }
    }

    private void addHeaders(List<Header> headers) {
        if (headers == null) {
            return;
        }
        for (Header header : headers) {
            String name = header.getName().getValue();
            if (!isCredentialName(name)) {
                continue;
            }
            for (NottableString nottable : header.getValues()) {
                String value = nottable.getValue();
                if (value == null) {
                    continue;
                }
                add(MatchDifference.Field.HEADERS, value);
                if (name.equalsIgnoreCase("Cookie") || name.equalsIgnoreCase("Set-Cookie")) {
                    for (String pair : (name.equalsIgnoreCase("Cookie") ? value : value.split(";", 2)[0]).split(";")) {
                        add(MatchDifference.Field.HEADERS, pair.trim());
                        int equals = pair.indexOf('=');
                        if (equals >= 0) {
                            add(MatchDifference.Field.HEADERS, pair.substring(equals + 1).trim(), FixtureRedactor.MIN_SCRUBBED_COOKIE_VALUE_LENGTH);
                        }
                    }
                } else {
                    // "Bearer <token>", "Basic <credentials>": the credential alone can be quoted too
                    int space = value.trim().indexOf(' ');
                    if (space > 0) {
                        add(MatchDifference.Field.HEADERS, value.trim().substring(space + 1).trim());
                    }
                }
            }
        }
    }

    private void addCookies(List<Cookie> cookies) {
        if (cookies == null) {
            return;
        }
        for (Cookie cookie : cookies) {
            if (cookie.getValue() != null) {
                add(MatchDifference.Field.COOKIES, cookie.getValue().getValue(), FixtureRedactor.MIN_SCRUBBED_COOKIE_VALUE_LENGTH);
            }
        }
    }

    private void addParameters(MatchDifference.Field field, List<Parameter> parameters) {
        if (parameters == null) {
            return;
        }
        for (Parameter parameter : parameters) {
            if (isEncodedCredentialName(parameter.getName().getValue())) {
                for (NottableString value : parameter.getValues()) {
                    addEncoded(field, null, value.getValue());
                }
            }
        }
    }

    /**
     * Adds the credentials of a body by field name, and returns true when it holds a configured field name this cannot
     * read around: unit 1's redactor gives up on it and it is not XML this can read.
     */
    private boolean addBody(FixtureRedactor redactor, Body<?> body, String contentType, boolean request) {
        if (body == null) {
            return false;
        }
        List<RequestDefinition> requests = request ? Collections.singletonList(contentType == null ? request().withBody(body) : request().withHeader("Content-Type", contentType).withBody(body)) : Collections.emptyList();
        List<HttpResponse> responses = request ? Collections.emptyList() : Collections.singletonList(responseWith(body, contentType));
        for (String value : redactor.sensitiveValues(requests, responses, 1, 1)) {
            add(MatchDifference.Field.BODY, value);
        }
        if (body instanceof ParameterBody || body instanceof JsonSchemaBody) {
            return false;
        }
        if (body instanceof RegexBody || body instanceof JsonPathBody || body instanceof XPathBody) {
            String expression = String.valueOf(body.getValue());
            for (String word : WORD.split(expression)) {
                if (isCredentialName(word)) {
                    maskedExpressions.add(expression);
                    break;
                }
            }
            return false;
        }
        String text = body instanceof BinaryBody ? new String(((BinaryBody) body).getRawBytes(), StandardCharsets.UTF_8) : body.toStringWithoutCaching();
        if (text == null || text.isEmpty()) {
            return false;
        }
        String bodyType = contentType != null && !contentType.isEmpty() ? contentType : body.getContentType();
        if (isForm(bodyType != null && !bodyType.isEmpty() ? bodyType : formType)) {
            for (String pair : text.split("&")) {
                int equals = pair.indexOf('=');
                if (!pair.isEmpty() && isEncodedCredentialName(equals < 0 ? pair : pair.substring(0, equals))) {
                    String value = equals < 0 ? "" : pair.substring(equals + 1);
                    addEncoded(MatchDifference.Field.BODY, value, decoded(value));
                }
            }
            if (isForm(bodyType)) {
                return false;
            }
        }
        if (addXmlValues(text)) {
            return false;
        }
        RequestDefinition copy = request ? redactor.redactRequestDefinition(requests.get(0)) : null;
        Body<?> redacted = request ? ((HttpRequest) copy).getBody() : redactor.redactResponseObject(responses.get(0)).getBody();
        redacted = redacted instanceof ResponseMatchingBody ? ((ResponseMatchingBody) redacted).getValue() : redacted;
        String redactedText = redacted == null ? null : redacted instanceof BinaryBody ? new String(((BinaryBody) redacted).getRawBytes(), StandardCharsets.UTF_8) : String.valueOf(redacted.getValue());
        return redactedText != null && (redactedText.contains(FixtureRedactor.UNPARSEABLE_BODY_PLACEHOLDER) || redactedText.contains(FixtureRedactor.UNCHECKED_BODY_FILE_PLACEHOLDER));
    }

    private static HttpResponse responseWith(Body<?> body, String contentType) {
        HttpResponse response = contentType == null ? response() : response().withHeader("Content-Type", contentType);
        return body instanceof BodyWithContentType ? response.withBody((BodyWithContentType<?>) body) : response.withBodyMatching(body);
    }

    private boolean addXmlValues(String text) {
        if (!text.trim().startsWith("<")) {
            return false;
        }
        try {
            org.w3c.dom.Document document = new StringToXmlDocumentParser().buildDocument(text, (matched, throwable, level) -> {
            }, true);
            addXmlValues(document.getDocumentElement(), false);
            return true;
        } catch (Exception notXml) {
            return false;
        }
    }

    private void addXmlValues(Element element, boolean credential) {
        String name = element.getLocalName() != null ? element.getLocalName() : element.getTagName();
        boolean named = credential || isCredentialName(name);
        xmlHoldsCredential |= named;
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            String attributeName = attribute.getLocalName() != null ? attribute.getLocalName() : attribute.getNodeName();
            if (named || isCredentialName(attributeName)) {
                xmlHoldsCredential = true;
                add(MatchDifference.Field.BODY, attribute.getNodeValue());
            }
        }
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element) {
                addXmlValues((Element) child, named);
            } else if (named && (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE)) {
                add(MatchDifference.Field.BODY, child.getNodeValue().trim());
            }
        }
    }

    /**
     * The document a body's JSON schema problems point into: the JSON it holds, or a form's fields; null otherwise.
     */
    private static JsonNode document(Body<?> body, String contentType) {
        if (body == null || body instanceof ParameterBody) {
            return null;
        }
        String text = body instanceof BinaryBody ? new String(((BinaryBody) body).getRawBytes(), StandardCharsets.UTF_8) : body.toStringWithoutCaching();
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            JsonNode json = OBJECT_MAPPER.readTree(text);
            if (json != null && json.isContainerNode()) {
                return json;
            }
        } catch (Exception notJson) {
            // a form, or no document a JSON pointer reads
        }
        return form(text, contentType != null ? contentType : body.getContentType());
    }

    private static boolean isForm(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/x-www-form-urlencoded");
    }

    // a form field, query or path parameter name that is a credential's, as sent or decoded once or twice
    private boolean isEncodedCredentialName(String name) {
        String decoded = name;
        for (int i = 0; i <= MAX_DECODINGS; i++) {
            if (decoded == null) {
                return false;
            }
            if (isCredentialName(decoded)) {
                return true;
            }
            String next = decoded(decoded);
            decoded = next.equals(decoded) ? null : next;
        }
        return false;
    }

    // a form or URL value decoded once, with + as a space; the same text when it cannot be decoded
    private static String decoded(String value) {
        if (value.indexOf('%') < 0 && value.indexOf('+') < 0) {
            return value;
        }
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException undecodable) {
            return value;
        }
    }

    /**
     * A credential from a form, query string or path, in each spelling a message may quote it in: as sent, decoded
     * (once or twice), and encoded as a client encodes it, with + or %20 for a space, in upper or lower-case hex, once
     * or twice. Each is hidden where the decoded value would be: anywhere, or only in its own field when it is short.
     */
    private void addEncoded(MatchDifference.Field field, String raw, String value) {
        if (value == null) {
            return;
        }
        Set<String> spellings = new LinkedHashSet<>();
        if (raw != null) {
            spellings.add(raw);
        }
        String decoded = value;
        for (int i = 0; i < MAX_DECODINGS; i++) {
            spellings.add(decoded);
            String next = decoded(decoded);
            if (next.equals(decoded)) {
                break;
            }
            decoded = next;
        }
        spellings.add(decoded);
        for (String plain : new ArrayList<>(spellings)) {
            String plus = java.net.URLEncoder.encode(plain, StandardCharsets.UTF_8);
            for (String encoded : new String[]{plus, plus.replace("+", "%20")}) {
                String twice = java.net.URLEncoder.encode(encoded, StandardCharsets.UTF_8);
                for (String spelling : new String[]{encoded, twice}) {
                    spellings.add(spelling);
                    spellings.add(lowerCaseHex(spelling));
                }
            }
        }
        int minimumScrubbedLength = value.length() >= FixtureRedactor.MIN_SCRUBBED_VALUE_LENGTH ? 0 : Integer.MAX_VALUE;
        for (String spelling : spellings) {
            add(field, spelling, minimumScrubbedLength);
        }
    }

    private static String lowerCaseHex(String encoded) {
        StringBuilder lower = new StringBuilder(encoded);
        for (int i = encoded.indexOf('%'); i >= 0 && i + 2 < encoded.length(); i = encoded.indexOf('%', i + 1)) {
            lower.setCharAt(i + 1, Character.toLowerCase(encoded.charAt(i + 1)));
            lower.setCharAt(i + 2, Character.toLowerCase(encoded.charAt(i + 2)));
        }
        return lower.toString();
    }

    private static JsonNode form(String text, String contentType) {
        if (!isForm(contentType)) {
            return null;
        }
        ObjectNode form = OBJECT_MAPPER.createObjectNode();
        for (String pair : text.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            try {
                String name = java.net.URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
                String value = equals < 0 ? "" : java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
                JsonNode existing = form.get(name);
                if (existing == null) {
                    form.put(name, value);
                } else if (existing.isArray()) {
                    ((ArrayNode) existing).add(value);
                } else {
                    form.putArray(name).add(existing).add(value);
                }
            } catch (IllegalArgumentException undecodable) {
                return null;
            }
        }
        return form;
    }
}
