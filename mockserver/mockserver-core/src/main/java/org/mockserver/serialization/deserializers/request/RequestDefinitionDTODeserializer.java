package org.mockserver.serialization.deserializers.request;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import org.mockserver.codec.PathParametersDecoder;
import org.mockserver.log.model.LogEntry;
import org.mockserver.logging.MockServerLogger;
import org.mockserver.model.*;
import org.mockserver.serialization.deserializers.collections.KeysToMultiValuesDeserializer;
import org.mockserver.serialization.deserializers.collections.NothingToMatchOn;
import org.mockserver.serialization.deserializers.collections.KeysToMultiValuesDeserializer.ValuelessValue;
import org.mockserver.serialization.model.AnyOfRequestDefinitionDTO;
import org.mockserver.serialization.model.BinaryRequestDefinitionDTO;
import org.mockserver.serialization.model.BodyDTO;
import org.mockserver.serialization.model.ConditionalRequestDefinitionDTO;
import org.mockserver.serialization.model.DnsRequestDefinitionDTO;
import org.mockserver.serialization.model.HttpRequestDTO;
import org.mockserver.serialization.model.OpenAPIDefinitionDTO;
import org.mockserver.serialization.model.RequestDefinitionDTO;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.apache.commons.lang3.StringUtils.isNotBlank;
import static org.mockserver.log.model.LogEntry.LogMessageType.EXCEPTION;
import static org.mockserver.model.NottableString.string;
import static org.mockserver.serialization.deserializers.collections.KeysToMultiValuesDeserializer.NESTED_REQUEST_MATCHER;
import static org.mockserver.serialization.deserializers.collections.KeysToMultiValuesDeserializer.VALUELESS_VALUES;
import static org.slf4j.event.Level.ERROR;

public class RequestDefinitionDTODeserializer extends StdDeserializer<RequestDefinitionDTO> {

    private static final long serialVersionUID = 1L;

    public RequestDefinitionDTODeserializer() {
        super(RequestDefinitionDTO.class);
    }

    @Override
    public RequestDefinitionDTO deserialize(JsonParser jsonParser, DeserializationContext ctxt) throws IOException {
        Object enclosing = ctxt.getAttribute(VALUELESS_VALUES);
        Object enclosingNested = ctxt.getAttribute(NESTED_REQUEST_MATCHER);
        // inside an anyOf member, an if, then or else, another branch or an enclosing not can still match
        boolean nested = enclosing != null;
        List<ValuelessValue> valueless = new ArrayList<>();
        ctxt.setAttribute(VALUELESS_VALUES, valueless);
        ctxt.setAttribute(NESTED_REQUEST_MATCHER, nested ? Boolean.TRUE : null);
        try {
            RequestDefinitionDTO requestDefinition = deserializeRequestDefinition(jsonParser, ctxt, nested);
            if (requestDefinition instanceof HttpRequestDTO) {
                refuseWhatCanNeverMatch(valueless, (HttpRequestDTO) requestDefinition, nested);
            }
            return requestDefinition;
        } finally {
            ctxt.setAttribute(VALUELESS_VALUES, enclosing);
            ctxt.setAttribute(NESTED_REQUEST_MATCHER, enclosingNested);
        }
    }

    /**
     * A value with nothing to match on matches no value, so it is refused where the request must carry a value for it:
     * a header, query or body parameter whose name is neither optional nor negated, unless MATCHING_KEY lets another
     * value match, and a path parameter the path declares, unless the request definition is nested in another.
     * Elsewhere a request can still match, as it did in 9.4.1.
     */
    private static void refuseWhatCanNeverMatch(List<ValuelessValue> valueless, HttpRequestDTO request, boolean nested) {
        for (ValuelessValue value : valueless) {
            boolean isPathParameter = value.entries() == request.getPathParameters();
            boolean isInBody = value.entries() != request.getHeaders() && value.entries() != request.getQueryStringParameters() && !isPathParameter;
            boolean negated = Boolean.TRUE.equals(request.getNot()) || isInBody && request.getBody() != null && Boolean.TRUE.equals(request.getBody().getNot());
            boolean required = !value.key().isOptional() && !value.key().isNot()
                && (!isPathParameter || PathParametersDecoder.pathParameterNames(request.getPath()).contains(value.key().getValue()));
            String where = (value.entries() instanceof Headers ? "header" : isPathParameter ? "path parameter" : isInBody ? "body parameter" : "query parameter")
                + " \"" + value.key().getValue() + "\" value " + value.index();
            if (!nested && required && !negated && (value.entries().getKeyMatchStyle() != KeyMatchStyle.MATCHING_KEY || !value.anotherValue())) {
                throw NothingToMatchOn.refused(value.location(), where, ", as no request could match it");
            }
            KeysToMultiValuesDeserializer.warnMatchesNoValue(value.location());
        }
    }

    private RequestDefinitionDTO deserializeRequestDefinition(JsonParser jsonParser, DeserializationContext ctxt, boolean nested) throws IOException {
        if (jsonParser.getCurrentToken() == JsonToken.START_OBJECT) {
            Boolean not = null;
            NottableString method = string("");
            NottableString path = string("");
            Parameters pathParameters = null;
            Parameters queryStringParameters = null;
            BodyDTO body = null;
            byte[] originalBody = null;
            Cookies cookies = null;
            Headers headers = null;
            Boolean keepAlive = null;
            Boolean secure = null;
            Boolean respondBeforeBody = null;
            Protocol protocol = null;
            List<X509Certificate> clientCertificateChain = null;
            ClientCertificate clientCertificate = null;
            Jwt jwt = null;
            NottableString clientIp = null;
            SocketAddress socketAddress = null;
            String localAddress = null;
            String remoteAddress = null;
            String specUrlOrPayload = null;
            String operationId = null;
            String contextPathPrefix = null;
            byte[] binaryData = null;
            String dnsName = null;
            DnsRecordType dnsType = null;
            DnsRecordClass dnsClass = null;
            RequestDefinitionDTO conditionalIf = null;
            RequestDefinitionDTO conditionalThen = null;
            RequestDefinitionDTO conditionalElse = null;
            boolean hasConditionalIf = false;
            List<RequestDefinitionDTO> anyOf = null;
            while (jsonParser.nextToken() != JsonToken.END_OBJECT) {
                String fieldName = jsonParser.currentName();
                if (fieldName != null) {
                    switch (fieldName) {
                        case "not": {
                            jsonParser.nextToken();
                            not = jsonParser.getBooleanValue();
                            break;
                        }
                        case "method": {
                            jsonParser.nextToken();
                            method = ctxt.readValue(jsonParser, NottableString.class);
                            break;
                        }
                        case "path": {
                            jsonParser.nextToken();
                            path = ctxt.readValue(jsonParser, NottableString.class);
                            if (path == null && jsonParser.currentToken() != JsonToken.VALUE_NULL) {
                                String location = NothingToMatchOn.location(jsonParser.getParsingContext(), ctxt) + ".path";
                                if (!nested) {
                                    throw NothingToMatchOn.refused(location, "path", "");
                                }
                                path = NottableString.not("");
                                KeysToMultiValuesDeserializer.warnMatchesNoValue(location);
                            }
                            break;
                        }
                        case "pathParameters": {
                            jsonParser.nextToken();
                            pathParameters = ctxt.readValue(jsonParser, Parameters.class);
                            break;
                        }
                        case "queryStringParameters": {
                            jsonParser.nextToken();
                            queryStringParameters = ctxt.readValue(jsonParser, Parameters.class);
                            break;
                        }
                        case "body": {
                            jsonParser.nextToken();
                            body = ctxt.readValue(jsonParser, BodyDTO.class);
                            break;
                        }
                        case "originalBody": {
                            jsonParser.nextToken();
                            originalBody = ctxt.readValue(jsonParser, byte[].class);
                            break;
                        }
                        case "cookies": {
                            jsonParser.nextToken();
                            cookies = ctxt.readValue(jsonParser, Cookies.class);
                            break;
                        }
                        case "headers": {
                            jsonParser.nextToken();
                            headers = ctxt.readValue(jsonParser, Headers.class);
                            break;
                        }
                        case "keepAlive": {
                            jsonParser.nextToken();
                            keepAlive = ctxt.readValue(jsonParser, Boolean.class);
                            break;
                        }
                        case "secure": {
                            jsonParser.nextToken();
                            secure = ctxt.readValue(jsonParser, Boolean.class);
                            break;
                        }
                        case "respondBeforeBody": {
                            jsonParser.nextToken();
                            respondBeforeBody = ctxt.readValue(jsonParser, Boolean.class);
                            break;
                        }
                        case "socketAddress": {
                            jsonParser.nextToken();
                            socketAddress = ctxt.readValue(jsonParser, SocketAddress.class);
                            break;
                        }
                        case "protocol": {
                            jsonParser.nextToken();
                            try {
                                protocol = Protocol.valueOf(ctxt.readValue(jsonParser, String.class));
                            } catch (Throwable throwable) {
                                new MockServerLogger().logEvent(
                                    new LogEntry()
                                        .setType(EXCEPTION)
                                        .setLogLevel(ERROR)
                                        .setMessageFormat("exception while parsing protocol value for RequestDefinitionDTO - " + throwable.getMessage())
                                        .setThrowable(throwable)
                                );
                            }
                            break;
                        }
                        case "clientCertificateChain": {
                            jsonParser.nextToken();
                            X509Certificate[] certs = ctxt.readValue(jsonParser, X509Certificate[].class);
                            clientCertificateChain = certs != null ? Arrays.asList(certs) : null;
                            break;
                        }
                        case "clientCertificate": {
                            jsonParser.nextToken();
                            clientCertificate = ctxt.readValue(jsonParser, ClientCertificate.class);
                            break;
                        }
                        case "jwt": {
                            jsonParser.nextToken();
                            jwt = ctxt.readValue(jsonParser, Jwt.class);
                            break;
                        }
                        case "clientIp": {
                            jsonParser.nextToken();
                            clientIp = ctxt.readValue(jsonParser, NottableString.class);
                            break;
                        }
                        case "localAddress": {
                            jsonParser.nextToken();
                            localAddress = ctxt.readValue(jsonParser, String.class);
                            break;
                        }
                        case "remoteAddress": {
                            jsonParser.nextToken();
                            remoteAddress = ctxt.readValue(jsonParser, String.class);
                            break;
                        }
                        case "specUrlOrPayload": {
                            jsonParser.nextToken();
                            JsonNode potentiallyJsonField = ctxt.readValue(jsonParser, JsonNode.class);
                            if (potentiallyJsonField.isTextual()) {
                                specUrlOrPayload = potentiallyJsonField.asText();
                            } else {
                                specUrlOrPayload = potentiallyJsonField.toPrettyString();
                            }
                            break;
                        }
                        case "operationId": {
                            jsonParser.nextToken();
                            operationId = ctxt.readValue(jsonParser, String.class);
                            break;
                        }
                        case "contextPathPrefix": {
                            jsonParser.nextToken();
                            contextPathPrefix = ctxt.readValue(jsonParser, String.class);
                            break;
                        }
                        case "binaryData": {
                            jsonParser.nextToken();
                            binaryData = ctxt.readValue(jsonParser, byte[].class);
                            break;
                        }
                        case "dnsName": {
                            jsonParser.nextToken();
                            dnsName = ctxt.readValue(jsonParser, String.class);
                            break;
                        }
                        case "dnsType": {
                            jsonParser.nextToken();
                            try {
                                dnsType = DnsRecordType.valueOf(ctxt.readValue(jsonParser, String.class));
                            } catch (IllegalArgumentException throwable) {
                                new MockServerLogger().logEvent(
                                    new LogEntry()
                                        .setType(EXCEPTION)
                                        .setLogLevel(ERROR)
                                        .setMessageFormat("exception while parsing dnsType value for RequestDefinitionDTO - {}")
                                        .setArguments(throwable.getMessage())
                                );
                            }
                            break;
                        }
                        case "dnsClass": {
                            jsonParser.nextToken();
                            try {
                                dnsClass = DnsRecordClass.valueOf(ctxt.readValue(jsonParser, String.class));
                            } catch (IllegalArgumentException throwable) {
                                new MockServerLogger().logEvent(
                                    new LogEntry()
                                        .setType(EXCEPTION)
                                        .setLogLevel(ERROR)
                                        .setMessageFormat("exception while parsing dnsClass value for RequestDefinitionDTO - {}")
                                        .setArguments(throwable.getMessage())
                                );
                            }
                            break;
                        }
                        case "if": {
                            jsonParser.nextToken();
                            hasConditionalIf = true;
                            conditionalIf = ctxt.readValue(jsonParser, RequestDefinitionDTO.class);
                            break;
                        }
                        case "then": {
                            jsonParser.nextToken();
                            conditionalThen = ctxt.readValue(jsonParser, RequestDefinitionDTO.class);
                            break;
                        }
                        case "else": {
                            jsonParser.nextToken();
                            conditionalElse = ctxt.readValue(jsonParser, RequestDefinitionDTO.class);
                            break;
                        }
                        case "anyOf": {
                            jsonParser.nextToken();
                            RequestDefinitionDTO[] branches = ctxt.readValue(jsonParser, RequestDefinitionDTO[].class);
                            anyOf = branches != null ? new ArrayList<>(Arrays.asList(branches)) : new ArrayList<>();
                            break;
                        }
                    }
                }
            }
            if (anyOf != null) {
                return (RequestDefinitionDTO) new AnyOfRequestDefinitionDTO()
                    .setAnyOf(anyOf)
                    .setNot(not);
            } else if (hasConditionalIf) {
                return (RequestDefinitionDTO) new ConditionalRequestDefinitionDTO()
                    .setIf(conditionalIf)
                    .setThen(conditionalThen)
                    .setElse(conditionalElse)
                    .setNot(not);
            } else if (isNotBlank(dnsName)) {
                return (RequestDefinitionDTO) new DnsRequestDefinitionDTO()
                    .setDnsName(dnsName)
                    .setDnsType(dnsType)
                    .setDnsClass(dnsClass)
                    .setNot(not);
            } else if (binaryData != null) {
                return (RequestDefinitionDTO) new BinaryRequestDefinitionDTO()
                    .setBinaryData(binaryData)
                    .setSocketAddress(socketAddress)
                    .setNot(not);
            } else if (isNotBlank(specUrlOrPayload)) {
                return (RequestDefinitionDTO) new OpenAPIDefinitionDTO()
                    .setSpecUrlOrPayload(specUrlOrPayload)
                    .setOperationId(operationId)
                    .setContextPathPrefix(contextPathPrefix)
                    .setNot(not);
            } else {
                return (RequestDefinitionDTO) new HttpRequestDTO()
                    .setMethod(method)
                    .setPath(path)
                    .setPathParameters(pathParameters)
                    .setQueryStringParameters(queryStringParameters)
                    .setBody(body)
                    .setOriginalBody(originalBody)
                    .setCookies(cookies)
                    .setHeaders(headers)
                    .setKeepAlive(keepAlive)
                    .setSecure(secure)
                    .setRespondBeforeBody(respondBeforeBody)
                    .setProtocol(protocol)
                    .setClientCertificateChain(clientCertificateChain)
                    .setClientCertificate(clientCertificate)
                    .setJwt(jwt)
                    .setClientIp(clientIp)
                    .setSocketAddress(socketAddress)
                    .setLocalAddress(localAddress)
                    .setRemoteAddress(remoteAddress)
                    .setNot(not);
            }
        }
        return null;
    }
}
