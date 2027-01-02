package org.mockserver.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.mockserver.matchers.TimeToLive;
import org.mockserver.matchers.Times;
import org.mockserver.mock.Expectation;
import org.mockserver.model.*;
import org.mockserver.serialization.ObjectMapperFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Masks sensitive data in recorded expectations before they are written to fixture files.
 * <p>
 * Operates on copies: the live event log is never mutated. Header and response trailer values for
 * a configurable set of header names are replaced with a placeholder ({@value REDACTED_PLACEHOLDER}).
 * <p>
 * Default sensitive headers: {@code Authorization}, {@code x-api-key}, {@code api-key},
 * {@code Cookie}, {@code Set-Cookie}, {@code Proxy-Authorization}.
 */
public class FixtureRedactor {

    public static final String REDACTED_PLACEHOLDER = "***REDACTED***";

    /**
     * Placeholder substituted for an entire body that has body-field redaction
     * configured but cannot be parsed to locate those fields. Failing closed here
     * prevents a credential hiding in an unparseable payload from leaking into a
     * fixture file.
     */
    public static final String UNPARSEABLE_BODY_PLACEHOLDER = "<redacted: body could not be parsed for field redaction>";

    /**
     * Placeholder substituted for a file body that has body-field redaction configured but is larger than the
     * {@link BodyFileReadBudget} lets this redactor read, so it cannot be checked for those fields.
     */
    public static final String UNCHECKED_BODY_FILE_PLACEHOLDER = "<redacted: body file too large to check for field redaction>";

    private static final Set<String> DEFAULT_SENSITIVE_HEADERS = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    static {
        DEFAULT_SENSITIVE_HEADERS.add("Authorization");
        DEFAULT_SENSITIVE_HEADERS.add("x-api-key");
        DEFAULT_SENSITIVE_HEADERS.add("api-key");
        DEFAULT_SENSITIVE_HEADERS.add("Cookie");
        DEFAULT_SENSITIVE_HEADERS.add("Set-Cookie");
        DEFAULT_SENSITIVE_HEADERS.add("Proxy-Authorization");
    }

    private static final Set<String> DEFAULT_SENSITIVE_QUERY_PARAMS = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    static {
        // Credentials commonly carried in the query string by LLM / cloud APIs:
        // Gemini uses ?key=<API_KEY>; AWS SigV4 presigned requests put the
        // signature and session token in the query string.
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("key");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("api_key");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("apikey");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("access_token");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("token");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("signature");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("x-amz-signature");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("x-amz-security-token");
        DEFAULT_SENSITIVE_QUERY_PARAMS.add("sig");
    }

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperFactory.createObjectMapper();
    // Field values found in large bodies, so each render of a retained log entry (every dashboard update) does not
    // decode and parse its bodies again to find them. Weak keys compare by identity and go with the body, whose
    // content never changes once built; a kept list is used only for the field names and Content-Type it was found
    // under, so it never under-scrubs after either changes.
    static final int KEPT_BODY_VALUES_MIN_CHARACTERS = 64 * 1024;
    private static final Cache<Body<?>, KeptBodyValues> KEPT_BODY_VALUES = CacheBuilder.newBuilder()
        .weakKeys()
        .softValues()
        .maximumWeight(4L * 1024 * 1024)
        .weigher((Body<?> body, KeptBodyValues kept) -> kept.characters)
        .build();

    /**
     * The default sensitive header names (case-insensitive), as an unmodifiable
     * set, so callers can reuse them when constructing a redactor with additional
     * body fields without re-declaring the list.
     */
    public static Set<String> defaultSensitiveHeaders() {
        return Collections.unmodifiableSet(DEFAULT_SENSITIVE_HEADERS);
    }

    /**
     * The default sensitive query-string parameter names (case-insensitive), as an
     * unmodifiable set, so callers can reuse them when constructing a redactor.
     */
    public static Set<String> defaultSensitiveQueryParams() {
        return Collections.unmodifiableSet(DEFAULT_SENSITIVE_QUERY_PARAMS);
    }

    /**
     * The body field names in a comma-separated {@code fixtureBodyRedactFields} value, each trimmed, with empty entries
     * dropped; an empty list for {@code null} or a blank value. Every reader of the property parses it here, so
     * {@code "password, token"} masks {@code token} too and a trailing comma adds no empty field name.
     */
    public static List<String> parseBodyRedactFields(String configured) {
        List<String> fields = new ArrayList<>();
        if (configured != null) {
            for (String field : configured.split(",")) {
                String trimmed = field.trim();
                if (!trimmed.isEmpty()) {
                    fields.add(trimmed);
                }
            }
        }
        return fields;
    }

    private final Set<String> sensitiveHeaders;
    private final Set<String> sensitiveBodyFields;
    private final Set<String> sensitiveQueryParams;
    private final SensitiveFieldByteScanner bodyFieldScanner;
    private final BodyFileReadBudget bodyFileReadBudget;

    /**
     * Create a redactor with the default sensitive header list and no body-field
     * redaction.
     */
    public FixtureRedactor() {
        this.sensitiveHeaders = DEFAULT_SENSITIVE_HEADERS;
        this.sensitiveBodyFields = Collections.emptySet();
        this.sensitiveQueryParams = DEFAULT_SENSITIVE_QUERY_PARAMS;
        this.bodyFieldScanner = new SensitiveFieldByteScanner(this.sensitiveBodyFields);
        this.bodyFileReadBudget = null;
    }

    /**
     * Create a redactor with a custom sensitive header list and no body-field
     * redaction.
     *
     * @param sensitiveHeaders header names to redact (case-insensitive)
     */
    public FixtureRedactor(Collection<String> sensitiveHeaders) {
        this(sensitiveHeaders, Collections.emptyList());
    }

    /**
     * Create a redactor with custom sensitive headers and JSON body field names.
     * Body fields are matched case-insensitively at any depth of a JSON
     * request/response body; their values are replaced with the placeholder.
     *
     * @param sensitiveHeaders    header names to redact (case-insensitive)
     * @param sensitiveBodyFields JSON field names to redact in bodies (case-insensitive)
     */
    public FixtureRedactor(Collection<String> sensitiveHeaders, Collection<String> sensitiveBodyFields) {
        this(sensitiveHeaders, sensitiveBodyFields, DEFAULT_SENSITIVE_QUERY_PARAMS);
    }

    /**
     * Create a redactor with custom sensitive headers, JSON body field names and
     * query-string parameter names. Query parameters are matched case-insensitively;
     * their values are replaced with the placeholder.
     *
     * @param sensitiveHeaders     header names to redact (case-insensitive)
     * @param sensitiveBodyFields  JSON field names to redact in bodies (case-insensitive)
     * @param sensitiveQueryParams query-string parameter names to redact (case-insensitive)
     */
    public FixtureRedactor(Collection<String> sensitiveHeaders, Collection<String> sensitiveBodyFields, Collection<String> sensitiveQueryParams) {
        this(sensitiveHeaders, sensitiveBodyFields, sensitiveQueryParams, null);
    }

    /**
     * As {@link #FixtureRedactor(Collection, Collection, Collection)}, reading each {@link FileBody} it checks for body
     * fields within {@code bodyFileReadBudget}; a file the budget refuses is replaced by
     * {@value #UNCHECKED_BODY_FILE_PLACEHOLDER}. With a null budget a file is read whole.
     */
    public FixtureRedactor(Collection<String> sensitiveHeaders, Collection<String> sensitiveBodyFields, Collection<String> sensitiveQueryParams,
                           BodyFileReadBudget bodyFileReadBudget) {
        this.bodyFileReadBudget = bodyFileReadBudget;
        this.sensitiveHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (sensitiveHeaders != null) {
            this.sensitiveHeaders.addAll(sensitiveHeaders);
        }
        this.sensitiveBodyFields = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (sensitiveBodyFields != null) {
            // an empty name would make every body "mention" a field and so be replaced whole
            for (String field : sensitiveBodyFields) {
                if (field != null && !field.trim().isEmpty()) {
                    this.sensitiveBodyFields.add(field.trim());
                }
            }
        }
        this.bodyFieldScanner = new SensitiveFieldByteScanner(this.sensitiveBodyFields);
        this.sensitiveQueryParams = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (sensitiveQueryParams != null) {
            this.sensitiveQueryParams.addAll(sensitiveQueryParams);
        }
    }

    /**
     * Redact sensitive headers in an array of expectations. Returns new Expectation objects;
     * the originals are not modified.
     * <p>
     * The {@code Times} / {@code TimeToLive} of the result default to unlimited and the
     * expectation {@code id} is dropped — appropriate for the fixture export/import use
     * case where redacted expectations are re-imported as fresh, unlimited mocks. Use
     * {@link #redact(Expectation[], boolean)} with {@code preserveConstraints=true} to keep
     * the original replay constraints and id (e.g. on the recorded-expectation path).
     *
     * @param expectations the expectations to redact
     * @return new expectations with sensitive header values replaced
     */
    public Expectation[] redact(Expectation[] expectations) {
        return redact(expectations, false);
    }

    /**
     * Redact sensitive headers in an array of expectations. Returns new Expectation objects;
     * the originals are not modified.
     *
     * @param expectations        the expectations to redact
     * @param preserveConstraints when {@code true}, copy {@code Times}, {@code TimeToLive},
     *                            {@code priority} and {@code id} from each source expectation
     *                            into its redacted result; when {@code false}, default to
     *                            unlimited {@code Times} / {@code TimeToLive} and drop the id
     *                            (original fixture export/import behaviour)
     * @return new expectations with sensitive header values replaced
     */
    public Expectation[] redact(Expectation[] expectations, boolean preserveConstraints) {
        if (expectations == null) {
            return new Expectation[0];
        }
        Expectation[] result = new Expectation[expectations.length];
        for (int i = 0; i < expectations.length; i++) {
            result[i] = redactExpectation(expectations[i], preserveConstraints);
        }
        return result;
    }

    private Expectation redactExpectation(Expectation expectation) {
        return redactExpectation(expectation, false);
    }

    private Expectation redactExpectation(Expectation expectation, boolean preserveConstraints) {
        RequestDefinition requestDef = expectation.getHttpRequest();
        HttpResponse response = expectation.getHttpResponse();
        HttpSseResponse sseResponse = expectation.getHttpSseResponse();

        RequestDefinition redactedRequestDef = requestDef;
        if (requestDef instanceof HttpRequest) {
            redactedRequestDef = redactRequest((HttpRequest) requestDef);
        }
        HttpResponse redactedResponse = response != null ? redactResponse(response) : null;
        HttpSseResponse redactedSseResponse = sseResponse != null ? redactSseResponse(sseResponse) : null;

        Expectation result = new Expectation(
            redactedRequestDef,
            preserveConstraints ? expectation.getTimes() : Times.unlimited(),
            preserveConstraints ? expectation.getTimeToLive() : TimeToLive.unlimited(),
            expectation.getPriority()
        );

        if (preserveConstraints && expectation.getId() != null) {
            result.withId(expectation.getId());
        }

        // Scenario state carries no sensitive data — it is matching metadata (e.g. Pact
        // provider-state preconditions). Preserve it across redaction so a state-gated
        // expectation keeps gating after import.
        result
            .withScenarioName(expectation.getScenarioName())
            .withScenarioState(expectation.getScenarioState())
            .withNewScenarioState(expectation.getNewScenarioState());

        if (redactedSseResponse != null) {
            result.thenRespondWithSse(redactedSseResponse);
        } else if (redactedResponse != null) {
            result.thenRespond(redactedResponse);
        } else if (response != null) {
            result.thenRespond(response);
        } else if (sseResponse != null) {
            result.thenRespondWithSse(sseResponse);
        }

        // Preserve a multi-response (SEQUENTIAL/WEIGHTED/SWITCH/RANDOM) response list —
        // e.g. produced by recorded-expectation consolidation — redacting each response.
        // Without this the single-response branch above would silently drop the list.
        List<HttpResponse> responses = expectation.getHttpResponses();
        if (responses != null && !responses.isEmpty()) {
            List<HttpResponse> redactedResponses = new ArrayList<>(responses.size());
            for (HttpResponse eachResponse : responses) {
                redactedResponses.add(eachResponse != null ? redactResponse(eachResponse) : null);
            }
            result.thenRespond(redactedResponses);
            if (expectation.getResponseMode() != null) {
                result.withResponseMode(expectation.getResponseMode());
            }
            if (expectation.getResponseWeights() != null) {
                result.withResponseWeights(expectation.getResponseWeights());
            }
            if (expectation.getSwitchAfter() != null) {
                result.withSwitchAfter(expectation.getSwitchAfter());
            }
        }

        return result;
    }

    /**
     * Redact sensitive headers (and configured JSON body fields) in a single
     * request definition, returning a redacted clone. The original is never
     * mutated. Non-{@link HttpRequest} request definitions (e.g. OpenAPI
     * definitions) are returned unchanged.
     * <p>
     * Used by the live event-log / dashboard redaction path so the masked copy
     * is shown without affecting verification, which reads the unredacted
     * request directly.
     *
     * @param requestDefinition the request to redact (may be {@code null})
     * @return a redacted clone, or the original for null / non-HttpRequest inputs
     */
    public RequestDefinition redactRequestDefinition(RequestDefinition requestDefinition) {
        if (requestDefinition instanceof HttpRequest) {
            return redactRequest((HttpRequest) requestDefinition);
        }
        return requestDefinition;
    }

    /**
     * Redact sensitive headers (and configured JSON body fields) in a single
     * response, returning a redacted clone. The original is never mutated.
     *
     * @param response the response to redact (may be {@code null})
     * @return a redacted clone, or {@code null} when {@code response} is null
     */
    public HttpResponse redactResponseObject(HttpResponse response) {
        if (response == null) {
            return null;
        }
        return redactResponse(response);
    }

    private HttpRequest redactRequest(HttpRequest request) {
        HttpRequest redacted = request.clone();
        if (redacted.getHeaderList() != null) {
            Headers headers = new Headers();
            for (Header header : redacted.getHeaderList()) {
                String name = header.getName().getValue();
                if (sensitiveHeaders.contains(name)) {
                    headers.withEntry(new Header(name, REDACTED_PLACEHOLDER));
                } else {
                    headers.withEntry(header);
                }
            }
            redacted.withHeaders(headers);
        }
        if (sensitiveHeaders.contains("Cookie") && !redacted.getCookieList().isEmpty()) {
            redacted.withCookies(redactCookies(redacted.getCookieList()));
        }
        redactQueryStringIfNeeded(redacted);
        redactBodyIfNeeded(redacted.getBody(), request.getFirstHeader("Content-Type"), redacted::withBody, redacted::withBody, body -> redacted.withBody(body));
        return redacted;
    }

    /**
     * Replace the values of any configured sensitive query-string parameters with
     * the placeholder. Credentials such as Gemini's {@code ?key=} or AWS SigV4
     * {@code X-Amz-Signature} / {@code X-Amz-Security-Token} are carried in the
     * query string and would otherwise be written to fixtures unmasked.
     */
    private void redactQueryStringIfNeeded(HttpRequest redacted) {
        List<Parameter> existing = redacted.getQueryStringParameterList();
        if (sensitiveQueryParams.isEmpty() || existing == null || existing.isEmpty()) {
            return;
        }
        Parameters parameters = new Parameters();
        for (Parameter parameter : existing) {
            String name = parameter.getName().getValue();
            if (sensitiveQueryParams.contains(name)) {
                parameters.withEntry(new Parameter(name, REDACTED_PLACEHOLDER));
            } else {
                parameters.withEntry(parameter);
            }
        }
        redacted.withQueryStringParameters(parameters);
    }

    private HttpResponse redactResponse(HttpResponse response) {
        HttpResponse redacted = response.clone();
        if (redacted.getHeaderList() != null) {
            Headers headers = new Headers();
            for (Header header : redacted.getHeaderList()) {
                String name = header.getName().getValue();
                if (sensitiveHeaders.contains(name)) {
                    headers.withEntry(new Header(name, REDACTED_PLACEHOLDER));
                } else {
                    headers.withEntry(header);
                }
            }
            redacted.withHeaders(headers);
        }
        // a proxied gRPC response keeps its trailing metadata as trailers, which can carry the same secrets
        if (redacted.getTrailers() != null && !redacted.getTrailers().isEmpty()) {
            Headers trailers = new Headers();
            for (Header trailer : redacted.getTrailers().getEntries()) {
                String name = trailer.getName().getValue();
                trailers.withEntry(sensitiveHeaders.contains(name) ? new Header(name, REDACTED_PLACEHOLDER) : trailer);
            }
            redacted.withTrailers(trailers);
        }
        if (sensitiveHeaders.contains("Set-Cookie") && !redacted.getCookieList().isEmpty()) {
            redacted.withCookies(redactCookies(redacted.getCookieList()));
        }
        redactBodyIfNeeded(redacted.getBody(), response.getFirstHeader("Content-Type"), redacted::withBody, redacted::withBody, redacted::withBodyMatching);
        return redacted;
    }

    /**
     * Shortest value {@link SensitiveValueMatcher#scrub} replaces in free text. A shorter value is still masked in its
     * own field, but searching for it in free text would mostly mask unrelated words and numbers.
     */
    public static final int MIN_SCRUBBED_VALUE_LENGTH = 4;

    /**
     * Shortest bare cookie value {@link SensitiveValueMatcher#scrub} replaces in free text. A {@code Cookie} header routinely
     * carries short preference values ({@code lang=en}, {@code theme=dark}, {@code consent=yes}) beside the
     * session identifier, which is a generated token far longer than this; the whole {@code name=value}
     * pair, and the whole header, are still scrubbed at {@link #MIN_SCRUBBED_VALUE_LENGTH}.
     */
    public static final int MIN_SCRUBBED_COOKIE_VALUE_LENGTH = 8;

    /**
     * The credential values these requests and this response carry in the places this redactor masks, for
     * {@link SensitiveValueMatcher#scrub}bing free text that quotes them, such as a matcher's "found" text: sensitive
     * header values (and the credential after a scheme such as {@code Bearer}), cookie values and sensitive
     * query-string values first, then configured body-field values, each followed by its JSON-escaped form where that
     * differs. Values shorter than {@link #MIN_SCRUBBED_VALUE_LENGTH} (bare cookie values:
     * {@link #MIN_SCRUBBED_COOKIE_VALUE_LENGTH}) or longer than {@link SensitiveValueMatcher#MAX_VALUE_LENGTH}, and the
     * words {@code true}, {@code false} and {@code null}, are left out.
     */
    public List<String> sensitiveValues(RequestDefinition[] requests, HttpResponse response) {
        return sensitiveValues(requests == null ? Collections.emptyList() : Arrays.asList(requests), response == null ? Collections.emptyList() : Collections.singletonList(response));
    }

    /**
     * As {@link #sensitiveValues(RequestDefinition[], HttpResponse)}, for several responses: the header, cookie and
     * query-string values of every request and response come before any body-field value.
     */
    public List<String> sensitiveValues(Collection<RequestDefinition> requests, Collection<HttpResponse> responses) {
        return sensitiveValues(requests, responses, MIN_SCRUBBED_VALUE_LENGTH, MIN_SCRUBBED_COOKIE_VALUE_LENGTH);
    }

    /**
     * As {@link #sensitiveValues(Collection, Collection)}, keeping values of at least {@code minimumLength} characters
     * and bare cookie values of at least {@code minimumCookieLength}, for a caller that hides a shorter value where
     * it is found rather than search free text for it.
     */
    public List<String> sensitiveValues(Collection<RequestDefinition> requests, Collection<HttpResponse> responses, int minimumLength, int minimumCookieLength) {
        Set<String> values = new LinkedHashSet<>();
        Set<String> cookieValues = new LinkedHashSet<>();
        Set<String> bodyValues = new LinkedHashSet<>();
        if (requests != null) {
            for (RequestDefinition requestDefinition : requests) {
                if (requestDefinition instanceof HttpRequest) {
                    HttpRequest request = (HttpRequest) requestDefinition;
                    addHeaderValues(values, cookieValues, request.getHeaderList());
                    if (sensitiveHeaders.contains("Cookie")) {
                        addCookieValues(cookieValues, request.getCookieList());
                    }
                    List<Parameter> parameters = request.getQueryStringParameterList();
                    if (parameters != null) {
                        for (Parameter parameter : parameters) {
                            if (sensitiveQueryParams.contains(parameter.getName().getValue())) {
                                addAll(values, parameter.getValues());
                            }
                        }
                    }
                    addBodyFieldValues(bodyValues, request.getBody(), request.getFirstHeader("Content-Type"));
                }
            }
        }
        for (HttpResponse response : responses == null ? Collections.<HttpResponse>emptyList() : responses) {
            if (response != null) {
                addHeaderValues(values, cookieValues, response.getHeaderList());
                if (response.getTrailers() != null) {
                    addHeaderValues(values, cookieValues, response.getTrailers().getEntries());
                }
                if (sensitiveHeaders.contains("Set-Cookie")) {
                    addCookieValues(cookieValues, response.getCookieList());
                }
                addBodyFieldValues(bodyValues, response.getBody(), response.getFirstHeader("Content-Type"));
            }
        }
        values.removeIf(value -> value.length() < minimumLength);
        cookieValues.removeIf(value -> value.length() < minimumCookieLength);
        bodyValues.removeIf(value -> value.length() < minimumLength);
        values.addAll(cookieValues);
        values.addAll(bodyValues);
        List<String> ordered = new ArrayList<>(values.size());
        for (String value : values) {
            if (value.length() > SensitiveValueMatcher.MAX_VALUE_LENGTH || value.equals(REDACTED_PLACEHOLDER) || isCommonWord(value)) {
                continue;
            }
            ordered.add(value);
            // a value quoted inside JSON text (e.g. a serialized header map) appears in its escaped form
            String escaped = new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(value));
            if (!escaped.equals(value)) {
                ordered.add(escaped);
            }
        }
        return ordered;
    }

    private static boolean isCommonWord(String value) {
        return value.equalsIgnoreCase("true") || value.equalsIgnoreCase("false") || value.equalsIgnoreCase("null");
    }

    private void addHeaderValues(Set<String> values, Set<String> cookieValues, List<Header> headers) {
        if (headers == null) {
            return;
        }
        for (Header header : headers) {
            String name = header.getName().getValue();
            if (!sensitiveHeaders.contains(name)) {
                continue;
            }
            for (NottableString nottableValue : header.getValues()) {
                String value = nottableValue.getValue();
                if (value == null) {
                    continue;
                }
                values.add(value);
                if (name.equalsIgnoreCase("Cookie")) {
                    for (String pair : value.split(";")) {
                        values.add(pair.trim());
                        addAfterEquals(cookieValues, pair);
                    }
                } else if (name.equalsIgnoreCase("Set-Cookie")) {
                    String pair = value.split(";", 2)[0];
                    values.add(pair.trim());
                    addAfterEquals(cookieValues, pair);
                } else {
                    // "Bearer <token>", "Basic <credentials>": the credential alone can be quoted too
                    int space = value.trim().indexOf(' ');
                    if (space > 0) {
                        values.add(value.trim().substring(space + 1).trim());
                    }
                }
            }
        }
    }

    private static void addAfterEquals(Set<String> values, String pair) {
        int equals = pair.indexOf('=');
        if (equals >= 0) {
            values.add(pair.substring(equals + 1).trim());
        }
    }

    private static void addCookieValues(Set<String> values, List<Cookie> cookies) {
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookie.getValue() != null && cookie.getValue().getValue() != null) {
                    values.add(cookie.getValue().getValue());
                }
            }
        }
    }

    private static void addAll(Set<String> values, List<NottableString> nottableStrings) {
        if (nottableStrings != null) {
            for (NottableString nottableString : nottableStrings) {
                if (nottableString.getValue() != null) {
                    values.add(nottableString.getValue());
                }
            }
        }
    }

    private void addBodyFieldValues(Set<String> values, Body<?> body, String contentTypeHeader) {
        if (sensitiveBodyFields.isEmpty() || body == null) {
            return;
        }
        if (keepsBodyMatcherType() && addMatcherBodyFieldValues(values, body)) {
            return;
        }
        boolean keepable = body instanceof StringBody || body instanceof JsonBody || body instanceof XmlBody || body instanceof BinaryBody;
        KeptBodyValues kept = keepable ? KEPT_BODY_VALUES.getIfPresent(body) : null;
        if (kept != null && kept.fields.equals(new ArrayList<>(sensitiveBodyFields)) && Objects.equals(kept.contentType, contentTypeHeader)) {
            values.addAll(kept.values);
            return;
        }
        String bodyString = bodyText(body);
        if (bodyString == null || bodyString.isEmpty()) {
            return;
        }
        if (!keepable || bodyString.length() < KEPT_BODY_VALUES_MIN_CHARACTERS) {
            addBodyFieldValues(values, bodyString);
            return;
        }
        Set<String> found = new LinkedHashSet<>();
        addBodyFieldValues(found, bodyString);
        KEPT_BODY_VALUES.put(body, new KeptBodyValues(new ArrayList<>(sensitiveBodyFields), contentTypeHeader, found));
        values.addAll(found);
    }

    /**
     * For a JSON schema body, the values {@link #redactSchemaNode} masks, not its subschemas; for a parameters body, the
     * values of configured parameters. Returns false for any other body, or a schema this cannot read.
     */
    private boolean addMatcherBodyFieldValues(Set<String> values, Body<?> body) {
        if (body instanceof JsonSchemaBody) {
            String schema = ((JsonSchemaBody) body).getValue();
            JsonNode root = schema == null ? null : completeJsonDocument(schema);
            if (root == null || !root.isContainerNode()) {
                return false;
            }
            redactSchemaNode(root, false, values);
            return true;
        }
        if (body instanceof ParameterBody) {
            Parameters parameters = ((ParameterBody) body).getValue();
            if (parameters != null) {
                for (Parameter parameter : parameters.getEntries()) {
                    if (isSensitiveBodyFieldName(parameter.getName().getValue())) {
                        addAll(values, parameter.getValues());
                    }
                }
            }
            return true;
        }
        return false;
    }

    private void addBodyFieldValues(Set<String> values, String bodyString) {
        if (!mentionsSensitiveBodyField(bodyString)) {
            return;
        }
        List<String> documents = new ArrayList<>();
        documents.add(bodyString);
        if (isServerSentEventStream(bodyString)) {
            documents.clear();
            String[] lines = bodyString.split("\n", -1);
            for (int eventStart = 0, at = 0; at <= lines.length; at++) {
                if (at == lines.length || withoutCarriageReturn(lines[at]).isEmpty()) {
                    List<Integer> dataLines = dataLinesOf(lines, eventStart, at);
                    for (int dataLine : dataLines) {
                        documents.add(dataPayload(lines[dataLine]));
                    }
                    if (dataLines.size() > 1) {
                        // a client joins an event's data lines with \n, so one document can span them
                        documents.add(joinedData(lines, dataLines));
                    }
                    eventStart = at + 1;
                }
            }
        }
        for (String document : documents) {
            collectSensitiveFieldValues(document, 0, values);
        }
    }

    private void collectSensitiveFieldValues(String document, int embeddedDepth, Set<String> values) {
        try {
            // JSON inside a string value is redacted only when it is a complete document, so only that is read here
            JsonNode root = embeddedDepth > 0 ? completeJsonDocument(document) : OBJECT_MAPPER.readTree(document);
            collectSensitiveFieldValues(root, false, embeddedDepth, values);
        } catch (Exception notJson) {
            // an unparseable body is replaced whole by redactBodyIfNeeded; there are no field values to find
        }
    }

    private static final class KeptBodyValues {
        private final List<String> fields;
        private final String contentType;
        private final List<String> values;
        private final int characters;

        private KeptBodyValues(List<String> fields, String contentType, Collection<String> values) {
            this.fields = fields;
            this.contentType = contentType;
            this.values = Collections.unmodifiableList(new ArrayList<>(values));
            int characters = 64;
            for (String value : values) {
                characters += value.length();
            }
            this.characters = characters;
        }
    }

    private void collectSensitiveFieldValues(JsonNode node, boolean insideSensitiveField, int embeddedDepth, Set<String> values) {
        if (node == null) {
            return;
        }
        if (node.isTextual() && !insideSensitiveField) {
            String text = node.textValue();
            if (embeddedDepth < MAX_EMBEDDED_JSON_DEPTH && looksLikeEmbeddedJson(text) && mayNameSensitiveField(text)) {
                collectSensitiveFieldValues(text, embeddedDepth + 1, values);
            }
            return;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                boolean sensitive = insideSensitiveField || isSensitiveKey(field.getKey());
                if (sensitive && !insideSensitiveField && !field.getValue().isValueNode()) {
                    // the whole sensitive object or array as text, once: its leaves are collected below, so the text of
                    // every nested level would only repeat them (depth x size)
                    String text = compactTextWithin(field.getValue(), SensitiveValueMatcher.MAX_VALUE_LENGTH);
                    if (text != null) {
                        values.add(text);
                    }
                }
                collectSensitiveFieldValues(field.getValue(), sensitive, embeddedDepth, values);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectSensitiveFieldValues(child, insideSensitiveField, embeddedDepth, values);
            }
        } else if (insideSensitiveField && !node.isNull()) {
            values.add(node.asText());
        }
    }

    /**
     * {@code node} as compact JSON (as {@link JsonNode#toString()} writes it), or {@code null} if that is longer than
     * {@code limit} characters, found without writing more than that.
     */
    private static String compactTextWithin(JsonNode node, int limit) {
        java.io.StringWriter text = new java.io.StringWriter() {
            @Override
            public void write(char[] characters, int offset, int length) {
                if (getBuffer().length() + length > limit) {
                    throw TOO_LONG;
                }
                super.write(characters, offset, length);
            }

            @Override
            public void write(String string, int offset, int length) {
                if (getBuffer().length() + length > limit) {
                    throw TOO_LONG;
                }
                super.write(string, offset, length);
            }

            @Override
            public void write(int character) {
                if (getBuffer().length() + 1 > limit) {
                    throw TOO_LONG;
                }
                super.write(character);
            }
        };
        try {
            COMPACT_WRITER.writeValue(text, node);
            return text.toString();
        } catch (TooLong | java.io.IOException tooLong) {
            return null;
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectWriter COMPACT_WRITER = new ObjectMapper().writer();

    private static final TooLong TOO_LONG = new TooLong();

    private static final class TooLong extends RuntimeException {
        private TooLong() {
            super(null, null, false, false);
        }
    }

    /**
     * Mask the parsed cookie values as well as the Cookie / Set-Cookie headers they came from: the
     * cookie list is serialized separately ({@code cookies}, HAR) and the cURL form rebuilds a
     * {@code Cookie} header from it, so masking only the header left every value readable there.
     */
    private static Cookies redactCookies(List<Cookie> cookies) {
        List<Cookie> masked = new ArrayList<>(cookies.size());
        for (Cookie cookie : cookies) {
            masked.add(new Cookie(cookie.getName(), REDACTED_PLACEHOLDER));
        }
        return new Cookies(masked);
    }

    /**
     * If body-field redaction is configured, redact matching fields in
     * {@code body} and apply the result via {@code setter}. No-op when no
     * body fields are configured or the body is absent/empty.
     * <p>
     * Resolution order:
     * <ol>
     *   <li>A single JSON document (object or array) — redact configured fields at
     *       any depth, including JSON written inside a string value (see
     *       {@link #MAX_EMBEDDED_JSON_DEPTH}), and re-emit. A document that is complete
     *       (no comment, trailing content or repeated key) and has none of the fields
     *       is left exactly as written. A JSON scalar, with or without content after
     *       it, has no named field, so it gets the unstructured-body rule below.</li>
     *   <li>An SSE / streamed body (one or more {@code data:} lines) — redact the
     *       configured fields inside each event's data, read as a client reads it:
     *       an event's {@code data:} lines joined with {@code \n}; and re-emit the SSE
     *       structure. A stream with nothing to redact is left as written. Non-JSON
     *       {@code data:} markers such as {@code [DONE]} are left intact; any other line
     *       that names a configured field and cannot be parsed is replaced.</li>
     *   <li>A binary body — see {@link #redactBinaryBodyIfNeeded}.</li>
     *   <li>An unstructured body (plain text, HTML, …) — left
     *       unchanged, because there are no named fields to redact. The single
     *       exception is when the raw text still mentions a configured field name
     *       (e.g. a truncated/malformed JSON payload containing {@code "api_key":…}
     *       that our parser could not reach): there we <b>fail closed</b> and
     *       replace the whole body with {@value #UNPARSEABLE_BODY_PLACEHOLDER}
     *       rather than risk leaking a credential we could not mask structurally.</li>
     * </ol>
     * Note: a redacted text body is re-applied as a string body, so a redacted JSON
     * body matcher then matches exactly rather than by its fields, unless
     * {@link #keepsBodyMatcherType()}; a binary body with a content type stays binary.
     */
    private void redactBodyIfNeeded(Body<?> body, String contentTypeHeader, java.util.function.Consumer<String> setter,
                                    java.util.function.Consumer<BinaryBody> binarySetter, java.util.function.Consumer<Body<?>> typedSetter) {
        if (sensitiveBodyFields.isEmpty() || body == null) {
            return;
        }
        if (keepsBodyMatcherType()) {
            if (body instanceof ResponseMatchingBody) {
                redactBodyIfNeeded(((ResponseMatchingBody) body).getValue(), contentTypeHeader, setter, binarySetter, typedSetter);
                return;
            }
            if (redactedKeepingMatcherType(body, typedSetter)) {
                return;
            }
        }
        if (body instanceof BinaryBody) {
            redactBinaryBodyIfNeeded((BinaryBody) body, contentTypeHeader, setter, binarySetter);
            return;
        }
        String bodyString;
        if (body instanceof FileBody && bodyFileReadBudget != null) {
            bodyString = bodyFileReadBudget.read(((FileBody) body).getFilePath());
            if (bodyString == null) {
                setter.accept(UNCHECKED_BODY_FILE_PLACEHOLDER);
                return;
            }
        } else {
            bodyString = bodyText(body);
        }
        if (bodyString == null || bodyString.isEmpty()) {
            return;
        }
        String redactedJson = redactJsonText(bodyString, 0);
        if (redactedJson != null) {
            if (redactedJson != bodyString) {
                setter.accept(redactedJson);
            }
            return;
        }
        // a scalar, followed by more content or not, has no field to mask, so it falls through to the fail-closed check
        if (isServerSentEventStream(bodyString)) {
            String sse = redactSseBody(bodyString);
            if (!sse.equals(bodyString)) {
                setter.accept(sse);
            }
            return;
        }
        // Neither a JSON document nor an SSE stream. We can only redact NAMED fields,
        // and an unstructured body (plain text, HTML, decoded binary, …) has none — so
        // it is normally left unchanged. The one exception is a body that LOOKS like it
        // should have been parseable structured data carrying a configured secret field
        // (e.g. a truncated/malformed JSON payload still containing "api_key":"…"): there
        // the field is present but our parser could not reach it to mask it, so we fail
        // closed and replace the whole body rather than leak the raw secret.
        if (body instanceof StringBody && isForm(body.getContentType() != null ? body.getContentType() : contentTypeHeader)) {
            String form = redactFormText(bodyString);
            if (!form.equals(bodyString)) {
                setter.accept(form);
            }
            return;
        }
        if (mentionsSensitiveBodyField(bodyString)) {
            setter.accept(UNPARSEABLE_BODY_PLACEHOLDER);
        }
    }

    /**
     * Whether a redacted JSON, JSON schema or parameters body stays that kind of body, masked field by field, and gives
     * its matcher values (a schema's constants, a parameter's values) to {@link #sensitiveValues}. False here, as a
     * fixture replays a redacted JSON body as written; the redactor of a failure report, which shows the caller's own
     * matcher, returns true.
     */
    protected boolean keepsBodyMatcherType() {
        return false;
    }

    private static final Set<String> SCHEMA_VALUE_KEYWORDS = new HashSet<>(Arrays.asList("const", "enum", "default", "examples", "example"));
    private static final Set<String> SCHEMA_UNNAMED_PROPERTY_KEYWORDS = new HashSet<>(Arrays.asList("additionalProperties", "unevaluatedProperties"));

    /**
     * Applies through {@code typedSetter} a JSON body (keeping its match type), JSON schema body or parameters body with
     * its configured fields masked, and returns true; returns false for any other body, or one this cannot read, which
     * then gets the text rules of {@link #redactBodyIfNeeded}.
     */
    private boolean redactedKeepingMatcherType(Body<?> body, java.util.function.Consumer<Body<?>> typedSetter) {
        if (body instanceof JsonBody) {
            JsonBody json = (JsonBody) body;
            String text = json.toStringWithoutCaching();
            String redacted = text == null || text.isEmpty() ? text : redactJsonText(text, 0);
            if (redacted == null) {
                return false;
            }
            if (redacted != text) {
                typedSetter.accept(withFlagsOf(body, new JsonBody(redacted, null, mediaTypeOf(body), json.getMatchType(), json.isMatchNumbersAsStrings())));
            }
            return true;
        }
        if (body instanceof JsonSchemaBody) {
            JsonSchemaBody schema = (JsonSchemaBody) body;
            JsonNode root = schema.getValue() == null ? null : completeJsonDocument(schema.getValue());
            if (root == null || !root.isContainerNode()) {
                return false;
            }
            try {
                if (redactSchemaNode(root, false, null)) {
                    typedSetter.accept(withFlagsOf(body, new JsonSchemaBody(OBJECT_MAPPER.writeValueAsString(root)).withParameterStyles(schema.getParameterStyles())));
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException cannotWrite) {
                return false;
            }
            return true;
        }
        if (body instanceof ParameterBody) {
            Parameters parameters = ((ParameterBody) body).getValue();
            if (parameters == null) {
                return true;
            }
            Parameters redacted = new Parameters().withKeyMatchStyle(parameters.getKeyMatchStyle());
            boolean changed = false;
            for (Parameter parameter : parameters.getEntries()) {
                if (isSensitiveBodyFieldName(parameter.getName().getValue())) {
                    redacted.withEntry(new Parameter(parameter.getName(), REDACTED_PLACEHOLDER));
                    changed = true;
                } else if (mentionsSensitiveBodyField(parameter.getName().getValue()) || parameter.getValues().stream().anyMatch(value -> mentionsSensitiveBodyField(value.getValue()))) {
                    return false;
                } else {
                    redacted.withEntry(parameter);
                }
            }
            if (changed) {
                typedSetter.accept(withFlagsOf(body, new ParameterBody(redacted)));
            }
            return true;
        }
        return false;
    }

    /**
     * Masks, in a JSON schema, the value keywords ({@link #SCHEMA_VALUE_KEYWORDS} and {@code pattern}) of each subschema
     * that describes a configured field, and configured fields inside any value keyword's instance values. Keywords,
     * property names and the other constraints are kept, as they are not credentials and the match needs them. A
     * subschema for properties not named in the schema ({@code additionalProperties}, or a {@code patternProperties}
     * pattern that matches a configured field) counts as describing one. With {@code collected}, the values it would
     * mask are added to it and the schema is left as it is.
     */
    private boolean redactSchemaNode(JsonNode node, boolean describesField, Set<String> collected) {
        boolean redacted = false;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            Map<String, JsonNode> replacements = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String keyword = field.getKey();
                JsonNode value = field.getValue();
                boolean valueKeyword = SCHEMA_VALUE_KEYWORDS.contains(keyword);
                if (describesField && (valueKeyword || "pattern".equals(keyword))) {
                    if (collected != null) {
                        collectSensitiveFieldValues(value, true, 0, collected);
                        String text = value.isContainerNode() ? compactTextWithin(value, SensitiveValueMatcher.MAX_VALUE_LENGTH) : null;
                        if (text != null) {
                            collected.add(text);
                        }
                    } else {
                        replacements.put(keyword, maskedSchemaValue(keyword, value));
                    }
                } else if (("properties".equals(keyword) || "patternProperties".equals(keyword)) && value.isObject()) {
                    Iterator<Map.Entry<String, JsonNode>> properties = value.fields();
                    while (properties.hasNext()) {
                        Map.Entry<String, JsonNode> property = properties.next();
                        boolean named = "properties".equals(keyword) ? isSensitiveKey(property.getKey()) : patternMatchesSensitiveField(property.getKey());
                        redacted |= redactSchemaNode(property.getValue(), describesField || named, collected);
                    }
                } else if (collected != null && (valueKeyword || value.isTextual())) {
                    collectSensitiveFieldValues(value, false, 0, collected);
                } else if (value.isTextual()) {
                    String embedded = redactEmbeddedJson(value.textValue(), 1);
                    if (embedded != null && embedded != value.textValue()) {
                        replacements.put(keyword, com.fasterxml.jackson.databind.node.TextNode.valueOf(embedded));
                    }
                } else if (valueKeyword) {
                    redacted |= redactJsonNode(value, 0);
                } else {
                    redacted |= redactSchemaNode(value, describesField || SCHEMA_UNNAMED_PROPERTY_KEYWORDS.contains(keyword), collected);
                }
            }
            replacements.forEach(object::set);
            redacted |= !replacements.isEmpty();
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                redacted |= redactSchemaNode(child, describesField, collected);
            }
        }
        return redacted;
    }

    private static JsonNode maskedSchemaValue(String keyword, JsonNode value) {
        if ("pattern".equals(keyword)) {
            return com.fasterxml.jackson.databind.node.TextNode.valueOf("^" + REDACTED_PLACEHOLDER.replace("*", "\\*") + "$");
        }
        if (value.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode masked = OBJECT_MAPPER.createArrayNode();
            for (int index = 0; index < value.size(); index++) {
                masked.add(REDACTED_PLACEHOLDER);
            }
            return masked;
        }
        return com.fasterxml.jackson.databind.node.TextNode.valueOf(REDACTED_PLACEHOLDER);
    }

    private boolean patternMatchesSensitiveField(String pattern) {
        try {
            java.util.regex.Pattern compiled = java.util.regex.Pattern.compile(pattern);
            return sensitiveBodyFields.stream().anyMatch(field -> compiled.matcher(field).find());
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    private static MediaType mediaTypeOf(Body<?> body) {
        return body.getContentType() == null ? null : MediaType.parse(body.getContentType());
    }

    private static <B extends Body<?>> B withFlagsOf(Body<?> source, B copy) {
        copy.setNot(source.getNot());
        copy.withOptional(source.getOptional());
        return copy;
    }

    private static boolean isForm(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).contains("application/x-www-form-urlencoded");
    }

    /**
     * A form body with each configured field's value masked; replaced whole when a pair cannot be decoded, or when a
     * value of another field names a configured field, as it may then carry one in a form this cannot see.
     */
    private String redactFormText(String text) {
        StringBuilder redacted = new StringBuilder(text.length());
        boolean changed = false;
        int start = 0;
        while (start <= text.length()) {
            int end = text.indexOf('&', start);
            if (end < 0) {
                end = text.length();
            }
            String pair = text.substring(start, end);
            int equals = pair.indexOf('=');
            try {
                String name = java.net.URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), StandardCharsets.UTF_8);
                String value = equals < 0 ? "" : java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
                if (isSensitiveBodyFieldName(name)) {
                    redacted.append(equals < 0 ? pair : pair.substring(0, equals)).append('=').append(REDACTED_PLACEHOLDER);
                    changed = true;
                } else if (mentionsSensitiveBodyField(name) || mentionsSensitiveBodyField(value)) {
                    return UNPARSEABLE_BODY_PLACEHOLDER;
                } else {
                    redacted.append(pair);
                }
            } catch (IllegalArgumentException undecodable) {
                return UNPARSEABLE_BODY_PLACEHOLDER;
            }
            if (end < text.length()) {
                redacted.append('&');
            }
            start = end + 1;
        }
        return changed ? redacted.toString() : text;
    }

    private boolean isSensitiveBodyFieldName(String name) {
        for (String field : sensitiveBodyFields) {
            if (field.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A binary body is searched for the configured field names in its raw bytes, and again with any JSON Unicode
     * escapes decoded, since an escaped key can spell a field. Valid UTF-8 gets the text rule of
     * {@link #redactBodyIfNeeded}: a JSON document or SSE stream is redacted, and any other text that mentions a
     * configured field is replaced by the placeholder. Other bytes get the same rule, except that a field name shorter
     * than {@value SensitiveFieldByteScanner#SHORT_FIELD_LENGTH} characters counts only when written as a key, because
     * binary data contains such names by chance, unless the content type declares text. A JSON document must stand
     * alone, with no comments, trailing content or repeated keys; so a body that names a field and repeats a key is
     * replaced whole here, where the text path re-emits it from its parsed tree.
     * A content type whose charset is not ASCII-compatible, such as UTF-16, is also searched in that charset. A binary
     * body with a content type stays binary; one with none at all becomes text, as a text body is.
     */
    private void redactBinaryBodyIfNeeded(BinaryBody body, String contentTypeHeader, java.util.function.Consumer<String> setter,
                                          java.util.function.Consumer<BinaryBody> binarySetter) {
        byte[] bytes = body.getRawBytes();
        if (bytes == null || bytes.length == 0) {
            return;
        }
        SensitiveFieldByteScanner.Hit hit = bodyFieldScanner.scan(bytes);
        if (hit != SensitiveFieldByteScanner.Hit.STRONG) {
            byte[] unescaped = withJsonUnicodeEscapesDecoded(bytes);
            if (unescaped != null && bodyFieldScanner.scan(unescaped) == SensitiveFieldByteScanner.Hit.STRONG) {
                hit = SensitiveFieldByteScanner.Hit.STRONG;
            }
        }
        String declaredType = body.getContentType() != null ? body.getContentType() : contentTypeHeader;
        boolean strong = hit == SensitiveFieldByteScanner.Hit.STRONG
            || (hit == SensitiveFieldByteScanner.Hit.SHORT_NAME && declaresText(declaredType))
            || mentionsFieldInDeclaredCharset(bytes, declaredType);
        String strictText = null;
        if (strong) {
            strictText = strictUtf8(bytes);
        } else if (hit != SensitiveFieldByteScanner.Hit.SHORT_NAME || (strictText = strictUtf8(bytes)) == null) {
            return;
        }
        String text = strictText != null ? strictText : new String(bytes, StandardCharsets.UTF_8);
        String redactedText = null;
        boolean parsed = false;
        JsonNode root = completeJsonDocument(text);
        String redactedJson = root != null ? redactParsedJson(root, text, true, 0) : null;
        if (redactedJson != null) {
            parsed = true;
            redactedText = redactedJson == text ? null : redactedJson;
        } else if (root == null && isServerSentEventStream(text)) {
            parsed = true;
            String sse = redactSseBody(text);
            redactedText = sse.equals(text) ? null : sse;
        } else if (root == null && strictText != null && isForm(declaredType)) {
            parsed = true;
            String form = redactFormText(text);
            redactedText = form.equals(text) ? null : form;
        }
        if (redactedText == null && !parsed) {
            redactedText = UNPARSEABLE_BODY_PLACEHOLDER;
        }
        if (redactedText == null) {
            return;
        }
        if (body.getContentType() == null && (contentTypeHeader == null || contentTypeHeader.isBlank())) {
            // binary only because it was not valid UTF-8 (BodyDecoderEncoder.bytesToBody): redacted, it is shown as text
            setter.accept(redactedText);
        } else {
            MediaType redactedType = body.getContentType() != null ? MediaType.parse(body.getContentType()) : null;
            BinaryBody redacted = new BinaryBody(redactedText.getBytes(StandardCharsets.UTF_8), redactedType);
            redacted.withOptional(body.getOptional());
            redacted.setNot(body.getNot());
            binarySetter.accept(redacted);
        }
    }

    private static boolean declaresText(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        try {
            return MediaType.parse(contentType).isString();
        } catch (RuntimeException unparseableContentType) {
            return false;
        }
    }

    /** A copy of {@code bytes} with each JSON Unicode escape written as UTF-8, or null if there is none. */
    private static byte[] withJsonUnicodeEscapesDecoded(byte[] bytes) {
        java.io.ByteArrayOutputStream decoded = null;
        int copiedTo = 0;
        for (int at = 0; at + 5 < bytes.length; at++) {
            if (bytes[at] != '\\' || bytes[at + 1] != 'u') {
                continue;
            }
            int codeUnit = 0;
            for (int digit = at + 2; digit < at + 6 && codeUnit >= 0; digit++) {
                int value = Character.digit(bytes[digit], 16);
                codeUnit = value < 0 ? -1 : codeUnit * 16 + value;
            }
            if (codeUnit < 0) {
                continue;
            }
            if (decoded == null) {
                decoded = new java.io.ByteArrayOutputStream(bytes.length);
            }
            decoded.write(bytes, copiedTo, at - copiedTo);
            char character = Character.isSurrogate((char) codeUnit) ? '?' : (char) codeUnit;
            decoded.writeBytes(String.valueOf(character).getBytes(StandardCharsets.UTF_8));
            copiedTo = at + 6;
            at += 5;
        }
        if (decoded == null) {
            return null;
        }
        decoded.write(bytes, copiedTo, bytes.length - copiedTo);
        return decoded.toByteArray();
    }

    // a repeated key is refused because the tree keeps only its last value, so the tree would not show every field
    private static final com.fasterxml.jackson.databind.ObjectReader SINGLE_DOCUMENT_READER = OBJECT_MAPPER.readerFor(JsonNode.class)
        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .without(com.fasterxml.jackson.core.JsonParser.Feature.ALLOW_COMMENTS)
        .without(com.fasterxml.jackson.core.JsonParser.Feature.ALLOW_YAML_COMMENTS);

    /**
     * {@code text} parsed as one JSON document with no comment, trailing content or repeated key, whose tree therefore
     * holds every field the text has, or {@code null} if it is not one.
     */
    private static JsonNode completeJsonDocument(String text) {
        try {
            return SINGLE_DOCUMENT_READER.readValue(text);
        } catch (Exception notCompleteDocument) {
            return null;
        }
    }

    private static String strictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString();
        } catch (java.nio.charset.CharacterCodingException notUtf8) {
            return null;
        }
    }

    /**
     * True if {@code contentType} declares a charset in which ASCII field names are not written as ASCII bytes (UTF-16,
     * UTF-32, EBCDIC, …) and the body, read in that charset, mentions a configured field. UTF-16 and UTF-32 without a
     * byte-order mark are read both big- and little-endian.
     */
    private boolean mentionsFieldInDeclaredCharset(byte[] bytes, String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return false;
        }
        java.nio.charset.Charset charset;
        try {
            charset = MediaType.parse(contentType).getCharset();
        } catch (RuntimeException unparseableContentType) {
            return false;
        }
        if (charset == null || (charset.canEncode() && Arrays.equals("az_".getBytes(charset), "az_".getBytes(StandardCharsets.US_ASCII)))) {
            return false;
        }
        List<java.nio.charset.Charset> readings = new ArrayList<>(List.of(charset));
        if (charset.name().startsWith("UTF-16")) {
            readings.addAll(List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE));
        } else if (charset.name().startsWith("UTF-32")
            && java.nio.charset.Charset.isSupported("UTF-32LE") && java.nio.charset.Charset.isSupported("UTF-32BE")) {
            readings.addAll(List.of(java.nio.charset.Charset.forName("UTF-32LE"), java.nio.charset.Charset.forName("UTF-32BE")));
        }
        for (java.nio.charset.Charset reading : readings) {
            if (mentionsSensitiveBodyField(new String(bytes, reading))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The body as the text a reader sees: a binary body as lenient UTF-8 (base64 would hide its field names and
     * values from redaction), anything else read without caching, because the clone shares the original's body,
     * which may be retained in the event log.
     */
    private static String bodyText(Body<?> body) {
        if (body instanceof BinaryBody) {
            byte[] bytes = body.getRawBytes();
            return bytes != null ? new String(bytes, StandardCharsets.UTF_8) : null;
        }
        return body.toStringWithoutCaching();
    }

    /**
     * True if the raw body text contains any configured sensitive field name
     * (case-insensitive). Used to decide whether an unparseable body might be hiding
     * a secret we failed to mask structurally — if no configured field name even
     * appears, there is nothing to fail closed over and the body is left intact.
     */
    private boolean mentionsSensitiveBodyField(String body) {
        if (containsSensitiveBodyFieldName(body)) {
            return true;
        }
        // a JSON unicode escape can spell a field name, and a lenient reader decodes it in a key
        if (body.contains("\\u") && containsSensitiveBodyFieldName(withJsonUnicodeEscapesDecoded(body))) {
            return true;
        }
        // so can a percent-encoded one, as a form or URL reader decodes it, once or twice
        if (sensitiveBodyFields.isEmpty() || body.indexOf('%') < 0) {
            return false;
        }
        String decoded = withPercentEscapesDecoded(body);
        return containsSensitiveBodyFieldName(decoded) || decoded.indexOf('%') >= 0 && containsSensitiveBodyFieldName(withPercentEscapesDecoded(decoded));
    }

    /** {@code text} with each {@code %HH} escape written as the character with that code, in one pass. */
    private static String withPercentEscapesDecoded(String text) {
        StringBuilder decoded = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int high = c == '%' && i + 2 < text.length() ? Character.digit(text.charAt(i + 1), 16) : -1;
            int low = high >= 0 ? Character.digit(text.charAt(i + 2), 16) : -1;
            if (low >= 0) {
                decoded.append((char) (high * 16 + low));
                i += 2;
            } else {
                decoded.append(c);
            }
        }
        return decoded.toString();
    }

    private boolean containsSensitiveBodyFieldName(String body) {
        String lower = body.toLowerCase(Locale.ROOT);
        for (String field : sensitiveBodyFields) {
            if (lower.contains(field.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** {@code text} with each JSON unicode escape written as the character it stands for. */
    private static String withJsonUnicodeEscapesDecoded(String text) {
        byte[] decoded = withJsonUnicodeEscapesDecoded(text.getBytes(StandardCharsets.UTF_8));
        return decoded == null ? text : new String(decoded, StandardCharsets.UTF_8);
    }

    /**
     * An SSE / streamed body is recognised by at least one line beginning with the
     * {@code data:} field name (the carriage return of a {@code \r\n} separator is
     * tolerated). A JSON document never reaches this check because it is handled by
     * the single-document path first.
     */
    private boolean isServerSentEventStream(String body) {
        for (int lineStart = 0; lineStart >= 0; ) {
            if (body.startsWith("data:", lineStart)) {
                return true;
            }
            int newline = body.indexOf('\n', lineStart);
            lineStart = newline < 0 ? -1 : newline + 1;
        }
        return false;
    }

    /**
     * Redact configured fields within each event's data in an SSE body, preserving the line / event structure
     * (including {@code \r\n} separators and {@code event:} / {@code id:} / {@code retry:} lines). An event with one
     * {@code data:} line is redacted on that line. An event whose {@code data:} lines are each a complete JSON object or
     * array is redacted line by line; any other multi-line event is read as a client reads it, its lines joined with
     * {@code \n}, and if that changes it is written back as a single {@code data:} line. A comment or a line that is not
     * an SSE field, and which names a configured field, is replaced by the placeholder.
     */
    private String redactSseBody(String body) {
        String[] lines = body.split("\n", -1);
        for (int eventStart = 0, at = 0; at <= lines.length; at++) {
            if (at == lines.length || withoutCarriageReturn(lines[at]).isEmpty()) {
                redactSseEvent(lines, eventStart, at);
                eventStart = at + 1;
            }
        }
        StringJoiner joined = new StringJoiner("\n");
        for (String line : lines) {
            if (line != null) {
                joined.add(line);
            }
        }
        return joined.toString();
    }

    /** Redacts the event in {@code lines[from, to)} in place; a line set to {@code null} is dropped. */
    private void redactSseEvent(String[] lines, int from, int to) {
        List<Integer> dataLines = dataLinesOf(lines, from, to);
        for (int at = from; at < to; at++) {
            if (!withoutCarriageReturn(lines[at]).startsWith("data:")) {
                lines[at] = redactSseNonDataLine(lines[at]);
            }
        }
        if (dataLines.size() < 2 || eachPayloadIsAJsonContainer(lines, dataLines)) {
            for (int dataLine : dataLines) {
                lines[dataLine] = withDataPayload(lines[dataLine], redactJsonPayloadOrSelf(dataPayload(lines[dataLine])));
            }
            return;
        }
        String data = joinedData(lines, dataLines);
        String redacted = redactEventData(data);
        if (redacted != data) {
            lines[dataLines.get(0)] = withDataPayload(lines[dataLines.get(0)], redacted);
            for (int at = 1; at < dataLines.size(); at++) {
                lines[dataLines.get(at)] = null;
            }
        }
    }

    private static boolean eachPayloadIsAJsonContainer(String[] lines, List<Integer> dataLines) {
        for (int dataLine : dataLines) {
            JsonNode payload = completeJsonDocument(dataPayload(lines[dataLine]));
            if (payload == null || !payload.isContainerNode()) {
                return false;
            }
        }
        return true;
    }

    private static List<Integer> dataLinesOf(String[] lines, int from, int to) {
        List<Integer> dataLines = new ArrayList<>();
        for (int at = from; at < to; at++) {
            if (lines[at] != null && withoutCarriageReturn(lines[at]).startsWith("data:")) {
                dataLines.add(at);
            }
        }
        return dataLines;
    }

    /** The data of an event as a client sees it: the payload of each of its {@code data:} lines, joined with {@code \n}. */
    private static String joinedData(String[] lines, List<Integer> dataLines) {
        StringJoiner data = new StringJoiner("\n");
        for (int dataLine : dataLines) {
            data.add(dataPayload(lines[dataLine]));
        }
        return data.toString();
    }

    private static String withoutCarriageReturn(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    /** The value of a {@code data:} line: what follows the field name, without one leading space or the trailing CR. */
    private static String dataPayload(String line) {
        String value = withoutCarriageReturn(line).substring("data:".length());
        return value.startsWith(" ") ? value.substring(1) : value;
    }

    private static String withDataPayload(String line, String payload) {
        String value = withoutCarriageReturn(line).substring("data:".length());
        return "data:" + (value.startsWith(" ") ? " " : "") + payload + (line.endsWith("\r") ? "\r" : "");
    }

    /**
     * An {@code event:}, {@code id:} or {@code retry:} line as written, so an event name such as {@code token_count} is
     * not clobbered; but an {@code event:} or {@code id:} value holding a configured field as a quoted JSON key
     * ({@code "api_key":}) has its value replaced. A comment or any other line is replaced if it names a configured
     * field: a client ignores it, but the fixture file would still show it.
     */
    private String redactSseNonDataLine(String line) {
        String text = withoutCarriageReturn(line);
        String cr = line.endsWith("\r") ? "\r" : "";
        if (text.startsWith("event:") || text.startsWith("id:")) {
            String name = text.substring(0, text.indexOf(':'));
            return hasQuotedSensitiveKey(text) ? name + ": " + UNPARSEABLE_BODY_PLACEHOLDER + cr : line;
        }
        if (text.isEmpty() || text.startsWith("retry:") || !mentionsSensitiveBodyField(text)) {
            return line;
        }
        return (text.startsWith(":") ? ": " : "") + UNPARSEABLE_BODY_PLACEHOLDER + cr;
    }

    /** True if {@code text} holds a configured field name in double quotes followed, after any spaces, by a colon. */
    private boolean hasQuotedSensitiveKey(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String field : sensitiveBodyFields) {
            String quoted = "\"" + field.toLowerCase(Locale.ROOT) + "\"";
            for (int at = lower.indexOf(quoted); at >= 0; at = lower.indexOf(quoted, at + 1)) {
                int after = at + quoted.length();
                while (after < lower.length() && Character.isWhitespace(lower.charAt(after))) {
                    after++;
                }
                if (after < lower.length() && lower.charAt(after) == ':') {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * An event's data, which may span lines, redacted as {@link #redactJsonPayloadOrSelf} does. Data that names a
     * configured field only once its line breaks are removed is replaced whole: a client that joins the lines without a
     * break reads that name, and a key split this way is matched by {@link #isSensitiveKey} too.
     */
    private String redactEventData(String data) {
        if (data.indexOf('\n') >= 0 && !mentionsSensitiveBodyField(data) && mentionsSensitiveBodyField(withoutLineBreaks(data))) {
            return UNPARSEABLE_BODY_PLACEHOLDER;
        }
        return redactJsonPayloadOrSelf(data);
    }

    private static String withoutLineBreaks(String text) {
        return text.replace("\r", "").replace("\n", "");
    }

    /** A configured field name, also when a line break has been written inside it (which a lenient reader accepts). */
    private boolean isSensitiveKey(String key) {
        return sensitiveBodyFields.contains(key)
            || ((key.indexOf('\n') >= 0 || key.indexOf('\r') >= 0) && sensitiveBodyFields.contains(withoutLineBreaks(key)));
    }

    /**
     * Redact configured fields in a single SSE {@code data:} payload when it is a
     * JSON object or array, or a JSON string holding one. A payload we cannot parse
     * as one but which still mentions a configured field name (e.g. a truncated event,
     * or a scalar followed by more text) is <b>failed closed</b> to the placeholder —
     * the same rationale as the non-SSE body path — rather than emitted raw. Any other
     * non-JSON marker ({@code [DONE]}, empty) is left intact. Returns {@code payload}
     * itself when nothing changes.
     */
    private String redactJsonPayloadOrSelf(String payload) {
        String trimmed = payload.trim();
        if (trimmed.isEmpty()) {
            return payload;
        }
        String redactedJson = redactJsonText(trimmed, 0);
        if (redactedJson != null) {
            return redactedJson == trimmed ? payload : redactedJson;
        }
        if (mentionsSensitiveBodyField(payload)) {
            return UNPARSEABLE_BODY_PLACEHOLDER;
        }
        return payload;
    }

    /**
     * How many levels of JSON written inside a JSON string value (an LLM tool call's {@code arguments}, a logged
     * request body) are searched for configured fields. A JSON-looking string nested deeper than this that names a
     * configured field is replaced by the placeholder rather than parsed, which bounds the work to this many re-parses.
     */
    static final int MAX_EMBEDDED_JSON_DEPTH = 3;

    /**
     * {@code text} with its configured fields redacted, if it is a JSON object or array, or a JSON string holding one:
     * {@code text} itself (the same instance) when it is a complete document with nothing to redact, a re-emitted
     * document when a field was redacted or the document was only readable leniently (comments, trailing content), or
     * {@code null} when it is not one, which includes a scalar with or without content after it, so the caller applies
     * its fail-closed rule.
     */
    private String redactJsonText(String text, int embeddedDepth) {
        JsonNode root = completeJsonDocument(text);
        if (root != null) {
            return redactParsedJson(root, text, true, embeddedDepth);
        }
        try {
            root = OBJECT_MAPPER.readTree(text);
        } catch (Exception notJson) {
            return null;
        }
        return root != null && root.isContainerNode() ? redactParsedJson(root, text, false, embeddedDepth) : null;
    }

    /** As {@link #redactJsonText}, for {@code text} already parsed as {@code root}. */
    private String redactParsedJson(JsonNode root, String text, boolean complete, int embeddedDepth) {
        try {
            if (root.isContainerNode()) {
                return redactJsonNode(root, embeddedDepth) || !complete ? OBJECT_MAPPER.writeValueAsString(root) : text;
            }
            if (root.isTextual() && complete) {
                String embedded = redactEmbeddedJson(root.textValue(), embeddedDepth + 1);
                if (embedded == null) {
                    return null;
                }
                return embedded == root.textValue() ? text : OBJECT_MAPPER.writeValueAsString(embedded);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException cannotWrite) {
            // treated as unparseable, so the caller fails closed
        }
        return null;
    }

    /**
     * A string value holding JSON, with its configured fields redacted: {@code value} itself (the same instance) when
     * it holds JSON with nothing to redact, the redacted JSON, the placeholder, or {@code null} to keep it as written.
     * Only a complete JSON document is redacted; a string readable only leniently (JSON followed by prose, such as
     * {@code [1] Paris}) is never replaced by its tree, so it is kept as written unless it opens with {@code {} or
     * {@code [} and names a configured field as a key ({@link #namesSensitiveKey}), when it becomes the placeholder. Past {@link #MAX_EMBEDDED_JSON_DEPTH} a
     * string is not parsed and becomes the placeholder only if it names a configured field.
     */
    private String redactEmbeddedJson(String value, int embeddedDepth) {
        if (!looksLikeEmbeddedJson(value) || !mayNameSensitiveField(value)) {
            return null;
        }
        if (embeddedDepth > MAX_EMBEDDED_JSON_DEPTH) {
            return namesSensitiveKey(value) ? UNPARSEABLE_BODY_PLACEHOLDER : null;
        }
        JsonNode root = completeJsonDocument(value);
        String redacted = root != null ? redactParsedJson(root, value, true, embeddedDepth) : null;
        if (redacted == null) {
            // prose that happens to start with a quote is left alone; a broken object or array is not
            boolean structured = value.trim().charAt(0) != '"';
            return structured && namesSensitiveKey(value) ? UNPARSEABLE_BODY_PLACEHOLDER : null;
        }
        return redacted == value ? value : redacted;
    }

    /**
     * True if {@code text} names a configured field the way a key is written, quoted or not, followed by a colon:
     * {@code "api_key":}, {@code \"api_key\"\n:}, {@code 'api_key':} or {@code api_key:}; a comment ({@code /*},
     * {@code //} or {@code #}) after the name also counts. The text is read as a nested layer would be: a backslash
     * before anything but {@code u} is dropped, an escaped {@code \n} or {@code \r} is a line break and {@code \t} a
     * space, a line break inside the name or after its last letter is skipped, JSON unicode escapes are decoded, and letters fold as {@link String#CASE_INSENSITIVE_ORDER}
     * folds them. Prose that only mentions a name, such as {@code 4096 token limit}, does not count.
     */
    private boolean namesSensitiveKey(String text) {
        String unescaped = withBackslashEscapesRead(text);
        return containsSensitiveKey(unescaped) || (unescaped.contains("\\u") && containsSensitiveKey(withJsonUnicodeEscapesDecoded(unescaped)));
    }

    /** {@code text} with {@code \n} and {@code \r} read as a line break, {@code \t} as a space, and any other backslash but one before {@code u} dropped. */
    private static String withBackslashEscapesRead(String text) {
        if (text.indexOf('\\') < 0) {
            return text;
        }
        StringBuilder read = new StringBuilder(text.length());
        for (int at = 0; at < text.length(); at++) {
            char character = text.charAt(at);
            char next = at + 1 < text.length() ? text.charAt(at + 1) : 0;
            if (character != '\\' || next == 'u') {
                read.append(character);
            } else if (next == 'n' || next == 'r') {
                // a line break, so nameEndAt skips it inside a name as it skips a raw one
                read.append('\n');
                at++;
            } else if (next == 't') {
                read.append(' ');
                at++;
            }
        }
        return read.toString();
    }

    private boolean containsSensitiveKey(String text) {
        for (String field : sensitiveBodyFields) {
            for (int at = 0; at < text.length(); at++) {
                int end = nameEndAt(text, at, field);
                if (end < 0) {
                    continue;
                }
                char before = at > 0 ? text.charAt(at - 1) : ' ';
                boolean quoted = before == '"' || before == '\'';
                if (!quoted && (Character.isLetterOrDigit(before) || before == '_')) {
                    continue;
                }
                int after = end;
                while (after < text.length() && (text.charAt(after) == '\n' || text.charAt(after) == '\r')) {
                    after++;
                }
                if (after < text.length() && (text.charAt(after) == '"' || text.charAt(after) == '\'')) {
                    after++;
                } else if (quoted) {
                    continue;
                }
                while (after < text.length() && Character.isWhitespace(text.charAt(after))) {
                    after++;
                }
                if (after < text.length() && (text.charAt(after) == ':' || text.charAt(after) == '#' || startsComment(text, after))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** A {@code /*} or {@code //} comment at {@code at}; a lone slash, as in a URL path, is not one. */
    private static boolean startsComment(String text, int at) {
        return text.charAt(at) == '/' && at + 1 < text.length() && (text.charAt(at + 1) == '*' || text.charAt(at + 1) == '/');
    }

    /** Where {@code name} ends if it is written at {@code at}, skipping a line break inside it, or {@code -1}. */
    private static int nameEndAt(String text, int at, String name) {
        int position = at;
        for (int letter = 0; letter < name.length(); letter++) {
            while (letter > 0 && position < text.length() && (text.charAt(position) == '\n' || text.charAt(position) == '\r')) {
                position++;
            }
            if (position >= text.length() || !text.regionMatches(true, position, name, letter, 1)) {
                return -1;
            }
            position++;
        }
        return position;
    }

    /** A string whose first non-blank character opens a JSON object, array or string. */
    private static boolean looksLikeEmbeddedJson(String value) {
        for (int at = 0; at < value.length(); at++) {
            char character = value.charAt(at);
            if (!Character.isWhitespace(character)) {
                return character == '{' || character == '[' || character == '"';
            }
        }
        return false;
    }

    /**
     * False only if {@code value} cannot hold a configured field as a JSON key: it is plain ASCII with no escape or
     * line break and does not contain any configured name. A backslash, a line break (which a lenient reader allows
     * inside a key) or a non-ASCII character could spell or case-fold to one.
     */
    private boolean mayNameSensitiveField(String value) {
        for (int at = 0; at < value.length(); at++) {
            char character = value.charAt(at);
            if (character == '\\' || character == '\n' || character == '\r' || character >= 0x80) {
                return true;
            }
        }
        return mentionsSensitiveBodyField(value);
    }

    /**
     * Recursively replace the value of any field whose name is in
     * {@link #sensitiveBodyFields} with the placeholder, and redact JSON written
     * inside string values ({@link #redactEmbeddedJson}).
     *
     * @return true if anything was redacted
     */
    private boolean redactJsonNode(JsonNode node, int embeddedDepth) {
        boolean redacted = false;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            List<String> toRedact = new ArrayList<>();
            Map<String, String> embedded = new LinkedHashMap<>();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitiveKey(field.getKey())) {
                    toRedact.add(field.getKey());
                } else if (field.getValue().isTextual()) {
                    String value = field.getValue().textValue();
                    String redactedValue = redactEmbeddedJson(value, embeddedDepth + 1);
                    if (redactedValue != null && redactedValue != value) {
                        embedded.put(field.getKey(), redactedValue);
                    }
                } else {
                    redacted |= redactJsonNode(field.getValue(), embeddedDepth);
                }
            }
            for (String name : toRedact) {
                object.put(name, REDACTED_PLACEHOLDER);
            }
            embedded.forEach(object::put);
            redacted |= !toRedact.isEmpty() || !embedded.isEmpty();
        } else if (node.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode array = (com.fasterxml.jackson.databind.node.ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                JsonNode child = array.get(index);
                if (child.isTextual()) {
                    String redactedValue = redactEmbeddedJson(child.textValue(), embeddedDepth + 1);
                    if (redactedValue != null && redactedValue != child.textValue()) {
                        array.set(index, com.fasterxml.jackson.databind.node.TextNode.valueOf(redactedValue));
                        redacted = true;
                    }
                } else {
                    redacted |= redactJsonNode(child, embeddedDepth);
                }
            }
        }
        return redacted;
    }

    private HttpSseResponse redactSseResponse(HttpSseResponse sseResponse) {
        HttpSseResponse redacted = HttpSseResponse.sseResponse();
        redacted.withStatusCode(sseResponse.getStatusCode());
        redacted.withCloseConnection(sseResponse.getCloseConnection());
        redacted.withCloseDelay(sseResponse.getCloseDelay());
        redacted.withKeepStreamOpen(sseResponse.getKeepStreamOpen());
        redacted.withTemplateType(sseResponse.getTemplateType());
        redacted.withDelay(sseResponse.getDelay());
        redacted.withPrimary(sseResponse.isPrimary());
        if (sseResponse.getEvents() != null) {
            redacted.withEvents(sensitiveBodyFields.isEmpty() ? sseResponse.getEvents() : redactSseEvents(sseResponse.getEvents()));
        }
        if (sseResponse.getHeaders() != null) {
            Headers headers = new Headers();
            for (Header header : sseResponse.getHeaders().getEntries()) {
                String name = header.getName().getValue();
                if (sensitiveHeaders.contains(name)) {
                    headers.withEntry(new Header(name, REDACTED_PLACEHOLDER));
                } else {
                    headers.withEntry(header);
                }
            }
            redacted.withHeaders(headers);
        }
        return redacted;
    }

    /**
     * Redact configured body fields in each event's data the same way a static SSE body's
     * {@code data:} lines are, building new events so the source expectation is never mutated.
     */
    private List<SseEvent> redactSseEvents(List<SseEvent> events) {
        List<SseEvent> redactedEvents = new ArrayList<>(events.size());
        for (SseEvent event : events) {
            if (event == null || (event.getData() == null && event.getComment() == null)) {
                redactedEvents.add(event);
            } else {
                // a comment is free text, so one that names a sensitive field is replaced whole
                String comment = event.getComment();
                redactedEvents.add(SseEvent.sseEvent()
                    .withEvent(event.getEvent())
                    .withData(event.getData() != null ? redactEventData(event.getData()) : null)
                    .withId(event.getId())
                    .withRetry(event.getRetry())
                    .withComment(comment != null && mentionsSensitiveBodyField(comment) ? UNPARSEABLE_BODY_PLACEHOLDER : comment)
                    .withDelay(event.getDelay()));
            }
        }
        return redactedEvents;
    }
}
