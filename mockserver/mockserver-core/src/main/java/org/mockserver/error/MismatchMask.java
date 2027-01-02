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
    static final String MASKED_TEXT = "(value masked)";

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // the problems whose text comes from the schema or the document's structure, never from a value
    private static final Set<SchemaProblem.Kind> STRUCTURAL_KINDS = EnumSet.of(SchemaProblem.Kind.REQUIRED, SchemaProblem.Kind.UNDECIDED, SchemaProblem.Kind.SCHEMA_INVALID, SchemaProblem.Kind.NOT_JSON, SchemaProblem.Kind.NOT_XML);
    private static final Pattern XML_POSITION = Pattern.compile("^line \\d+, column \\d+");
    private static final Pattern XML_NAME = Pattern.compile("(?:<([^<>]+)>|attribute (\\S+))");

    private final Configuration configuration;
    private final Set<String> bodyFields;
    // at least FixtureRedactor.MIN_SCRUBBED_VALUE_LENGTH characters: hidden wherever they appear
    private final Set<String> scrubbedValues = new LinkedHashSet<>();
    // shorter, or a short cookie value: hidden only in the field they come from, as free text holds them by chance
    private final Map<MatchDifference.Field, Set<String>> fieldValues = new EnumMap<>(MatchDifference.Field.class);
    private final JsonNode receivedBody;
    private final Credentials receivedBodyCredentials;
    private final boolean bodyUnchecked;
    private boolean xmlHoldsCredential;
    private SensitiveValueMatcher matcher;

    private MismatchMask(Configuration configuration, List<Object> documents, Object received) {
        this.configuration = configuration;
        this.bodyFields = Credentials.bodyFields(configuration);
        FixtureRedactor redactor = LogEntry.errorBodyRedactor(configuration);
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
        this.bodyUnchecked = unchecked;
        Body<?> body = received instanceof HttpRequest ? ((HttpRequest) received).getBody() : received instanceof HttpResponse ? ((HttpResponse) received).getBody() : null;
        String contentType = received instanceof HttpRequest ? ((HttpRequest) received).getFirstHeader("Content-Type") : received instanceof HttpResponse ? ((HttpResponse) received).getFirstHeader("Content-Type") : null;
        this.receivedBody = document(body, contentType);
        this.receivedBodyCredentials = receivedBody == null ? Credentials.none() : Credentials.in(receivedBody, configuration);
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
     * True when a body holds a configured field name this cannot read around, so none of its text may be shown; its
     * schema problems can still be, masked.
     */
    public boolean bodyUnchecked() {
        return bodyUnchecked;
    }

    @Override
    public String text(MatchDifference.Field field, String text) {
        if (text == null || text.isEmpty()) {
            return text;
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
            if (value.length() > SensitiveValueMatcher.MAX_VALUE_LENGTH && scrubbed.contains(value)) {
                scrubbed = scrubbed.replace(value, FixtureRedactor.REDACTED_PLACEHOLDER);
            }
        }
        return scrubbed;
    }

    /**
     * {@code text} with the credentials it holds by name hidden when it is a JSON object or array, such as a body or
     * a header map: for cookies every value; the same text when it is not JSON; null when it is too large to search.
     */
    private String withoutNamedValues(MatchDifference.Field field, String text) {
        String trimmed = text.trim();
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
            if (isCredentialName(parameter.getName().getValue())) {
                for (NottableString value : parameter.getValues()) {
                    add(field, value.getValue());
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
        String text = body instanceof BinaryBody ? new String(((BinaryBody) body).getRawBytes(), StandardCharsets.UTF_8) : body.toStringWithoutCaching();
        if (text == null || text.isEmpty()) {
            return false;
        }
        JsonNode form = form(text, contentType != null ? contentType : body.getContentType());
        if (form != null) {
            Iterator<Map.Entry<String, JsonNode>> fields = form.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isCredentialName(field.getKey())) {
                    if (field.getValue().isArray()) {
                        field.getValue().forEach(value -> add(MatchDifference.Field.BODY, value.asText()));
                    } else {
                        add(MatchDifference.Field.BODY, field.getValue().asText());
                    }
                }
            }
            return false;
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

    private static JsonNode form(String text, String contentType) {
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/x-www-form-urlencoded")) {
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
