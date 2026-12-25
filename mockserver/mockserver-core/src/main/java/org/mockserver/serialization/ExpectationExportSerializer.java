package org.mockserver.serialization;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.mock.Expectation;
import org.mockserver.model.Body;
import org.mockserver.model.Cookie;
import org.mockserver.model.Header;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.LogEventRequestAndResponse;
import org.mockserver.model.MediaType;
import org.mockserver.model.NottableMatcherString;
import org.mockserver.model.NottableString;
import org.mockserver.model.Parameter;
import org.mockserver.model.RequestDefinition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

/**
 * Exports a list of {@link Expectation}s into third-party tooling formats —
 * OpenAPI 3 spec, Postman v2.1 collection, or a Bruno collection ZIP. Used
 * by the dashboard's Library / Export sub-tab and by direct API consumers
 * of {@code PUT /mockserver/retrieve?type=ACTIVE_EXPECTATIONS&format=...}.
 *
 * <p>The conversions are deliberately pragmatic: positive-string matchers
 * round-trip cleanly, while NottableString negation, regex bodies, callbacks,
 * forwards, templates, and errors are exported as best-effort placeholders.
 * Importers will not see the full MockServer matcher semantics — these
 * formats are designed for client requests + response examples, not full
 * mock-server expectation graphs.
 */
public class ExpectationExportSerializer {

    private static final String OPENAPI_VERSION = "3.0.3";

    /**
     * The fixed set of HTTP methods OpenAPI 3.0 permits as path-item operation
     * keys (lower-case). A recorded {@code CONNECT} (proxy mode) or any
     * arbitrary/whitespace method is not one of these and must NOT be emitted as
     * an operation key — doing so produces a schema-invalid document.
     */
    private static final Set<String> OPENAPI_METHODS = new HashSet<>(Arrays.asList(
        "get", "put", "post", "delete", "options", "head", "patch", "trace"));

    /** Matches OpenAPI path-template placeholders, e.g. the {@code {orderId}} in {@code /orders/{orderId}}. */
    private static final Pattern PATH_TEMPLATE = Pattern.compile("\\{([^/{}]+)}");
    private static final String POSTMAN_SCHEMA =
        "https://schema.getpostman.com/json/collection/v2.1.0/collection.json";
    private static final String COLLECTION_NAME = "MockServer Exported Expectations";
    private static final String PATH_SAFE = "/!$&'()*+,;=:@";
    private static final String QUERY_SAFE = "/?!$'()*,;:@";
    private static final Set<String> BRUNO_METHODS = new HashSet<>(Arrays.asList(
        "get", "post", "put", "delete", "patch", "options", "head", "connect", "trace"));
    private static final Pattern BRUNO_BARE_KEY = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|-][A-Za-z0-9!#$%&'*+.^_`|~-]*");
    private static final String BRUNO_TRIPLE_QUOTE = "'''";
    // Bruno and Postman fill in {{name}} from their variables, and the Bruno CLI from the whole environment
    private static final String VARIABLE_MARKER = "{{";
    private static final String COLLECTION_DESCRIPTION =
        "Generated from MockServer's active expectations via the /mockserver/retrieve endpoint. " +
            "Matcher semantics (NottableString.not, regex bodies, etc.) are not exported.";

    private final MockServerLogger mockServerLogger;
    private final ObjectMapper objectMapper;

    public ExpectationExportSerializer(MockServerLogger mockServerLogger) {
        this.mockServerLogger = mockServerLogger;
        this.objectMapper = ObjectMapperFactory.createObjectMapper();
    }

    // -----------------------------------------------------------------------
    // OpenAPI 3
    // -----------------------------------------------------------------------

    public String serializeAsOpenApi(List<Expectation> expectations) {
        StringWriter writer = new StringWriter();
        try {
            writeOpenApi(expectations, writer);
            return writer.toString();
        } catch (IOException e) {
            return openApiFailure(e);
        }
    }

    /**
     * As {@link #serializeAsOpenApi}, writing the document to {@code writer} rather than building it as one
     * String. Operations are merged by path and method, so the document is built whole before it is written.
     * A failure part-way leaves what was written: discard it and answer {@link #openApiFailure} instead.
     */
    public void writeOpenApi(List<Expectation> expectations, Writer writer) throws IOException {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("openapi", OPENAPI_VERSION);
        ObjectNode info = root.putObject("info");
        info.put("title", COLLECTION_NAME);
        info.put("version", "1.0.0");
        info.put("description", COLLECTION_DESCRIPTION);

        ObjectNode paths = root.putObject("paths");
        // Defect 3: operationId must be unique across the whole document.
        Set<String> emittedOperationIds = new HashSet<>();
        for (Expectation expectation : expectations) {
            addOpenApiOperation(paths, expectation, emittedOperationIds);
        }
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(writer, root);
    }

    /**
     * Logs a failure to write an OpenAPI document and returns the document answered in its place.
     */
    public String openApiFailure(IOException e) {
        if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.INFO)) {
            mockServerLogger.logEvent(new org.mockserver.log.model.LogEntry()
                .setType(org.mockserver.log.model.LogEntry.LogMessageType.EXCEPTION)
                .setMessageFormat("exception while serialising expectations as OpenAPI: " + e.getMessage()));
        }
        // Return a minimal but schema-VALID OpenAPI document rather than "{}".
        return "{\"openapi\":\"" + OPENAPI_VERSION + "\","
            + "\"info\":{\"title\":\"" + COLLECTION_NAME + "\",\"version\":\"1.0\"},"
            + "\"paths\":{}}";
    }

    private void addOpenApiOperation(ObjectNode paths, Expectation expectation, Set<String> emittedOperationIds) {
        if (!(expectation.getHttpRequest() instanceof HttpRequest)) {
            return;
        }
        HttpRequest req = (HttpRequest) expectation.getHttpRequest();

        // Defect 2: never export the POSITIVE form of a negated path/method
        // matcher — that would invert the meaning. Schema matchers
        // and date-time matchers (NottableMatcherString) likewise carry no literal path/method string.
        if (isNegatedOrSchema(req.getPath()) || isNegatedOrSchema(req.getMethod())) {
            if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.INFO)) {
                mockServerLogger.logEvent(new org.mockserver.log.model.LogEntry()
                    .setType(org.mockserver.log.model.LogEntry.LogMessageType.INFO)
                    .setMessageFormat("skipping OpenAPI export of expectation " + expectation.getId()
                        + " because a negated or schema path/method matcher cannot be represented as an OpenAPI operation"));
            }
            return;
        }

        // Defect 4: OpenAPI path keys must always start with "/", and an empty
        // path must normalise to "/".
        String rawPath = stringValue(req.getPath(), "/");
        if (rawPath.isEmpty()) {
            rawPath = "/";
        }
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;

        String method = stringValue(req.getMethod(), "get").trim().toLowerCase();
        if (method.isEmpty()) {
            method = "get";
        }
        // Defect 2: OpenAPI 3.0 only permits a fixed set of methods as path-item
        // operation keys. A recorded CONNECT (proxy mode) or an arbitrary/whitespace
        // method would produce a schema-invalid document, so skip the operation.
        if (!OPENAPI_METHODS.contains(method)) {
            if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.INFO)) {
                mockServerLogger.logEvent(new org.mockserver.log.model.LogEntry()
                    .setType(org.mockserver.log.model.LogEntry.LogMessageType.INFO)
                    .setMessageFormat("skipping OpenAPI export of expectation " + expectation.getId()
                        + " because HTTP method \"" + stringValue(req.getMethod(), "")
                        + "\" is not a valid OpenAPI 3.0 operation"));
            }
            return;
        }

        ObjectNode pathItem = paths.has(path)
            ? (ObjectNode) paths.get(path)
            : paths.putObject(path);

        // Defect 3: same path + method must not overwrite — merge responses
        // into the existing operation instead of replacing it.
        if (pathItem.has(method)) {
            ObjectNode existing = (ObjectNode) pathItem.get(method);
            ObjectNode existingResponses = existing.has("responses")
                ? (ObjectNode) existing.get("responses")
                : existing.putObject("responses");
            addOpenApiResponses(existingResponses, expectation.getHttpResponse());
            return;
        }

        ObjectNode operation = pathItem.putObject(method);
        operation.put("summary", method.toUpperCase() + " " + path);
        // Defect 3: operationId must be unique across the whole document. A
        // distinct operation that reuses an explicit expectation id is
        // disambiguated with a deterministic numeric suffix.
        operation.put("operationId", uniqueOperationId(expectation.getId(), emittedOperationIds));

        // Parameters: query + path + headers. Negated/schema matchers are
        // omitted rather than exported in their positive form (Defect 2).
        ArrayNode parameters = operation.putArray("parameters");
        addOpenApiParameters(parameters, req.getQueryStringParameters(), "query", path);
        Set<String> emittedPathParams = addOpenApiParameters(parameters, req.getPathParameters(), "path", path);
        if (req.getHeaders() != null) {
            for (Header header : req.getHeaders().getEntries()) {
                if (isNegatedOrSchema(header.getName())) {
                    continue;
                }
                ObjectNode p = parameters.addObject();
                p.put("name", header.getName().getValue());
                p.put("in", "header");
                p.put("required", false);
                ObjectNode schema = p.putObject("schema");
                schema.put("type", "string");
            }
        }
        // Defect 1: every {name} placeholder in the path key MUST have a matching
        // in:path parameter, else the document is schema-invalid. Synthesise one
        // for any placeholder not already covered by an emitted path parameter.
        addSyntheticPathParameters(parameters, path, emittedPathParams);
        if (parameters.isEmpty()) {
            operation.remove("parameters");
        }

        // Response: take the httpResponse on the expectation as the canonical
        // example. Other action types (forward / template / etc.) export an
        // empty 200 response since they're dynamic.
        ObjectNode responses = operation.putObject("responses");
        addOpenApiResponses(responses, expectation.getHttpResponse());
    }

    private void addOpenApiResponses(ObjectNode responses, HttpResponse response) {
        if (response != null) {
            int code = response.getStatusCode() != null ? response.getStatusCode() : 200;
            String codeKey = String.valueOf(code);
            ObjectNode respNode = responses.has(codeKey)
                ? (ObjectNode) responses.get(codeKey)
                : responses.putObject(codeKey);
            if (!respNode.has("description")) {
                respNode.put("description",
                    response.getReasonPhrase() != null ? response.getReasonPhrase() : "OK");
            }
            addOpenApiBody(respNode, response.getBody(), response.getBodyAsText(),
                response.getFirstHeader("content-type"));
        } else if (responses.isEmpty()) {
            ObjectNode okNode = responses.putObject("200");
            okNode.put("description", "Dynamic response (forward / callback / template / error / LLM)");
        }
    }

    /**
     * Defect 5: emit a media-type entry with the correct body fidelity.
     * Prefers an explicit Content-Type header for the media-type key; branches
     * on the {@link Body} subtype; never emits a matcher pattern as a literal
     * example and represents binary bodies as a binary schema rather than a
     * base64 text example.
     */
    private void addOpenApiBody(ObjectNode respNode, Body<?> body,
                                String bodyString, String contentTypeHeader) {
        if (body == null) {
            if (bodyString == null || bodyString.isEmpty()) {
                return;
            }
            // No structured body but a string is available (e.g. captured pairs).
            String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : detectContentType(bodyString);
            emitExample(respNode, mediaType, bodyString);
            return;
        }

        Body.Type type = body.getType();
        switch (type) {
            case BINARY: {
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "application/octet-stream";
                ObjectNode mediaTypeNode = respNode.putObject("content").putObject(mediaType);
                ObjectNode schema = mediaTypeNode.putObject("schema");
                schema.put("type", "string");
                schema.put("format", "binary");
                return;
            }
            case JSON: {
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "application/json";
                emitExample(respNode, mediaType, bodyString);
                return;
            }
            case XML: {
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "application/xml";
                emitExample(respNode, mediaType, bodyString);
                return;
            }
            case PARAMETERS: {
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "application/x-www-form-urlencoded";
                emitExample(respNode, mediaType, bodyString);
                return;
            }
            case STRING: {
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "text/plain";
                emitExample(respNode, mediaType, bodyString);
                return;
            }
            case REGEX:
            case FUZZY:
            case JSON_SCHEMA:
            case JSON_PATH:
            case XPATH:
            case XML_SCHEMA: {
                // Matcher-only bodies: never emit the raw pattern as a literal
                // example. Describe it instead so the meaning isn't inverted.
                String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : "text/plain";
                ObjectNode mediaTypeNode = respNode.putObject("content").putObject(mediaType);
                mediaTypeNode.putObject("schema")
                    .put("type", "string")
                    .put("description", "matcher body (" + type + ") — pattern not exported as a literal value");
                return;
            }
            default: {
                if (bodyString != null && !bodyString.isEmpty()) {
                    String mediaType = isNotBlank(contentTypeHeader) ? contentTypeHeader : detectContentType(bodyString);
                    emitExample(respNode, mediaType, bodyString);
                }
            }
        }
    }

    private void emitExample(ObjectNode respNode, String mediaType, String bodyString) {
        ObjectNode mediaTypeNode = respNode.putObject("content").putObject(mediaType);
        // A JSON example must be the JSON value itself: written as a string, an importer serves the string literal.
        JsonNode jsonExample = MediaType.parse(mediaType).isJson() ? parseJsonOrNull(bodyString) : null;
        if (jsonExample != null) {
            mediaTypeNode.set("example", jsonExample);
        } else {
            mediaTypeNode.put("example", bodyString != null ? bodyString : "");
        }
    }

    private JsonNode parseJsonOrNull(String bodyString) {
        if (bodyString == null || bodyString.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(bodyString);
        } catch (JsonProcessingException notJson) {
            return null;
        }
    }

    /**
     * Emits parameters for one location and returns the set of {@code in:path}
     * parameter names actually emitted (empty for non-path locations). The
     * caller uses that set to synthesise any uncovered path placeholders
     * (Defect 1).
     */
    private Set<String> addOpenApiParameters(ArrayNode parameters,
                                             org.mockserver.model.Parameters params,
                                             String location,
                                             String path) {
        Set<String> emittedPathParams = new LinkedHashSet<>();
        if (params == null) {
            return emittedPathParams;
        }
        for (Parameter parameter : params.getEntries()) {
            // Omit negated/schema parameter matchers rather than emitting their
            // positive form (Defect 2).
            if (isNegatedOrSchema(parameter.getName())) {
                continue;
            }
            String name = parameter.getName().getValue();
            // Defect 1: an in:path parameter is only valid when the path key
            // actually contains the matching {name} template segment. Omit it
            // otherwise rather than emitting a schema-INVALID parameter.
            if ("path".equals(location) && (name == null || !path.contains("{" + name + "}"))) {
                continue;
            }
            ObjectNode p = parameters.addObject();
            p.put("name", name);
            p.put("in", location);
            p.put("required", "path".equals(location));
            ObjectNode schema = p.putObject("schema");
            schema.put("type", "string");
            if (parameter.getValues() != null && !parameter.getValues().isEmpty()) {
                NottableString first = parameter.getValues().get(0);
                if (!isNegatedOrSchema(first)) {
                    schema.put("example", first.getValue());
                }
            }
            if ("path".equals(location)) {
                emittedPathParams.add(name);
            }
        }
        return emittedPathParams;
    }

    /**
     * Defect 1: every {@code {name}} placeholder in the path key must be declared
     * as an {@code in:path} parameter, otherwise swagger-parser rejects the
     * document ("Declared path parameter ... needs to be defined as a path
     * parameter"). Synthesise a {@code required:true, type:string} parameter for
     * any placeholder not already covered by an emitted path parameter.
     */
    private void addSyntheticPathParameters(ArrayNode parameters, String path, Set<String> emittedPathParams) {
        Set<String> seen = new LinkedHashSet<>(emittedPathParams);
        Matcher matcher = PATH_TEMPLATE.matcher(path);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (seen.add(name)) {
                ObjectNode p = parameters.addObject();
                p.put("name", name);
                p.put("in", "path");
                p.put("required", true);
                p.putObject("schema").put("type", "string");
            }
        }
    }

    /**
     * Defect 3: returns an operationId that has not yet been emitted in this
     * document. If {@code base} is already taken (a DISTINCT operation reusing an
     * explicit expectation id), a deterministic numeric suffix is appended.
     */
    private String uniqueOperationId(String base, Set<String> emittedOperationIds) {
        String candidate = base;
        int suffix = 2;
        while (!emittedOperationIds.add(candidate)) {
            candidate = base + "-" + suffix++;
        }
        return candidate;
    }

    /**
     * True when the matcher is negated ({@code NottableString.isNot()}) or is a
     * schema or date-time matcher ({@link NottableMatcherString}) whose value is not
     * a literal string. Either case means the raw value must NOT be
     * emitted as a positive literal in the exported OpenAPI document.
     */
    private boolean isNegatedOrSchema(NottableString s) {
        if (s == null) {
            return false;
        }
        return Boolean.TRUE.equals(s.isNot()) || s instanceof NottableMatcherString;
    }

    // -----------------------------------------------------------------------
    // Postman Collection v2.1
    // -----------------------------------------------------------------------

    public String serializeAsPostmanCollection(List<Expectation> expectations) {
        StringWriter writer = new StringWriter();
        try {
            writePostmanCollection(expectations, writer);
            return writer.toString();
        } catch (IOException e) {
            return postmanFailure(e);
        }
    }

    /**
     * As {@link #serializeAsPostmanCollection}, writing the collection to {@code writer} one item at a time
     * rather than building it as one tree and one String. A failure part-way leaves what was written:
     * discard it and answer {@link #postmanFailure} instead.
     */
    public void writePostmanCollection(List<Expectation> expectations, Writer writer) throws IOException {
        try (JsonGenerator generator = objectMapper.writerWithDefaultPrettyPrinter().createGenerator(writer)) {
            generator.writeStartObject();
            ObjectNode info = objectMapper.createObjectNode();
            info.put("name", COLLECTION_NAME);
            info.put("description", COLLECTION_DESCRIPTION);
            info.put("schema", POSTMAN_SCHEMA);
            generator.writeFieldName("info");
            objectMapper.writeTree(generator, info);

            generator.writeArrayFieldStart("item");
            for (Expectation expectation : expectations) {
                ObjectNode item = objectMapper.createObjectNode();
                addPostmanItem(item, expectation);
                objectMapper.writeTree(generator, item);
            }
            generator.writeEndArray();

            // Suggest a baseUrl variable so the collection isn't pinned to localhost.
            ArrayNode variables = objectMapper.createArrayNode();
            ObjectNode baseUrlVar = variables.addObject();
            baseUrlVar.put("key", "baseUrl");
            baseUrlVar.put("value", "http://localhost:1080");
            generator.writeFieldName("variable");
            objectMapper.writeTree(generator, variables);
            generator.writeEndObject();
        }
    }

    /**
     * Logs a failure to write a Postman collection and returns the document answered in its place.
     */
    public String postmanFailure(IOException e) {
        if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.INFO)) {
            mockServerLogger.logEvent(new org.mockserver.log.model.LogEntry()
                .setType(org.mockserver.log.model.LogEntry.LogMessageType.EXCEPTION)
                .setMessageFormat("exception while serialising expectations as Postman: " + e.getMessage()));
        }
        return "{}";
    }

    private void addPostmanItem(ObjectNode item, Expectation expectation) {
        HttpRequest req = expectation.getHttpRequest() instanceof HttpRequest
            ? (HttpRequest) expectation.getHttpRequest()
            : new HttpRequest();
        String method = stringValue(req.getMethod(), "GET");
        String path = stringValue(req.getPath(), "/");
        List<String> notes = new ArrayList<>();
        String writtenMethod = method.toUpperCase();
        if (method.contains(VARIABLE_MARKER)) {
            notes.add("The method is written as GET, because Postman would replace the variable reference it holds with a variable's value.");
            writtenMethod = "GET";
        } else if (!writtenMethod.equals(method)) {
            notes.add("The method is written in upper case.");
        }
        String name = writtenMethod + " " + path;
        if (name.contains(VARIABLE_MARKER)) {
            name = writtenMethod + " request";
            notes.add("The item name is written as \"" + name + "\", because Postman would replace the variable reference the path holds with a variable's value.");
        }
        item.put("name", name);

        ObjectNode request = item.putObject("request");
        request.put("method", writtenMethod);

        // Headers
        ArrayNode headerArr = request.putArray("header");
        int position = 0;
        for (String[] header : requestHeaderLines(req)) {
            position++;
            if (header[0].contains(VARIABLE_MARKER) || header[1].contains(VARIABLE_MARKER)) {
                notes.add("Header " + position + " is left out, because Postman would replace the variable reference it holds with a variable's value.");
            } else {
                ObjectNode h = headerArr.addObject();
                h.put("key", header[0]);
                h.put("value", header[1]);
            }
        }

        // URL
        ObjectNode url = request.putObject("url");
        // percent-encoded, so no character of the path is read as a variable, query or fragment
        String pathSlash = encodeUrlComponent(path.startsWith("/") ? path : "/" + path, PATH_SAFE, true);
        url.put("raw", "{{baseUrl}}" + pathSlash);
        ArrayNode hostArr = url.putArray("host");
        hostArr.add("{{baseUrl}}");
        ArrayNode pathSegments = url.putArray("path");
        for (String segment : pathSlash.split("/")) {
            if (!segment.isEmpty()) {
                pathSegments.add(segment);
            }
        }
        if (!req.getQueryStringParameterList().isEmpty()) {
            ArrayNode queryArr = url.putArray("query");
            for (Parameter p : req.getQueryStringParameterList()) {
                List<NottableString> values = p.getValues() == null || p.getValues().isEmpty()
                    ? Collections.singletonList(NottableString.string("")) : p.getValues();
                for (NottableString value : values) {
                    ObjectNode q = queryArr.addObject();
                    q.put("key", encodeUrlComponent(p.getName().getValue(), QUERY_SAFE, false));
                    q.put("value", encodeUrlComponent(value.getValue(), QUERY_SAFE, false));
                }
            }
        }

        // Body
        String requestBody = req.getBodyAsText();
        if (requestBody != null && requestBody.contains(VARIABLE_MARKER)) {
            notes.add("The request body is left out, because Postman would replace the variable reference it holds with a variable's value.");
        } else if (requestBody != null && !requestBody.isEmpty()) {
            ObjectNode body = request.putObject("body");
            body.put("mode", "raw");
            body.put("raw", requestBody);
            ObjectNode options = body.putObject("options");
            ObjectNode raw = options.putObject("raw");
            raw.put("language", "json");
        }

        // Response example
        HttpResponse response = expectation.getHttpResponse();
        ArrayNode responseArr = item.putArray("response");
        if (response != null) {
            ObjectNode resp = responseArr.addObject();
            int code = response.getStatusCode() != null ? response.getStatusCode() : 200;
            resp.put("name", "Example response");
            String reasonPhrase = response.getReasonPhrase() != null ? response.getReasonPhrase() : HttpResponseStatus.valueOf(code).reasonPhrase();
            if (reasonPhrase.contains(VARIABLE_MARKER)) {
                reasonPhrase = HttpResponseStatus.valueOf(code).reasonPhrase();
                notes.add("The example response reason phrase is written as \"" + reasonPhrase + "\", because Postman would replace the variable reference it holds with a variable's value.");
            }
            resp.put("status", reasonPhrase);
            resp.put("code", code);
            String bodyString = response.getBodyAsText();
            if (bodyString != null && bodyString.contains(VARIABLE_MARKER)) {
                notes.add("The example response body is left out, because Postman would replace the variable reference it holds with a variable's value.");
            } else if (bodyString != null) {
                resp.put("body", bodyString);
            }
            ArrayNode respHeaders = resp.putArray("header");
            int responsePosition = 0;
            for (Header h : response.getHeaderList()) {
                List<NottableString> values = h.getValues() == null || h.getValues().isEmpty()
                    ? Collections.singletonList(NottableString.string("")) : h.getValues();
                for (NottableString value : values) {
                    responsePosition++;
                    if (h.getName().getValue().contains(VARIABLE_MARKER) || value.getValue().contains(VARIABLE_MARKER)) {
                        notes.add("Example response header " + responsePosition + " is left out, because Postman would replace the variable reference it holds with a variable's value.");
                    } else {
                        ObjectNode hn = respHeaders.addObject();
                        hn.put("key", h.getName().getValue());
                        hn.put("value", value.getValue());
                    }
                }
            }
            // The body's content type is served as Content-Type when no header sets one, so the example carries it.
            if (!response.containsHeader("Content-Type") && response.getBody() != null && isNotBlank(response.getBody().getContentType())) {
                if (response.getBody().getContentType().contains(VARIABLE_MARKER)) {
                    notes.add("The example response Content-Type is left out, because Postman would replace the variable reference it holds with a variable's value.");
                } else {
                    ObjectNode hn = respHeaders.addObject();
                    hn.put("key", "Content-Type");
                    hn.put("value", response.getBody().getContentType());
                }
            }
        }
        if (!notes.isEmpty()) {
            request.put("description", String.join("\n", notes));
        }
    }

    // -----------------------------------------------------------------------
    // Bruno (collection ZIP — multiple .bru files + bruno.json)
    // -----------------------------------------------------------------------

    public byte[] serializeAsBrunoCollection(List<Expectation> expectations) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            writeBrunoCollection(expectations, baos);
            return baos.toByteArray();
        } catch (IOException e) {
            return brunoFailure(e);
        }
    }

    /**
     * As {@link #serializeAsBrunoCollection}, writing the zip to {@code out} rather than into an array of its
     * own; {@code out} is closed. A failure part-way leaves what was written: discard it and answer
     * {@link #brunoFailure} instead.
     */
    public void writeBrunoCollection(List<Expectation> expectations, OutputStream out) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            // Manifest
            writeZipEntry(zip, "bruno.json", brunoManifest());
            // Environment with baseUrl
            writeZipEntry(zip, "environments/local.bru", brunoEnvironment());

            // One .bru file per expectation
            Map<String, Integer> nameCounts = new LinkedHashMap<>();
            int seq = 1;
            for (Expectation expectation : expectations) {
                String filename = brunoFilename(expectation, nameCounts);
                writeZipEntry(zip, filename, brunoRequestFile(expectation, seq++));
            }

            zip.finish();
        }
    }

    /**
     * Logs a failure to write a Bruno collection and returns the bytes answered in its place.
     */
    public byte[] brunoFailure(IOException e) {
        if (mockServerLogger.isEnabledForInstance(org.slf4j.event.Level.INFO)) {
            mockServerLogger.logEvent(new org.mockserver.log.model.LogEntry()
                .setType(org.mockserver.log.model.LogEntry.LogMessageType.EXCEPTION)
                .setMessageFormat("exception while serialising expectations as Bruno: " + e.getMessage()));
        }
        return new byte[0];
    }

    private String brunoManifest() {
        try {
            ObjectNode manifest = objectMapper.createObjectNode();
            manifest.put("version", "1");
            manifest.put("name", COLLECTION_NAME);
            manifest.put("type", "collection");
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest);
        } catch (JsonProcessingException e) {
            return "{\"version\":\"1\",\"type\":\"collection\"}";
        }
    }

    private String brunoEnvironment() {
        return "vars {\n  baseUrl: http://localhost:1080\n}\n";
    }

    private String brunoFilename(Expectation expectation, Map<String, Integer> nameCounts) {
        HttpRequest req = expectation.getHttpRequest() instanceof HttpRequest
            ? (HttpRequest) expectation.getHttpRequest()
            : new HttpRequest();
        String method = stringValue(req.getMethod(), "GET").toLowerCase();
        String path = stringValue(req.getPath(), "root");
        String base = sanitiseFilename(method + path);
        int count = nameCounts.merge(base, 1, Integer::sum);
        return count == 1 ? base + ".bru" : base + "-" + count + ".bru";
    }

    private String sanitiseFilename(String name) {
        // Bruno filenames map onto disk; strip non-alphanumeric to dashes.
        String sanitised = name.replaceAll("[^a-zA-Z0-9]+", "-").replaceAll("^-|-$", "");
        if (sanitised.isEmpty()) {
            sanitised = "request";
        }
        if (sanitised.length() > 80) {
            sanitised = sanitised.substring(0, 80);
        }
        return sanitised;
    }

    private String brunoRequestFile(Expectation expectation, int seq) {
        HttpRequest req = expectation.getHttpRequest() instanceof HttpRequest
            ? (HttpRequest) expectation.getHttpRequest()
            : new HttpRequest();
        List<String> notes = new ArrayList<>();
        String method = stringValue(req.getMethod(), "GET");
        if (method.isEmpty()) {
            method = "GET";
        }
        // a standard method has a block of its own; any other is written in an http block, as Bruno does
        boolean standardMethod = method.equals(method.toUpperCase()) && BRUNO_METHODS.contains(method.toLowerCase());
        String customMethod = standardMethod ? null : brunoValue(method);
        if (!standardMethod && (customMethod == null || method.contains(VARIABLE_MARKER))) {
            notes.add("the method is written as GET, because it cannot be written as a Bruno value");
            method = "GET";
            standardMethod = true;
        }
        String path = stringValue(req.getPath(), "/");
        String pathSlash = encodeUrlComponent(path.startsWith("/") ? path : "/" + path, PATH_SAFE, true);

        StringBuilder out = new StringBuilder();
        out.append("meta {\n");
        String name = brunoValue(method + ' ' + path);
        if (name == null) {
            name = method + " request " + seq;
            notes.add("the request name is written as \"" + name + "\", because the path cannot be written as a Bruno value");
        }
        out.append("  name: ").append(name).append('\n');
        out.append("  type: http\n");
        out.append("  seq: ").append(seq).append('\n');
        out.append("}\n\n");

        if (standardMethod) {
            out.append(method.toLowerCase()).append(" {\n");
        } else {
            out.append("http {\n  method: ").append(customMethod).append('\n');
        }
        out.append("  url: {{baseUrl}}").append(pathSlash);
        String separator = "?";
        for (Parameter p : req.getQueryStringParameterList()) {
            List<NottableString> values = p.getValues() == null || p.getValues().isEmpty()
                ? Collections.singletonList(NottableString.string("")) : p.getValues();
            for (NottableString value : values) {
                out.append(separator).append(encodeUrlComponent(p.getName().getValue(), QUERY_SAFE, false))
                    .append('=').append(encodeUrlComponent(value.getValue(), QUERY_SAFE, false));
                separator = "&";
            }
        }
        out.append('\n');
        out.append("}\n");

        StringBuilder headers = new StringBuilder();
        int position = 0;
        for (String[] header : requestHeaderLines(req)) {
            position++;
            String key = brunoKey(header[0]);
            String value = brunoValue(header[1]);
            if (header[0].contains(VARIABLE_MARKER) || header[1].contains(VARIABLE_MARKER)) {
                notes.add("header " + position + " is left out, because Bruno would replace the variable reference it holds with a variable's value");
            } else if (key == null) {
                notes.add("header " + position + " is left out, because its name cannot be written as a Bruno key");
            } else if (value == null) {
                notes.add("header " + position + " is left out, because its value cannot be written as a Bruno value");
            } else {
                headers.append("  ").append(key).append(": ").append(value).append('\n');
            }
        }
        if (headers.length() > 0) {
            out.append("\nheaders {\n").append(headers).append("}\n");
        }

        String requestBody = req.getBodyAsText();
        if (requestBody != null && !requestBody.isEmpty()) {
            if (requestBody.contains(VARIABLE_MARKER)) {
                notes.add("the request body is left out, because Bruno would replace the variable reference it holds with a variable's value");
            } else {
                if (requestBody.indexOf('\r') >= 0) {
                    notes.add("Bruno reads each carriage return in the request body as a line break");
                }
                String mode = detectContentType(requestBody).contains("json") ? "json" : "text";
                out.append("\nbody:").append(mode).append(" {\n");
                appendIndentedLines(out, "  ", requestBody);
                out.append("}\n");
            }
        }

        // the docs block carries the response example, which .bru has no block for, and a note for each
        // part of the request that is left out or changed
        StringBuilder docs = new StringBuilder();
        HttpResponse response = expectation.getHttpResponse();
        if (response != null) {
            docs.append("  Expected response: ")
                .append(response.getStatusCode() != null ? response.getStatusCode() : 200)
                .append('\n');
            String bodyString = response.getBodyAsText();
            if (bodyString != null && !bodyString.isEmpty()) {
                if (bodyString.contains(VARIABLE_MARKER)) {
                    notes.add("the response body is left out, because Bruno would replace the variable reference it holds with a variable's value");
                } else if (bodyString.indexOf('\n') < 0 && bodyString.indexOf('\r') < 0) {
                    docs.append("  Body: ").append(bodyString).append('\n');
                } else {
                    if (bodyString.indexOf('\r') >= 0) {
                        notes.add("Bruno reads each carriage return in the response body as a line break");
                    }
                    docs.append("  Body:\n");
                    appendIndentedLines(docs, "    ", bodyString);
                }
            }
        }
        for (String note : notes) {
            docs.append("  Note: ").append(note).append('\n');
        }
        if (docs.length() > 0) {
            out.append("\ndocs {\n").append(docs).append("}\n");
        }

        return out.toString();
    }

    /**
     * Each line of {@code text}, split as Bruno splits a text block, after {@code indent}, so that no line
     * starts with the } that ends a block.
     */
    private static void appendIndentedLines(StringBuilder out, String indent, String text) {
        for (String line : text.split("\r\n|\r|\n", -1)) {
            out.append(indent).append(line).append('\n');
        }
    }

    /**
     * Each value of each request header as a name and value, with the cookies as one Cookie header when no
     * header sets them.
     */
    private static List<String[]> requestHeaderLines(HttpRequest req) {
        List<String[]> lines = new ArrayList<>();
        for (Header header : req.getHeaderList()) {
            List<NottableString> values = header.getValues() == null || header.getValues().isEmpty()
                ? Collections.singletonList(NottableString.string("")) : header.getValues();
            for (NottableString value : values) {
                lines.add(new String[]{header.getName().getValue(), value.getValue()});
            }
        }
        if (!req.getCookieList().isEmpty() && !req.containsHeader("Cookie")) {
            StringBuilder cookies = new StringBuilder();
            for (Cookie cookie : req.getCookieList()) {
                cookies.append(cookies.length() > 0 ? "; " : "").append(cookie.getName().getValue()).append('=').append(cookie.getValue().getValue());
            }
            lines.add(new String[]{"Cookie", cookies.toString()});
        }
        return lines;
    }

    /**
     * {@code name} as a .bru key: as it is when it holds only HTTP token characters and does not start with
     * the ~ that disables a pair, otherwise as a quoted key, or null when neither reads back as {@code name}.
     */
    static String brunoKey(String name) {
        if (name.equals("__proto__")) {
            // Bruno reads each pair into a JavaScript object, where this key sets the prototype and is lost
            return null;
        }
        if (BRUNO_BARE_KEY.matcher(name).matches()) {
            return name;
        }
        if (name.isEmpty() || name.startsWith("~") || name.indexOf('\\') >= 0 || name.indexOf('\n') >= 0 || name.indexOf('\r') >= 0) {
            return null;
        }
        return '"' + name.replace("\"", "\\\"") + '"';
    }

    /**
     * {@code value} as a .bru pair value: as it is on one line, or, when it has line breaks, as a block between
     * triple quotes with its lines indented by four spaces, as Bruno writes it; or null when neither reads back as
     * {@code value}, because Bruno trims a value and starts a block at a leading triple quote.
     */
    static String brunoValue(String value) {
        if (!value.equals(trimAsJavaScript(value)) || value.startsWith(BRUNO_TRIPLE_QUOTE) || value.equals("[")) {
            return null;
        }
        if (value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
            return value;
        }
        if (value.contains(BRUNO_TRIPLE_QUOTE)) {
            // a block ends at the next triple quote
            return null;
        }
        StringBuilder block = new StringBuilder(BRUNO_TRIPLE_QUOTE).append('\n');
        for (String line : value.split("\n", -1)) {
            block.append("    ").append(line).append('\n');
        }
        return block.append("  ").append(BRUNO_TRIPLE_QUOTE).toString();
    }

    /**
     * {@code value} without the leading and trailing characters JavaScript's String.trim removes.
     */
    private static String trimAsJavaScript(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isJavaScriptTrimmed(value.charAt(start))) {
            start++;
        }
        while (end > start && isJavaScriptTrimmed(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isJavaScriptTrimmed(char c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0xA0 || c == 0xFEFF
            || c == 0x2028 || c == 0x2029 || Character.getType(c) == Character.SPACE_SEPARATOR;
    }

    private void writeZipEntry(ZipOutputStream zip, String name, String content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        zip.putNextEntry(entry);
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    // -----------------------------------------------------------------------
    // Shared helpers
    // -----------------------------------------------------------------------

    /**
     * Percent-encodes, as UTF-8, every character of {@code value} that is not unreserved and not in {@code safe}.
     * With {@code keepEscapes}, for a request path, which is held as it was received, an existing {@code %XX}
     * escape is kept rather than encoded again.
     */
    static String encodeUrlComponent(String value, String safe, boolean keepEscapes) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            char c = (char) (bytes[i] & 0xFF);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "-._~".indexOf(c) >= 0 || safe.indexOf(c) >= 0
                || (keepEscapes && c == '%' && i + 2 < bytes.length && isHexDigit(bytes[i + 1]) && isHexDigit(bytes[i + 2]))) {
                encoded.append(c);
            } else {
                encoded.append('%').append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16))).append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return encoded.toString();
    }

    private static boolean isHexDigit(byte b) {
        return Character.digit((char) (b & 0xFF), 16) >= 0 && b < 0x7F;
    }

    private String stringValue(NottableString s, String fallback) {
        if (s == null) {
            return fallback;
        }
        String v = s.getValue();
        return v != null ? v : fallback;
    }

    private String detectContentType(String body) {
        String trimmed = body.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return "application/json";
        }
        if (trimmed.startsWith("<")) {
            return "application/xml";
        }
        return "text/plain";
    }

    // -----------------------------------------------------------------------
    // Convenience: support captured-traffic export (Recorded Requests panel
    // in the dashboard's Library/Export sub-tab). Each captured request +
    // response pair, or each request on its own, is wrapped into a synthetic
    // Expectation so all three formats can share the same generation code.
    // -----------------------------------------------------------------------

    public String serializeRequestResponsesAsOpenApi(List<LogEventRequestAndResponse> pairs) {
        return serializeAsOpenApi(expectationsFromPairs(pairs));
    }

    public String serializeRequestResponsesAsPostman(List<LogEventRequestAndResponse> pairs) {
        return serializeAsPostmanCollection(expectationsFromPairs(pairs));
    }

    public byte[] serializeRequestResponsesAsBruno(List<LogEventRequestAndResponse> pairs) {
        return serializeAsBrunoCollection(expectationsFromPairs(pairs));
    }

    public String serializeRequestsAsOpenApi(List<? extends RequestDefinition> requests) {
        return serializeAsOpenApi(expectationsFromRequests(requests));
    }

    public String serializeRequestsAsPostman(List<? extends RequestDefinition> requests) {
        return serializeAsPostmanCollection(expectationsFromRequests(requests));
    }

    public byte[] serializeRequestsAsBruno(List<? extends RequestDefinition> requests) {
        return serializeAsBrunoCollection(expectationsFromRequests(requests));
    }

    /**
     * Each captured pair with a request as an expectation that answers its response, as every format exports it.
     */
    public List<Expectation> expectationsFromPairs(List<LogEventRequestAndResponse> pairs) {
        List<Expectation> result = new ArrayList<>(pairs.size());
        for (LogEventRequestAndResponse pair : pairs) {
            HttpRequest request = pair.getHttpRequest();
            if (request == null) {
                continue;
            }
            Expectation expectation = new Expectation(request);
            if (pair.getHttpResponse() != null) {
                expectation.thenRespond(pair.getHttpResponse());
            }
            result.add(expectation);
        }
        return result;
    }

    /**
     * Each captured HTTP request as an expectation, as every format exports it.
     */
    public List<Expectation> expectationsFromRequests(List<? extends RequestDefinition> requests) {
        List<Expectation> result = new ArrayList<>(requests.size());
        for (RequestDefinition definition : requests) {
            if (definition instanceof HttpRequest) {
                result.add(new Expectation((HttpRequest) definition));
            }
        }
        return result;
    }
}
